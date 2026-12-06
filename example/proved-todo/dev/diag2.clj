(ns diag2
  (:require [autonomous.core :as a]
            [autonomous.runtime.registry :as registry]
            [proved-todo.backend :as backend]
            [proved-todo.generated.codec :as codec]))

(defn -main [& _]
  (let [rt (registry/make-runtime)]
    (registry/with-instance rt
      (fn []
        (backend/start!)
        (a/journal-calls! {:args? true :errors? true})))
    (println "=== surface tools:" (pr-str (keys (:tools (registry/-surface rt)))))
    (println "=== wire decode:" (pr-str (codec/wire->command {:add {:slot 1 :text "x"}})))
    (println "=== direct execute:")
    (println (pr-str (registry/with-instance rt #(backend/execute {:command {:add {:slot 1 :text "x"}}}))))
    (let [req {:op :call
               :tool "todos_add"
               :args {:command {:add {:slot 1 :text "x"}}}
               :actor "t"
               :scopes [:read :write]}]
      (println "=== via rpc:")
      (println (pr-str (registry/with-instance rt #(a/rpc req)))))
    (println "=== journal kinds:")
    (println (pr-str (map :kind (get-in @rt [:journal :entries])))))
  (shutdown-agents))
