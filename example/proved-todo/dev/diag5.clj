(ns diag5
  (:require [proved-todo.spec :as spec]
            [proved-todo.backend :as backend]))

(defn -main [& _]
  (let [m (get-in (spec/spec) [:machines spec/machine-id])
        k (keyword spec/run (str "add" "-" 1))]
    (println "=== run:" (pr-str spec/run))
    (println "=== built kw:" (pr-str k))
    (println "=== contains?:" (contains? (:transitions m) k))
    (println "=== sample keys:" (pr-str (take 3 (keys (:transitions m)))))
    (println "=== delay deref keys:" (pr-str (take 3 (keys (:transitions @(var-get (resolve 'proved-todo.backend/machine))))))))
  (shutdown-agents))
