(ns diag4
  (:require [proved-todo.spec :as spec]
            [proved-todo.backend :as backend]
            [proved-todo.generated.codec :as codec]))

(defn -main [& _]
  (let [st (backend/fresh)
        decoded (codec/wire->command {:add {:slot 1 :text "x"}})]
    (println "=== transition-for:" (pr-str (backend/transition-for :add 1 st)))
    (println "=== decoded:" (pr-str decoded))
    (println "=== apply-command:" (pr-str (backend/apply-command st decoded)))
    (println "=== machine delay transitions count:"
             (count (:transitions @(var-get (resolve 'proved-todo.backend/machine))))))
  (shutdown-agents))
