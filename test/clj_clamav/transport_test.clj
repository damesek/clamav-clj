(ns clj-clamav.transport-test
  (:require [clojure.test :refer [deftest is]]
            [clj-clamav.core :as clam]
            [clj-clamav.result :as result]
            [clj-clamav.test-server :as server :refer [with-server]])
  (:import [java.io ByteArrayInputStream]
           [java.nio.file Files]
           [java.util Random]
           [java.util.zip CRC32]))

(defn error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest framing-and-inputs
  (let [data (byte-array 200003) _ (.nextBytes (Random. 17) data)
        checksum (doto (CRC32.) (.update data))
        seen (atom [])
        path (Files/createTempFile "clamav-test" ".bin" (make-array java.nio.file.attribute.FileAttribute 0))]
    (try
      (Files/write path data (make-array java.nio.file.OpenOption 0))
      (with-server [s (server/scanning-handler (fn [upload] (swap! seen conj upload) ["stream: OK"]))]
        (doseq [input [data (ByteArrayInputStream. data) path (.toFile path) (str path)]]
          (is (= {:status :ok} (clam/scan! input (:opts s))))))
      (is (= 5 (count @seen)))
      (is (every? #(= {:size (alength data) :chunks 4 :crc (.getValue checksum)} %) @seen))
      (finally (Files/deleteIfExists path)))))

(deftest empty-stream-and-zero-read
  (with-server [s (server/scanning-handler
                   (fn [{:keys [size]}] (is (= 0 size)) ["stream: OK"]))]
    (is (= {:status :ok} (clam/scan! (byte-array 0) (:opts s)))))
  (let [first? (atom true)
        in (proxy [ByteArrayInputStream] [(.getBytes "abc" "UTF-8")]
             (read
               ([] (proxy-super read))
               ([b offset length] (if (compare-and-set! first? true false) 0
                                       (proxy-super read b offset length)))))]
    (with-server [s (server/scanning-handler
                     (fn [{:keys [size]}] (is (= 3 size)) ["stream: OK"]))]
      (is (= {:status :ok} (clam/scan! in (:opts s)))))))

(deftest stream-ownership
  (doseq [close? [false true] failing? [false true]]
    (let [closed (atom false)
          in (proxy [ByteArrayInputStream] [(byte-array 5)] (close [] (reset! closed true)))]
      (with-server [s (server/scanning-handler (fn [_] ["stream: OK"])) {:allow-disconnect? true}]
        (try (clam/scan! in (cond-> (assoc (:opts s) :close-input? close?)
                             failing? (assoc :max-stream-bytes 1)))
             (catch Exception _))
        (is (= close? @closed))))))

(deftest fragmented-unicode-and-directory-results
  (let [records ["/srv/árvíz: minta: Vírus-A FOUND" "/srv/b: Vírus-B FOUND" "/srv/c: OK"]]
    (with-server [s (fn [{:keys [in out]}]
                     (is (= "zMULTISCAN /srv/árvíz\nfile" (server/read-command in)))
                     (server/reply! out records 1))]
      (is (= {:status :infected :viruses ["Vírus-A" "Vírus-B"]
              :results [{:status :infected :path "/srv/árvíz: minta" :viruses ["Vírus-A"]}
                        {:status :infected :path "/srv/b" :viruses ["Vírus-B"]}
                        {:status :ok :path "/srv/c"}]}
             (clam/scan-path! "/srv/árvíz\nfile" (assoc (:opts s) :mode :multiscan)))))))

(deftest fail-closed-results
  (doseq [records [[] [""] ["OK"] ["UNKNOWN COMMAND"] ["COMMAND UNAVAILABLE"]
                   ["INSTREAM size limit exceeded. ERROR"]
                   ["stream: OK" "broken"]
                   ["/a: Virus FOUND" "/b: Access denied ERROR"]]]
    (is (= :error (:status (result/summarize records)))))
  (is (= {:status :infected :viruses ["V"]}
         (result/summarize ["/a: V FOUND" "/b: V FOUND"])))
  (is (= ["V"] (:viruses (result/summarize ["/a: V FOUND" "/b: denied ERROR"])))))

(deftest truncated-and-oversized-response
  (doseq [[reply opts expected] [["stream: OK" {} :invalid-response]
                                [(str "stream: " (apply str (repeat 500 "v")) " FOUND\u0000")
                                 {:max-response-bytes 64} :response-too-large]]]
    (with-server [s (fn [{:keys [in out]}]
                     (server/read-command in) (server/read-upload in)
                     (.write ^java.io.OutputStream out (.getBytes reply "UTF-8")))
                  {:allow-disconnect? true}]
      (is (= expected (error-type #(clam/scan! (byte-array 0) (merge (:opts s) opts))))))))

(deftest timeout-on-read-and-slow-trickle
  (with-server [s (fn [{:keys [in]}]
                   (server/read-command in)
                   (try (Thread/sleep 5000) (catch InterruptedException _))) ]
    (let [start (System/nanoTime)]
      (is (false? (clam/ping! (assoc (:opts s) :timeout-ms 75))))
      (is (< (/ (- (System/nanoTime) start) 1e6) 2000))))
  (with-server [s (fn [{:keys [in out]}]
                   (server/read-command in)
                   (try
                     (dotimes [_ 100]
                       (.write ^java.io.OutputStream out (int \a))
                       (Thread/sleep 10))
                     (catch InterruptedException _))) {:allow-disconnect? true}]
    (is (= :timeout (error-type #(clam/version! (assoc (:opts s) :timeout-ms 75)))))))

(deftest partial-writes-and-backpressure
  ;; A tiny receive window and a slow consumer force writes larger than TCP capacity.
  (let [data (byte-array (* 8 1024 1024))]
    (.nextBytes (Random. 11) data)
    (let [crc (doto (CRC32.) (.update data))]
      (with-server [s (fn [{:keys [in out channel]}]
                       (.setOption ^java.nio.channels.SocketChannel channel
                                   java.net.StandardSocketOptions/SO_RCVBUF (int 4096))
                       (is (= "zINSTREAM" (server/read-command in)))
                       (Thread/sleep 50)
                       (let [received (server/read-upload in)]
                         (is (= (alength data) (:size received)))
                         (is (= (.getValue crc) (:crc received))))
                       (server/reply! out ["stream: OK"]))]
        (is (= {:status :ok} (clam/scan! data (assoc (:opts s) :chunk-size (* 1024 1024)))))))))

(deftest write-timeout-and-early-rejection
  (with-server [s (fn [{:keys [in]}]
                   (server/read-command in)
                   (try (Thread/sleep 5000) (catch InterruptedException _)))]
    (is (= :timeout (error-type #(clam/scan! (byte-array (* 16 1024 1024))
                                            (assoc (:opts s) :timeout-ms 100))))))
  (doseq [reply ["stream: OK" "INSTREAM size limit exceeded. ERROR"]]
    (with-server [s (fn [{:keys [in out]}]
                     (server/read-command in)
                     (server/reply! out [reply])
                     (try (Thread/sleep 2000) (catch InterruptedException _)))]
      (is (= :incomplete-request
             (error-type #(clam/scan! (byte-array (* 16 1024 1024))
                                     (assoc (:opts s) :timeout-ms 3000))))))))

(deftest client-limits-and-validation
  (doseq [opts [{:port 0} {:port 65536} {:timeout-ms 0} {:timeout-ms nil}
                {:chunk-size -1} {:chunk-size 1.5} {:max-stream-bytes 0}
                {:host ""} {:socket-path nil}]]
    (is (= :invalid-options (error-type #(clam/client opts)))))
  (doseq [path ["relative/path" "/x\u0000PING"]]
    (is (= :invalid-options (error-type #(clam/scan-path! path)))))
  (with-server [s (server/scanning-handler (fn [_] ["stream: OK"])) {:allow-disconnect? true}]
    (is (= :stream-too-large
           (error-type #(clam/scan! (byte-array 11) (assoc (:opts s) :max-stream-bytes 10)))))
    (is (= {:status :ok} (clam/scan! (byte-array 10) (assoc (:opts s) :max-stream-bytes 10))))))

(deftest administrative-api
  (doseq [[f command records expected]
          [[clam/ping! "PING" ["PONG"] true]
           [clam/ping! "PING" ["NOT PONG"] false]
           [clam/version! "VERSION" ["ClamAV 1.4/123/date"] "ClamAV 1.4/123/date"]
           [clam/commands! "VERSIONCOMMANDS" ["ClamAV test| COMMANDS: PING SCAN"]
            {:version "ClamAV test" :commands #{"PING" "SCAN"}}]
           [clam/commands! "VERSIONCOMMANDS" ["ClamAV old"] {:version "ClamAV old" :commands #{}}]
           [clam/stats! "STATS" ["POOLS: 1\nSTATE: VALID\nEND"] "POOLS: 1\nSTATE: VALID\nEND"]
           [clam/reload! "RELOAD" ["RELOADING"] true]
           [clam/self-check! "SELFCHECK" ["DBUPTODATE"] :up-to-date]
           [clam/self-check! "SELFCHECK" ["RELOADING"] :reloading]
           [clam/shutdown! "SHUTDOWN" [] true]]]
    (with-server [s (fn [{:keys [in out]}]
                     (is (= (str "z" command) (server/read-command in)))
                     (server/reply! out records))]
      (is (= expected (f (:opts s))))))
  (doseq [f [clam/version! clam/stats! clam/reload! clam/self-check! clam/shutdown!]]
    (with-server [s (fn [{:keys [in out]}]
                     (server/read-command in) (server/reply! out ["COMMAND UNAVAILABLE"]))]
      (is (= :daemon-error (error-type #(f (:opts s))))))))

(deftest path-modes
  (doseq [[mode command] [[:scan "SCAN"] [:contscan "CONTSCAN"]
                          [:multiscan "MULTISCAN"] [:allmatchscan "ALLMATCHSCAN"]]]
    (with-server [s (fn [{:keys [in out]}]
                     (is (= (str "z" command " C:\\uploads\\test") (server/read-command in)))
                     (server/reply! out ["C:\\uploads\\test: OK"]))]
      (is (= :ok (:status (clam/scan-path! "C:\\uploads\\test" (assoc (:opts s) :mode mode))))))))

(deftest sessions-reuse-connection
  (with-server [s (server/scanning-handler (fn [_] ["stream: OK"]))]
    (with-open [session (clam/session (:opts s))]
      (binding [clam/*client* session]
        (dotimes [_ 5]
          (is (true? (clam/ping!)))
          (is (= {:status :ok} (clam/scan! (.getBytes "hello" "UTF-8")))))
        (is (string? (clam/version!)))
        (is (contains? (:commands (clam/commands!)) "IDSESSION"))
        (is (= :unsupported-session-command (error-type clam/stats!)))))
    (is (= 1 @(:accepted s)))))

(deftest broken-session-is-discarded
  (with-server [s (fn [{:keys [in out]}]
                   (is (= "zIDSESSION" (server/read-command in)))
                   (is (= "zPING" (server/read-command in)))
                   (server/reply! out ["2: PONG"]))]
    (with-open [session (clam/session (:opts s))]
      (is (false? (clam/ping! {:client session})))
      (is (= :closed-session (error-type #(clam/version! {:client session})))))))

(deftest unix-socket
  (when-not (.startsWith (System/getProperty "os.name") "Windows")
    (let [path (str "/tmp/clamav-test-" (java.util.UUID/randomUUID) ".sock")]
      (with-server [s (server/scanning-handler (fn [_] ["stream: OK"])) {:socket-path path}]
        (is (true? (clam/ping! (:opts s))))
        (is (= {:status :ok} (clam/scan! (byte-array 100) (:opts s))))))))

(deftest missing-stats-end-fails
  (with-server [s (fn [{:keys [in out]}]
                   (server/read-command in)
                   (server/reply! out ["POOLS: 1"]))]
    (is (= :invalid-response (error-type #(clam/stats! (:opts s)))))))

(deftest shared-session-serializes-callers
  (with-server [s (server/scanning-handler (fn [_] ["stream: OK"]))]
    (with-open [session (clam/session (:opts s))]
      (let [calls (mapv (fn [_] (future (clam/scan! (byte-array 100) {:client session}))) (range 12))]
        (is (every? #(= {:status :ok} (deref % 5000 ::timeout)) calls))))
    (is (= 1 @(:accepted s)))))

(deftest invalid-utf8-fails
  (with-server [s (fn [{:keys [in out]}]
                   (server/read-command in) (server/read-upload in)
                   (.write ^java.io.OutputStream out
                           (byte-array [(unchecked-byte 0xc3) 40 58 32 79 75 0])))]
    (is (thrown? java.nio.charset.CharacterCodingException
                 (clam/scan! (byte-array 0) (:opts s))))))

(deftest local-url-strings-do-not-fetch
  (is (thrown? java.io.FileNotFoundException (clam/scan! "https://example.invalid/file"))))
