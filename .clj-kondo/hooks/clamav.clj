(ns hooks.clamav
  (:require [clj-kondo.hooks-api :as api]))

(defn with-server [{:keys [node]}]
  (let [[_ bindings & body] (:children node)
        [name handler options] (:children bindings)]
    {:node (api/list-node
             (list* (api/token-node 'let)
                    (api/vector-node
                      [name (api/list-node [(api/token-node 'clj-clamav.test-server/start!)
                                            handler (or options (api/map-node []))])])
                    body))}))
