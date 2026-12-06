(ns diag3
  (:require [proved-todo.spec :as spec]
            [proved-todo.backend :as backend]
            [hive-domain.expr :as expr]))

(defn -main [& _]
  (let [m (get-in (spec/spec) [:machines spec/machine-id])]
    (println "=== machine keys:" (pr-str (keys m)))
    (println "=== transition keys:" (pr-str (keys (:transitions m))))
    (println "=== initial:" (pr-str (:initial m)))
    (println "=== fresh:" (pr-str (backend/fresh)))
    (let [t (get (:transitions m) :proved-todo/add-1)]
      (println "=== add-1 transition:" (pr-str t))
      (println "=== guard eval:" (pr-str (expr/evaluate (:guard t) {:state (backend/fresh)})))
      (println "=== enabled?:" (pr-str (backend/enabled? t (backend/fresh))))))
  (shutdown-agents))
