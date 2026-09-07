(ns clj-clamav.middleware
  (:require [clj-clamav.core :as clam]
            [clj-clamav.protocol :as proto]
            [clojure.string :as str]))

(defn- json-string [s]
  (str "\""
       (apply str (map (fn [c]
                         (case c
                           \" "\\\"" \\ "\\\\"
                           (if (< (int c) 32) (format "\\u%04x" (int c)) (str c))))
                       (str s)))
       "\""))

(defn- default-on-virus [_req viruses]
  {:status 400 :headers {"Content-Type" "application/json"}
   :body (str "{\"error\":\"Virus found\",\"viruses\":["
              (str/join "," (map json-string viruses)) "]}")})

(defn- interrupted? [e]
  (or (instance? InterruptedException e) (= :interrupted (:type (ex-data e)))))

(defn- valid-result? [result]
  (and (map? result)
       (or (= :ok (:status result))
           (and (= :infected (:status result))
                (sequential? (:viruses result)) (seq (:viruses result))
                (every? string? (:viruses result))))))

(defn- scan-with-retries [input scan-opts attempts delay-ms]
  ;; An InputStream/custom Scannable may already be partly consumed after failure.
  (let [attempts (if (proto/replayable? input) attempts 1)]
    (loop [attempt 1]
      (let [result (try (clam/scan! input scan-opts)
                        (catch Exception e
                          (if (interrupted? e) (throw e)
                              {:status :error :message (.getMessage e) :exception e})))]
        (cond
          (valid-result? result) result
          (< attempt attempts) (do (when (pos? delay-ms) (Thread/sleep (long delay-ms)))
                                   (recur (inc attempt)))
          :else (throw (ex-info (str "ClamAV scan failed after " attempts " attempts")
                                {:type :scan-failed :attempts attempts
                                 :input-type (str (type input))
                                 :last-result (if (map? result) (dissoc result :exception) result)}
                                (when (map? result) (:exception result)))))))))

(defn- uploads [req fields]
  (mapcat (fn [field]
            (let [value (get-in req [:multipart-params field])]
              (cond (nil? value) []
                    (sequential? value) value
                    :else [value])))
          (or fields (keys (:multipart-params req)))))

(defn wrap-virus-scan
  "Synchronous Ring multipart middleware; place AFTER multipart parsing in request order.
   :field defaults to \"file\"; :fields selects several fields or :all scans every upload.
   Supports Ring tempfile and byte-array stores. Text fields pass through; malformed
   file maps fail closed. :on-virus and :on-scan-error customize rejection responses.
   Only explicitly clean results reach the handler. Replayable inputs retry up to
   :scan-attempts (3), with :retry-delay-ms (0); streams are never retried."
  ([handler] (wrap-virus-scan handler {}))
  ([handler {:keys [field fields on-virus on-scan-error scan-opts scan-attempts retry-delay-ms]
             :or {field "file" on-virus default-on-virus
                  on-scan-error (fn [_ e] (throw e)) scan-opts {}
                  scan-attempts 3 retry-delay-ms 0}}]
   (when-not (and (integer? scan-attempts) (pos? scan-attempts)
                  (integer? retry-delay-ms) (<= 0 retry-delay-ms Long/MAX_VALUE)
                  (or (nil? fields) (= :all fields)
                      (and (sequential? fields) (every? #(or (string? %) (keyword? %)) fields))))
     (throw (ex-info "Invalid middleware options" {:type :invalid-options})))
   (let [fields (if (= :all fields) nil (or fields [field]))]
     (fn [req]
       ;; Only scanner errors enter :on-scan-error; handler/callback failures propagate.
       (let [outcome
             (try
               (loop [pending (seq (uploads req fields))]
                 (let [[upload & remaining] pending]
                   (cond
                     (nil? pending) {:status :ok}
                     (string? upload) (recur remaining)
                     (map? upload)
                     (let [input (or (:tempfile upload) (:bytes upload))]
                       (when-not input
                         (throw (ex-info "Multipart file is missing :tempfile or :bytes"
                                         {:type :invalid-upload})))
                       (let [result (scan-with-retries input scan-opts scan-attempts retry-delay-ms)]
                         (if (= :infected (:status result)) result (recur remaining))))
                     :else (throw (ex-info "Invalid multipart upload" {:type :invalid-upload})))))
               (catch Exception e
                 (if (interrupted? e) (throw e) {:exception e})))]
         (cond
           (:exception outcome) (on-scan-error req (:exception outcome))
           (= :infected (:status outcome)) (on-virus req (:viruses outcome))
           :else (handler req)))))))
