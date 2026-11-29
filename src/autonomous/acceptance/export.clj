(ns autonomous.acceptance.export
  "Compile an app-owned workflow EDN file into a portable acceptance plan.

   Intake uses the EDN reader (never the Clojure reader/eval), requires one
   top-level map, then delegates to the same pure planner used by tests."
  (:require [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.edn :as edn]
            [clojure.java.io :as io])
  (:import (java.io PushbackReader)))

(defn- read-one-edn
  "Read exactly one safe EDN value from `path`. Unknown tags are rejected."
  [path]
  (with-open [reader (PushbackReader. (io/reader path))]
    (let [eof (Object.)
          opts {:eof eof
                :readers {}
                :default (fn [tag _]
                           (throw (ex-info "Tagged EDN values are not supported"
                                           {:tag tag})))}
          value (edn/read opts reader)
          trailing (when-not (identical? eof value) (edn/read opts reader))]
      (cond
        (identical? eof value)
        (answer/refusal :invalid-workflow "The workflow file is empty" {:path (str path)})

        (not (identical? eof trailing))
        (answer/refusal :invalid-workflow "The workflow file must contain exactly one EDN value"
                        {:path (str path)})

        (not (map? value))
        (answer/refusal :invalid-workflow "The workflow EDN value must be a map" {:path (str path)})

        :else (answer/ok value)))))

(defn print-plan
  "Render a plan as deterministic, reader-portable EDN."
  [plan]
  (wire/print-edn (receipt/canonical plan)))

(defn plan-graph
  "Project the compiled plan into a stable, tool-neutral graph.

   IDs are pairs of node kind and planner identity. Edge types map directly to
   Overarch relationships: :contains and :invokes and :discharges."
  [compiled-plan]
  (let [workflow-id (:workflow/id compiled-plan)
        cases (:plan/cases compiled-plan)
        workflow-node-id [:workflow workflow-id]
        case-node-id (fn [case] [:case (:case/id case)])
        step-node-id (fn [step] [:step (:step/id step)])
        operation-node-id (fn [case step]
                            [:operation (:case/id case) (:step/id step) (:op/id step)])
        check-node-id (fn [case check]
                        [:check (:case/id case) (:check/id check)])
        edge (fn [type from to]
               {:edge/id [type from to] :edge/type type :edge/from from :edge/to to})
        case-nodes (map (fn [case]
                          {:node/id (case-node-id case)
                           :node/type :case
                           :node/source-id (:case/id case)
                           :case/persona (:case/persona case)
                           :case/intent (:case/intent case)})
                        cases)
        step-nodes (mapcat (fn [case]
                             (map (fn [step]
                                    {:node/id (step-node-id step)
                                     :node/type :step
                                     :node/source-id (:step/id step)
                                     :step/index (:step/index step)
                                     :step/name (:step/name step)})
                                  (:case/steps case)))
                           cases)
        operation-nodes (mapcat (fn [case]
                                  (map (fn [step]
                                         {:node/id (operation-node-id case step)
                                          :node/type :operation
                                          :node/source-id (:op/id step)
                                          :op/effect (:op/effect step)
                                          :op/capability (:op/capability step)
                                          :op/contract (:op/contract step)
                                          :op/route (:op/route step)})
                                       (:case/steps case)))
                                cases)
        check-nodes (mapcat (fn [case]
                              (map (fn [check]
                                     {:node/id (check-node-id case check)
                                      :node/type :check
                                      :node/source-id (:check/id check)
                                      :check/obligation (:check/obligation check)
                                      :check/expect (:check/expect check)})
                                   (:case/checks case)))
                            cases)
        containment-edges (mapcat (fn [case]
                                    (let [case-id (case-node-id case)]
                                      (concat
                                       [(edge :contains workflow-node-id case-id)]
                                       (map (fn [step]
                                              (edge :contains case-id (step-node-id step)))
                                            (:case/steps case)))))
                                  cases)
        operation-edges (mapcat (fn [case]
                                  (map (fn [step]
                                         (edge :invokes (step-node-id step)
                                               (operation-node-id case step)))
                                       (:case/steps case)))
                                cases)
        check-edges (mapcat (fn [case]
                              (map (fn [check]
                                     (edge :discharges
                                           (step-node-id (some #(when (= (:step/id %) (:check/step check)) %)
                                                               (:case/steps case)))
                                           (check-node-id case check)))
                                   (:case/checks case)))
                            cases)]
    {:graph/format "autonomous.acceptance.graph/1"
     :graph/nodes (vec (concat [{:node/id workflow-node-id
                                 :node/type :workflow
                                 :node/source-id workflow-id
                                 :workflow/version (:workflow/version compiled-plan)}]
                               case-nodes step-nodes operation-nodes check-nodes))
     :graph/edges (vec (concat containment-edges operation-edges check-edges))}))

(defn print-graph
  "Project a compiled plan to deterministic, reader-portable graph EDN."
  [compiled-plan]
  (wire/print-edn (receipt/canonical (plan-graph compiled-plan))))

(defn compile-file
  "Safely read and compile the one workflow EDN value at `path`.

   Returns the planner's Answer. This function performs no app or runtime IO."
  [path]
  (try
    (answer/bind (read-one-edn path) plan/generate)
    (catch Exception e
      (answer/refusal :invalid-workflow
                      (or (ex-message e) "Could not read workflow EDN")
                      {:path (str path)}))))
