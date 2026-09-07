(ns clj-clamav.integration-test
  "Opt-in tests: an unavailable daemon FAILS this suite, never silently skips it."
  (:require [clojure.test :refer [deftest is]]
            [clj-clamav.core :as clam])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.util.zip ZipEntry ZipOutputStream]))

(def opts
  (cond-> {:host (or (System/getenv "CLAMAV_HOST") "127.0.0.1")
           :port (Integer/parseInt (or (System/getenv "CLAMAV_PORT") "3310"))}
    (System/getenv "CLAMAV_SOCKET") (assoc :socket-path (System/getenv "CLAMAV_SOCKET"))))

;; Harmless standard AV test marker, held only in memory.
(def eicar (.getBytes "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*" "US-ASCII"))

(defn infected? [result]
  (and (= :infected (:status result))
       (some #(re-find #"(?i)eicar" %) (:viruses result))))

(deftest real-daemon
  (is (true? (clam/ping! opts)) "Start clamd before running -M:integration")
  (is (re-find #"^ClamAV " (clam/version! opts)))
  (is (contains? (:commands (clam/commands! opts)) "INSTREAM"))
  (is (string? (clam/stats! opts)))
  (is (= {:status :ok} (clam/scan! (.getBytes "ordinary clean text" "UTF-8") opts)))
  (is (infected? (clam/scan! eicar opts)))
  (is (infected? (clam/scan! (ByteArrayInputStream. eicar) opts)))
  (let [out (ByteArrayOutputStream.)]
    (with-open [zip (ZipOutputStream. out)]
      (.putNextEntry zip (ZipEntry. "sample.txt"))
      (.write zip eicar)
      (.closeEntry zip))
    (is (infected? (clam/scan! (.toByteArray out) opts))))
  (with-open [session (clam/session opts)]
    (is (true? (clam/ping! {:client session})))
    (is (= {:status :ok} (clam/scan! (byte-array 0) {:client session})))
    (is (infected? (clam/scan! eicar {:client session}))))
  (let [results (clam/scan-many! [(byte-array 0) eicar (byte-array 0)] opts)]
    (is (= [:ok :infected :ok] (mapv #(get-in % [:result :status]) results)))))
