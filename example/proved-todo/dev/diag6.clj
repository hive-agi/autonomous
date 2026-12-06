(ns diag6
  (:require [proved-todo.backend :as backend]
            [proved-todo.generated.codec :as codec]))

(defn -main [& _]
  (let [st (backend/fresh)]
    (println "=== transition-for:"
             (pr-str (backend/transition-for :add 1 st)))
    (println "=== apply:" (pr-str (backend/apply-command st (codec/wire->command {:add {:slot 1 :text "x"}}))))
    (println "=== execute:" (pr-str (backend/execute {:command {:add {:slot 1 :text "x"}}}))))
  (shutdown-agents))
