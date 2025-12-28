(ns run-tests
  (:require [clojure.test :as test]
            [clj-clamav.core-test]))

(defn -main [& args]
  (let [summary (test/run-tests 'clj-clamav.core-test)]
    (if (test/successful? summary)
      (System/exit 0)
      (System/exit 1))))
