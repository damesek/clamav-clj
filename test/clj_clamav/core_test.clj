(ns clj-clamav.core-test
  (:require [clojure.test :refer [deftest is testing]]
            [clj-clamav.core :as clam]
            [clj-clamav.middleware :as middleware]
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

(deftest mock-down-test
  (mock/with-clamav :down
    (is (false? (clam/ping!)))
    (is (= {:status :error :message "Mock: ClamAV is down"}
           (clam/scan! "anything")))))

(deftest protocol-test
  (testing "String path as input stream"
    (let [f (java.io.File/createTempFile "test" ".txt")]
      (with-open [in (proto/as-input-stream (.getAbsolutePath f))]
        (is (instance? java.io.InputStream in)))
      (.delete f))))

(deftest middleware-test
  (let [handler (fn [_] {:status 200 :body "ok"})
        app (middleware/wrap-virus-scan handler {:field "file"})]
    (testing "No upload param -> pass through"
      (is (= {:status 200 :body "ok"} (app {}))))

    (testing "Clean upload -> pass through"
      (let [tempfile (java.io.File/createTempFile "clamav-upload" ".txt")]
        (try
          (mock/with-clamav :clean
            (is (= {:status 200 :body "ok"}
                   (app {:multipart-params {"file" {:tempfile tempfile}}}))))
          (finally
            (.delete tempfile)))))

    (testing "Infected upload -> 400 response"
      (let [tempfile (java.io.File/createTempFile "clamav-upload" ".txt")]
        (try
          (mock/with-clamav :infected
            (is (= {:status 400
                    :headers {"Content-Type" "application/json"}
                    :body "{\"error\":\"Virus found\",\"viruses\":[\"MOCK-TEST-VIRUS\"]}"}
                   (app {:multipart-params {"file" {:tempfile tempfile}}}))))
          (finally
            (.delete tempfile)))))))

(deftest middleware-retry-test
  (testing "Retries 3x then throws on scan error result"
    (let [calls (atom 0)
          handler (fn [_] {:status 200 :body "ok"})
          app (middleware/wrap-virus-scan handler {:field "file"})]
      (with-redefs [clam/scan! (fn [_ _]
                                (swap! calls inc)
                                {:status :error :message "boom"})]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"ClamAV scan failed after 3 attempts"
             (app {:multipart-params {"file" {:tempfile (java.io.File. "x")}}})))
        (is (= 3 @calls)))))

  (testing "Can return 503 (instead of throw) via :on-scan-error"
    (let [calls (atom 0)
          handler (fn [_] {:status 200 :body "ok"})
          app (middleware/wrap-virus-scan
                handler
                {:field "file"
                 :on-scan-error (fn [_req _t] {:status 503 :body "ClamAV unavailable"})})]
      (with-redefs [clam/scan! (fn [_ _]
                                (swap! calls inc)
                                {:status :error :message "boom"})]
        (is (= {:status 503 :body "ClamAV unavailable"}
               (app {:multipart-params {"file" {:tempfile (java.io.File. "x")}}})))
        (is (= 3 @calls)))))

  (testing "Retries on exception and eventually succeeds"
    (let [calls (atom 0)
          handler (fn [_] {:status 200 :body "ok"})
          app (middleware/wrap-virus-scan handler {:field "file"})]
      (with-redefs [clam/scan! (fn [_ _]
                                (let [n (swap! calls inc)]
                                  (if (< n 3)
                                    (throw (ex-info "temp failure" {:n n}))
                                    {:status :ok})))]
        (is (= {:status 200 :body "ok"}
               (app {:multipart-params {"file" {:tempfile (java.io.File. "x")}}})))
        (is (= 3 @calls))))))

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
