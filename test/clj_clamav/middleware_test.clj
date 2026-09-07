(ns clj-clamav.middleware-test
  (:require [clojure.test :refer [deftest is]]
            [clj-clamav.core :as clam]
            [clj-clamav.middleware :as mw]
            [clj-clamav.mock :as mock]))

(def upload {:multipart-params {"file" {:tempfile (java.io.File. "x")}}})
(defn handler [_] {:status 200})
(defn unavailable [_ _] {:status 503})

(deftest only-explicit-success-passes
  (doseq [result [nil false {} {:status :unknown} {:status :error}
                  {:status :infected} {:status :infected :viruses []}
                  {:status :infected :viruses "oops"}]]
    (let [calls (atom 0)
          app (mw/wrap-virus-scan handler {:on-scan-error unavailable})]
      (with-redefs [clam/scan! (fn [_ _] (swap! calls inc) result)]
        (is (= {:status 503} (app upload)))
        (is (= 3 @calls))))))

(deftest streams-are-never-retried
  (let [calls (atom 0) input (java.io.ByteArrayInputStream. (.getBytes "test"))
        app (mw/wrap-virus-scan handler {:on-scan-error unavailable})]
    (with-redefs [clam/scan! (fn [_ _] (swap! calls inc) {:status :error})]
      (is (= {:status 503} (app {:multipart-params {"file" {:tempfile input}}})))
      (is (= 1 @calls)))))

(deftest all-fields-and-storage-types
  (let [seen (atom []) app (mw/wrap-virus-scan handler {:fields :all})
        a (byte-array 1) b (byte-array 2) c (byte-array 3)]
    (with-redefs [clam/scan! (fn [input _] (swap! seen conj input) {:status :ok})]
      (is (= {:status 200} (app {:multipart-params
                                 {"first" {:bytes a} "second" (list {:bytes b} {:bytes c})
                                  "text" "plain text"}})))
      (is (= #{a b c} (set @seen))))))

(deftest malformed-file-maps-fail-closed
  (doseq [value [{:filename "x"} [{}] [nil {:bytes (byte-array 1)}] 42 false]]
    (let [app (mw/wrap-virus-scan handler {:on-scan-error unavailable})]
      (is (= {:status 503} (app {:multipart-params {"file" value}}))))))

(deftest later-infected-file-stops-handler
  (let [calls (atom 0) handled (atom 0)
        app (mw/wrap-virus-scan (fn [_] (swap! handled inc)) {:fields ["one" "two"]})]
    (with-redefs [clam/scan! (fn [_ _]
                             (if (= 2 (swap! calls inc)) {:status :infected :viruses ["V"]}
                                 {:status :ok}))]
      (is (= 400 (:status (app {:multipart-params {"one" {:bytes (byte-array 1)}
                                                  "two" [{:bytes (byte-array 1)} {:bytes (byte-array 1)}]}}))))
      (is (= 2 @calls))
      (is (zero? @handled)))))

(deftest control-characters-are-json-escaped
  (let [app (mw/wrap-virus-scan handler)]
    (mock/with-clamav {:status :infected :viruses [(str "V\"\\\n" (char 0) (char 31))]}
      (is (= "{\"error\":\"Virus found\",\"viruses\":[\"V\\\"\\\\\\u000a\\u0000\\u001f\"]}"
             (:body (app upload)))))))

(deftest handler-and-callback-errors-are-not-scan-errors
  (doseq [[mode options] [[:clean {}]
                          [:infected {:on-virus (fn [_ _] (throw (ex-info "callback" {})))}]]]
    (mock/with-clamav mode
      (let [app (mw/wrap-virus-scan (fn [_] (throw (ex-info "handler" {})))
                                    (merge {:on-scan-error unavailable} options))]
        (is (thrown? clojure.lang.ExceptionInfo (app upload)))))))

(deftest interrupted-scan-is-not-retried
  (let [calls (atom 0) app (mw/wrap-virus-scan handler {:on-scan-error unavailable})]
    (with-redefs [clam/scan! (fn [_ _] (swap! calls inc) (throw (InterruptedException.)))]
      (is (thrown? InterruptedException (app upload)))
      (is (= 1 @calls)))))

(deftest batch-bounds-order-bindings-and-errors
  (let [active (atom 0) maximum (atom 0)]
    (with-redefs [clam/scan! (fn [input _]
                             (is (= :clean clam/*mock-mode*))
                             (let [n (swap! active inc)] (swap! maximum max n))
                             (try
                               (Thread/sleep (long (mod (* input 7) 10)))
                               (if (= input 3) (throw (ex-info "bad input" {}))
                                   {:status :ok :value input})
                               (finally (swap! active dec))))]
      (mock/with-clamav :clean
        (let [results (clam/scan-many! (range 20) {:parallelism 3})]
          (is (= (vec (range 20)) (mapv :index results)))
          (is (= :error (get-in results [3 :result :status])))
          (is (= 19 (get-in results [19 :result :value])))
          (is (<= 2 @maximum 3))
          (is (zero? @active)))))))

(deftest mock-typos-fail
  (mock/with-clamav :typo
    (is (thrown? clojure.lang.ExceptionInfo (clam/scan! "ignored")))
    (is (thrown? clojure.lang.ExceptionInfo (clam/ping!)))))

(deftest batch-replenishes-without-waiting-for-slowest-item
  (let [third-started (promise)]
    (with-redefs [clam/scan! (fn [input _]
                             (case input
                               0 (is (= :started (deref third-started 3000 :timed-out)))
                               2 (deliver third-started :started)
                               nil)
                             {:status :ok})]
      (mock/with-clamav :clean
        (is (= 3 (count (clam/scan-many! [0 1 2] {:parallelism 2}))))))))
