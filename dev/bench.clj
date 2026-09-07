(ns bench
  "Loopback transport benchmark, NOT antivirus engine throughput. Emits EDN."
  (:require [clj-clamav.core :as clam]
            [clj-clamav.test-server :as server])
  (:import [java.io ByteArrayInputStream]
           [java.lang.management ManagementFactory]))

(defn- measure [label size iterations f]
  (dotimes [_ 15] (f))
  (let [allocation-bean (ManagementFactory/getThreadMXBean)
        allocation? (instance? com.sun.management.ThreadMXBean allocation-bean)
        thread-id (.getId (Thread/currentThread))
        allocated (fn [] (when allocation? (.getThreadAllocatedBytes ^com.sun.management.ThreadMXBean allocation-bean thread-id)))
        samples (vec
                  (repeatedly 7
                    (fn []
                      (let [before (allocated) start (System/nanoTime)]
                        (dotimes [_ iterations] (f))
                        {:ms-per-op (/ (- (System/nanoTime) start) 1e6 iterations)
                         :bytes-per-op (when before (/ (- (allocated) before) iterations))}))))
        median (nth (sort-by :ms-per-op samples) 3)
        ms (:ms-per-op median)]
    (prn (merge {:case label :payload-bytes size :iterations-per-sample iterations
                 :samples 7 :ops-per-second (/ 1000.0 ms)
                 :mib-per-second (/ (* size 1000.0) (* 1024 1024 ms))}
                median))))

(defn -main [& _]
  (let [s (server/start! (server/scanning-handler (fn [_] ["stream: OK"])))]
    (try
      (prn {:java (System/getProperty "java.version") :os (System/getProperty "os.name")
            :arch (System/getProperty "os.arch") :kind :loopback-no-antivirus-engine})
      (let [legacy (try (clojure.lang.Reflector/invokeConstructor
                         (Class/forName "xyz.capybara.clamav.ClamavClient")
                         (to-array ["127.0.0.1" (int (get-in s [:opts :port]))]))
                        (catch ClassNotFoundException _ nil))]
        (doseq [size [1024 (* 1024 1024) (* 8 1024 1024)]]
          (let [data (byte-array size) c (clam/client (:opts s))
                iterations (if (> size 1024) 12 100)]
            (when legacy
              (measure :legacy-capybara-2.1.2 size iterations
                       #(with-open [in (ByteArrayInputStream. data)]
                          (clojure.lang.Reflector/invokeInstanceMethod legacy "scan" (to-array [in])))))
            (measure :native-standalone size iterations
                     #(assert (= :ok (:status (clam/scan! data {:client c})))) )
            (with-open [session (clam/session {:client c})]
              (measure :native-session size iterations
                       #(assert (= :ok (:status (clam/scan! data {:client session})))))))))
      (when (seq @(:errors s)) (throw (first @(:errors s))))
      (finally ((:stop s)) (shutdown-agents)))))
