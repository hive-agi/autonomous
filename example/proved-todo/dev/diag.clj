(ns diag
  (:require [proved-todo.spec :as spec]
            [proved-todo.generated.domain :as contract]
            [hive-domain.expr :as expr]
            [hive-domain.examples.refine :as refine]
            [hive-domain.compat :as compat]
            [hive-domain.flow :as flow]
            [proved-todo.backend :as backend]
            [proved-todo.ui-client :as ui]
            [proved-todo.generated.codec :as codec]
            [hive-dsl.adt :as h]))

(defn -main [& _]
  (let [s (spec/spec)]
    (println "=== law keys sample:")
    (println (pr-str (take 3 (keys (:laws s)))))
    (println "=== a law value:")
    (println (pr-str (first (vals (:laws s)))))
    (println "=== law with satisfies:")
    (println (pr-str (first (filter (comp seq :satisfies) (vals (:laws s))))))
    (println "=== requirements metadata keys:")
    (println (pr-str (get-in s [:metadata :requirements])))
    (println "=== slot-state type:")
    (println (pr-str (get-in contract/spec [:types :proved_todo.v1/slot-state])))
    (println "=== todo-reply fields-by-number 2:")
    (println (pr-str (get-in contract/spec [:types :proved_todo.v1/todo-reply :wire :proto :fields-by-number 2])))
    (println "=== refine obligations of one triple:")
    (let [triple (get-in s [:metadata :refine/triples [:add 1]])]
      (println (pr-str triple))
      (println (pr-str (refine/obligations {:types (:types s) :vars (get-in s [:metadata :refine/vars])} triple)))
      (println "=== triple with out-of-frame slot:")
      (println (pr-str (refine/obligations {:types (:types s) :vars (get-in s [:metadata :refine/vars])}
                                           (assoc triple :frame #{:next :live})))))
    (println "=== compat:")
    (println (pr-str (compat/check-compatibility {:lower true}
                                                 (:compat/required (:metadata s))
                                                 (:compat/provided (:metadata s)))))
    (println "=== slot-state ADT variants:")
    (println (pr-str (h/type-variants :ProvedTodoV1SlotState)))
    (println "=== reply->wire of a refusal:")
    (println (pr-str (codec/reply->wire (backend/refusal :over-limit "two live"))))
    (println "=== command-plan :variants arms:")
    (println (pr-str (map :arm (:variants codec/command-plan))))
    (println "=== ui affordances keys:")
    (println (pr-str (keys ui/affordances)))
    (println "=== flow violations on s:")
    (println (pr-str (flow/flow-violations s)))
    (println "=== flow fields of state:")
    (println (pr-str (get-in s [:types :proved-todo/state :flow/fields])))
    (println "=== flow violations with no lattice:")
    (println (pr-str (flow/flow-violations (dissoc s :flow/lattice))))
    (println "=== law count:")
    (println (count (:laws s)))
    (println "=== laws checked-on transition count:")
    (println (count (filter #(get-in (val %) [:checked-on :transition]) (:laws s)))))
  (shutdown-agents))
