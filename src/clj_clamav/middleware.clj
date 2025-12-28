(ns clj-clamav.middleware
  (:require [clj-clamav.core :as clam]
            [clojure.string :as str]))

(def ^:private default-scan-attempts 3)

(defn- json-escape [s]
  (let [s (str s)]
    (-> s
        (str/replace "\\" "\\\\")
        (str/replace "\"" "\\\"")
        (str/replace "\b" "\\b")
        (str/replace "\f" "\\f")
        (str/replace "\n" "\\n")
        (str/replace "\r" "\\r")
        (str/replace "\t" "\\t"))))

(defn- json-string [s]
  (str "\"" (json-escape s) "\""))

(defn- normalize-viruses [viruses]
  (cond
    (nil? viruses) []
    (sequential? viruses) viruses
    :else [viruses]))

(defn- json-array [xs]
  (str "[" (str/join "," (map json-string xs)) "]"))

(defn- default-on-virus [_req viruses]
  {:status 400
   :headers {"Content-Type" "application/json"}
   :body (str "{\"error\":\"Virus found\",\"viruses\":"
              (json-array (normalize-viruses viruses))
              "}")})

(defn- default-on-scan-error [_req exception]
  (throw exception))

(defn- error-result? [result]
  (or (nil? result)
      (not (map? result))
      (= :error (:status result))))

(defn- scan-with-retries [input scan-opts {:keys [scan-attempts retry-delay-ms]}]
  (let [attempts (max 1 (long (or scan-attempts default-scan-attempts)))
        delay-ms (max 0 (long (or retry-delay-ms 0)))]
    (loop [attempt 1]
      (let [result (try
                     (clam/scan! input scan-opts)
                     (catch Exception e
                       {:status :error
                        :message (.getMessage e)
                        :exception e}))]
        (cond
          (not (error-result? result)) result

          (< attempt attempts)
          (do
            (when (pos? delay-ms)
              (Thread/sleep delay-ms))
            (recur (inc attempt)))

          :else
          (throw
            (ex-info (str "ClamAV scan failed after " attempts " attempts")
                     {:attempts attempts
                      :input-type (str (type input))
                      :last-result (cond-> result
                                     (map? result) (dissoc :exception))}
                     (when (map? result) (:exception result)))))))))

(defn wrap-virus-scan
  "Ring middleware that scans a multipart file upload for viruses.

   opts:
   :field     - The name of the multipart field to scan (default: \"file\").
   :on-virus  - A function (fn [req viruses]) that returns a response when a virus is found.
                Default: Returns 400 Bad Request with a JSON body.
   :on-scan-error - A function (fn [req exception]) called if scanning fails after retries.
                   Default: re-throws the exception.
   :scan-opts - Options passed to `clj-clamav.core/scan!` (e.g., :client, :host, :port).
   :scan-attempts  - Number of scan attempts on error results/exceptions (default: 3).
   :retry-delay-ms - Sleep between attempts in milliseconds (default: 0)."
  ([handler] (wrap-virus-scan handler {}))
  ([handler {:keys [field on-virus on-scan-error scan-opts scan-attempts retry-delay-ms]
             :or {field "file"
                  on-virus default-on-virus
                  on-scan-error default-on-scan-error
                  scan-opts {}}}]
   (fn [req]
     (if-let [file-info (get-in req [:multipart-params field])]
       (let [files (if (vector? file-info) file-info [file-info])
             valid-files (filter #(and (map? %) (:tempfile %)) files)]
         (loop [[f & remaining] valid-files]
           (if-not f
             (handler req)
             (let [{:keys [exception result]}
                   (try
                     {:result (scan-with-retries (:tempfile f)
                                                scan-opts
                                                {:scan-attempts scan-attempts
                                                 :retry-delay-ms retry-delay-ms})}
                     (catch Exception e
                       {:exception e}))]
               (if exception
                 (on-scan-error req exception)
                 (if (= (:status result) :infected)
                   (on-virus req (:viruses result))
                   (recur remaining)))))))
       (handler req)))))
