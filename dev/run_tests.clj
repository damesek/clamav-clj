(ns run-tests
  (:require [clojure.test :as test]))

(defn -main [& args]
  (let [namespaces (if (= ["integration"] (vec args))
                     '[clj-clamav.integration-test]
                     '[clj-clamav.core-test clj-clamav.transport-test clj-clamav.middleware-test])]
    (doseq [n namespaces] (require n))
    (let [summary (apply test/run-tests namespaces)]
      (shutdown-agents)
      (System/exit (if (test/successful? summary) 0 1)))))
