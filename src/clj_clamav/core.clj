(ns clj-clamav.core
  "Clojure clamd API. Clients are immutable, thread-safe configuration values."
  (:require [clj-clamav.protocol :as proto]
            [clj-clamav.result :as result]
            [clj-clamav.transport :as transport]
            [clojure.string :as str])
  (:import [java.io Closeable InputStream]
           [java.util.concurrent Callable ExecutorCompletionService ExecutorService Executors ExecutionException ThreadFactory TimeUnit]))

(set! *warn-on-reflection* true)

(def ^:dynamic *client* "Default client or session, scoped with binding." nil)
(def ^:dynamic *mock-mode* "Scoped mock: :clean, :infected, :fail, :down, or a result map." nil)

(defrecord Client [options])

(defn client
  "Create reusable configuration (no connection is opened). See README for limits."
  ([] (client {}))
  ([opts] (->Client (transport/config opts))))

(defrecord Session [connection counter lock closed]
  Closeable
  (close [_]
    (locking lock
      (when (compare-and-set! closed false true)
        (try (transport/send-control! connection "END")
             (catch Exception _) ; Best effort: close must not mask a scan result/error.
             (finally (.close ^Closeable connection)))))))

(defn- resolve-client [opts]
  (let [c (or (:client opts) *client* (client opts))]
    (when-not (or (instance? Client c) (instance? Session c))
      (throw (ex-info "Expected a client or session created by clj-clamav.core"
                      {:type :invalid-client})))
    c))

(defn session
  "Open an IDSESSION; close with with-open. Operations are serialized, one in flight.
   Supports scan! (INSTREAM), ping!, version!, and commands!. Use scan-many! for parallelism."
  ([] (session {}))
  ([opts]
   (let [c (resolve-client opts)]
     (when-not (instance? Client c)
       (throw (ex-info "Cannot nest sessions" {:type :invalid-client})))
     (let [connection (transport/open! (:options c))]
       (try
         (transport/send-control! connection "IDSESSION")
         (->Session connection (atom 0) (Object.) (atom false))
         (catch Throwable t (.close ^Closeable connection) (throw t)))))))

