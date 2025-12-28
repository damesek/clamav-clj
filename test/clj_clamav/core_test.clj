(ns clj-clamav.core-test
  (:require [clojure.test :refer :all]
            [clj-clamav.core :as clam]
            [clj-clamav.mock :as mock]
            [clj-clamav.protocol :as proto]))

(deftest mock-test
  (testing "Mock clean scan"
    (mock/with-clamav :clean
      (is (= {:status :ok} (clam/scan! "anything")))))
  
  (testing "Mock infected scan"
    (mock/with-clamav :infected
      (let [res (clam/scan! "anything")]
        (is (= :infected (:status res)))
        (is (= ["MOCK-TEST-VIRUS"] (:viruses res)))))))

(deftest protocol-test
  (testing "String path as input stream"
    (let [f (java.io.File/createTempFile "test" ".txt")]
      (with-open [in (proto/as-input-stream (.getAbsolutePath f))]
        (is (instance? java.io.InputStream in)))
      (.delete f))))

(defn clamav-available? []
  (clam/ping!))

(deftest integration-test
  (if (clamav-available?)
    (testing "Real ClamAV scan"
      (is (true? (clam/ping!)))
      
      (testing "Clean byte array"
        (is (= {:status :ok} (clam/scan! (.getBytes "Clean text")))))
      
      (testing "EICAR test string as bytes"
        (let [eicar "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*"
              res (clam/scan! (.getBytes eicar))]
          (is (= :infected (:status res)))
          (is (re-find #"(?i)EICAR" (first (:viruses res)))))))
    
    (println "WARN: ClamAV not available, skipping integration tests.")))
