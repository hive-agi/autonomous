(ns verify
  "Scratch verification: compile the spec and print what each rung says, one
   line per error. Not part of the test suite.
   `clojure -M:facets:dev -m verify`."
  (:require [hive-domain.compat :as compat]
            [hive-domain.core :as domain]
            [hive-domain.examples.refine :as refine]
            [hive-domain.flow :as flow]
            [proved-todo.spec :as spec]))

(defn -main [& _]
  (let [s (spec/spec)
        result (domain/check s)]
    (println "== structural valid?" (:valid? result))
    (doseq [e (:errors result)]
      (println "  " (:kind e) (pr-str (:subject e)) (:reason e)
               (pr-str (some-> (:explanation e) :errors first :path))))
    (println "== flow violations" (count (flow/flow-violations s)))
    (doseq [v (flow/flow-violations s)]
      (println "  " (:reason v) (pr-str (:target v)) (:message v)))
    (let [c (compat/check-compatibility {:lower true}
                                        (:compat/required (:metadata s))
                                        (:compat/provided (:metadata s)))]
      (println "== compat open" (pr-str (:open c)) "unmapped" (pr-str (:unmapped c)))
      (doseq [[id r] (:results c)]
        (println "  " id (:status r) (:reason r))))
    (let [v (get-in s [:metadata :refine/vars])]
      (println "== refine, per triple, statuses")
      (doseq [[k t] (get-in s [:metadata :refine/triples])]
        (println "  " k
                 (->> (refine/obligations {:types (:types s) :vars v} t)
                      (map (fn [[_ o]] (or (:status o) :refused)))
                      frequencies))))))