(defn- execute! [c command input]
  (if (instance? Session c)
    (let [session-lock (:lock c)]
      (locking session-lock
        (when @(:closed c)
          (throw (ex-info "ClamAV session is closed" {:type :closed-session})))
        (when-not (contains? #{"INSTREAM" "PING" "VERSION" "VERSIONCOMMANDS"} command)
          (throw (ex-info "Command requires a standalone client" {:type :unsupported-session-command :command command})))
        (try
          (transport/request! (:connection c) command input (swap! (:counter c) inc))
          (catch Throwable t
            (reset! (:closed c) true)
            (.close ^Closeable (:connection c))
            (throw t)))))
    (with-open [^Closeable connection (transport/open! (:options c))]
      (transport/request! connection command input nil))))

(defn- mock-result []
  (case *mock-mode*
    :clean {:status :ok}
    :infected {:status :infected :viruses ["MOCK-TEST-VIRUS"]}
    :fail {:status :error :message "Mock error"}
    :down {:status :error :message "Mock: ClamAV is down"}
    (if (map? *mock-mode*) *mock-mode*
        (throw (ex-info "Unknown ClamAV mock mode" {:type :invalid-mock-mode :mode *mock-mode*})))))

(defn scan!
  "Stream local File, Path, path String, byte[], InputStream, or Scannable to clamd.
   Returns {:status :ok}, {:status :infected :viruses [...]}, or {:status :error :message ...}.
   Transport/input failures throw. Caller-owned InputStreams stay open by default;
   :close-input? true transfers ownership. Internally opened streams always close."
  ([input] (scan! input {}))
  ([input opts]
   (if *mock-mode*
     (mock-result)
     (let [c (resolve-client opts)
           ^InputStream in (proto/as-input-stream input)
           close? (or (not (instance? InputStream input)) (:close-input? opts))]
       (try
         (result/summarize (execute! c "INSTREAM" in))
         (finally (when close? (.close in))))))))

(defn scan-path!
  "Scan an absolute path on the DAEMON filesystem; never uploads local content.
   :mode is :scan, :contscan (default), :multiscan, or :allmatchscan.
   Returns the usual status plus :results preserving every daemon reply."
  ([path] (scan-path! path {}))
  ([path opts]
   (let [path (str path)
         command ({:scan "SCAN" :contscan "CONTSCAN" :multiscan "MULTISCAN" :allmatchscan "ALLMATCHSCAN"}
                  (:mode opts :contscan))]
     (when-not (and command (not (str/includes? path "\u0000"))
                    (or (str/starts-with? path "/") (re-find #"^[A-Za-z]:[\\/]" path)
                        (str/starts-with? path "\\\\")))
       (throw (ex-info "Expected absolute daemon path and a valid scan mode" {:type :invalid-options})))
     (if *mock-mode*
       (assoc (mock-result) :results [(assoc (mock-result) :path path)])
       (let [records (execute! (resolve-client opts) (str command " " path) nil)]
         (assoc (result/summarize records) :results (mapv result/parse-record records)))))))

(defn- command! [command opts]
  (when *mock-mode*
    (throw (ex-info "Mock mode supports scan!, scan-path!, scan-many!, and ping! only"
                    {:type :unsupported-mock-command :command command})))
  (let [records (execute! (resolve-client opts) command nil)]
    (when (or (empty? records)
              (some #(or (#{"UNKNOWN COMMAND" "COMMAND UNAVAILABLE"} %)
                         (str/ends-with? % " ERROR")) records))
      (throw (ex-info "ClamAV command failed" {:type :daemon-error :command command :replies records})))
    records))

(defn ping!
  "True only for an exact PONG; false on daemon/transport errors. Invalid options throw."
  ([] (ping! {}))
  ([opts]
   (if *mock-mode*
     (do (mock-result) (not= *mock-mode* :down))
     (let [c (resolve-client opts)]
       (try (= ["PONG"] (execute! c "PING" nil))
            (catch Exception e
              (if (= :interrupted (:type (ex-data e))) (throw e) false)))))))

(defn version!
  "Return the daemon's version/database string."
  ([] (version! {}))
  ([opts] (str/join "\n" (command! "VERSION" opts))))

(defn commands!
  "Return {:version string :commands #{uppercase command strings}}.
   Recognized commands may still be disabled by the daemon configuration."
  ([] (commands! {}))
  ([opts]
   (let [reply (str/join "\n" (command! "VERSIONCOMMANDS" opts))
         [version commands] (str/split reply #"\|\s*COMMANDS:\s*" 2)]
     {:version (str/trim version)
      :commands (if (str/blank? commands) #{} (set (str/split (str/trim commands) #"\s+")))})))

(defn stats!
  "Return raw diagnostic text; ClamAV does not guarantee a stable STATS schema."
  ([] (stats! {}))
  ([opts]
   (let [text (str/join "\n" (command! "STATS" opts))]
     (when-not (= "END" (last (str/split-lines text)))
       (throw (ex-info "Incomplete ClamAV statistics" {:type :invalid-response})))
     text)))

(defn- acknowledge! [command expected opts]
  (let [replies (command! command opts)]
    (when-not (= [expected] replies)
      (throw (ex-info "Unexpected command acknowledgement" {:type :invalid-response :replies replies})))
    true))

(defn reload!
  "Request database reload; acknowledgement does not mean reload has completed."
  ([] (reload! {}))
  ([opts] (acknowledge! "RELOAD" "RELOADING" opts)))

(defn self-check!
  "Request a database self-check; return :up-to-date or :reloading. Version-dependent."
  ([] (self-check! {}))
  ([opts]
   (let [replies (command! "SELFCHECK" opts)]
     (case replies
       ["DBUPTODATE"] :up-to-date
       ["RELOADING"] :reloading
       (throw (ex-info "Unexpected self-check acknowledgement"
                       {:type :invalid-response :replies replies}))))))

(defn shutdown!
  "Request daemon shutdown. Clamd normally closes without an acknowledgement."
  ([] (shutdown! {}))
  ([opts]
   (when *mock-mode*
     (throw (ex-info "Shutdown is not supported in mock mode" {:type :unsupported-mock-command})))
   (let [replies (execute! (resolve-client opts) "SHUTDOWN" nil)]
     (when-not (or (empty? replies) (= ["SHUTTING DOWN"] replies))
       (throw (ex-info "ClamAV shutdown rejected" {:type :daemon-error :replies replies})))
     true)))

(defn scan-many!
  "Eager, ordered batch results with at most :parallelism (default 4) active scans.
   Consumes finite inputs with a bounded number of submitted tasks. Each result is
   {:index n :result scan-result}. Per-item exceptions become :error results with
   :exception. Dynamic bindings propagate. Does not close caller-owned streams."
  ([inputs] (scan-many! inputs {}))
  ([inputs opts]
   (let [parallelism (:parallelism opts 4)]
     (when-not (and (integer? parallelism) (<= 1 parallelism 256))
       (throw (ex-info "Invalid :parallelism (1..256)" {:type :invalid-options})))
     (when (instance? Session (or (:client opts) *client*))
       (throw (ex-info "Use a client, not a shared session, for parallel scans" {:type :invalid-client})))
     (let [opts (if *mock-mode* opts (assoc opts :client (resolve-client opts)))
           ^ExecutorService pool (Executors/newFixedThreadPool
                                   (int parallelism)
                                   (reify ThreadFactory
                                     (newThread [_ runnable]
                                       (doto (Thread. runnable "clamav-scan-worker") (.setDaemon true)))))
           completion (ExecutorCompletionService. pool)
           scan-one (bound-fn [index input]
                      {:index index
                       :result (try (scan! input opts)
                                    (catch Exception e
                                      (if (or (= :interrupted (:type (ex-data e)))
                                              (instance? InterruptedException e))
                                        (throw e)
                                        {:status :error :message (.getMessage e) :exception e})))})]
       (try
         (let [submit! (fn [index input]
                         (.submit completion ^Callable (fn [] (scan-one index input))))
               initial (vec (take parallelism inputs))]
           (doseq [[index input] (map-indexed vector initial)] (submit! index input))
           (loop [remaining (seq (drop (count initial) inputs))
                  next-index (count initial) pending (count initial) results {}]
             (if (zero? pending)
               (mapv results (range next-index))
               (let [finished (try (.get (.take completion))
                                   (catch ExecutionException e (throw (.getCause e))))
                     results (assoc results (:index finished) finished)]
                 (if remaining
                   (do (submit! next-index (first remaining))
                       (recur (next remaining) (inc next-index) pending results))
                   (recur nil next-index (dec pending) results))))))
         (finally
           (.shutdownNow pool)
           (.awaitTermination pool 1000 TimeUnit/MILLISECONDS)))))))
