(ns autonomous.acceptance.testing
  "Portable test connectors for sampled cases and finite-model verdicts.

   The generator and model checker remain optional host-side tools. This
   namespace consumes their values, records sampling provenance in an otherwise
   data-only plan, and normalizes assurance without implying runtime evidence."
  (:require [autonomous.acceptance.plan :as plan]
            [autonomous.domain.answer :as answer]))

(defn sampled-cases
  "Tag the sorted label-to-input map returned by a schema sampler.

   A sample remains :sampled even if its values happen to visit every state.
   The seed and exact generated input are retained for plan and receipt
   provenance."
  [seed labeled-inputs]
  (mapv (fn [[label input]]
          {:sample/label label
           :sample/seed seed
           :sample/input input
           :sample/coverage :sampled})
        (sort-by (comp str key) labeled-inputs)))

(defn compile-sampled
  "Build a workflow from one sampled input and compile it with the real planner.

   workflow-for is an app-owned function from generated input to workflow
   declaration. On success the returned plan carries the exact seed, label and
   input. Planner refusals pass through unchanged."
  [workflow-for sample]
  (let [compiled (plan/generate (workflow-for (:sample/input sample)))]
    (answer/bind compiled
                 (fn [p]
                   (answer/ok
                    (assoc p :plan/generation
                           (select-keys sample [:sample/label :sample/seed
                                                :sample/input :sample/coverage])))))))

(defn compile-counterexample
  "Compile an app-owned workflow selected from one normalized model violation.

   The caller supplies workflow-for; this connector never guesses how abstract
   model commands map to application effects. The plain counterexample and its
   path are retained on the compiled plan for diagnosis or later replay."
  [workflow-for violation]
  (if-not (and (map? violation) (seq (:path violation)))
    (answer/refusal :missing-model-counterexample
                    "a model counterexample must carry a non-empty :path"
                    {:violation violation})
    (let [compiled (plan/generate (workflow-for violation))]
      (answer/bind compiled
                   (fn [p]
                     (answer/ok
                      (assoc p :plan/model-counterexample violation)))))))

(defn recife-verdict
  "Normalize hive-recife.core/check! output while preserving the caller pin.

   Recife is optional and stays outside this namespace's dependencies. A skip
   is incomplete, and unknown statuses are also incomplete."
  [pin result]
  {:recife/pin pin
   :recife/status (case (:status result)
                    :ok :passed
                    :fail :failed
                    :skip :incomplete
                    :incomplete)
   :recife/details (:details result)})

(defn model-verdict
  "Normalize finite checker output without conflating it with runtime evidence.

   A concrete invariant counterexample is :failed even when search truncated.
   Goal dead-ends count only after complete exploration. Truncation or vacuity
   without a counterexample is :incomplete."
  [{:keys [ok? truncated? invariant-violations dead-ends vacuity states]}]
  (let [violations (vec invariant-violations)
        complete? (not truncated?)
        status (cond
                 (seq violations) :failed
                 vacuity :incomplete
                 (not complete?) :incomplete
                 (seq dead-ends) :failed
                 ok? :passed
                 :else :incomplete)]
    {:model/status status
     :model/truncated? (boolean truncated?)
     :model/states states
     :model/vacuity vacuity
     :model/violations violations
     :model/dead-ends (when complete? (vec dead-ends))}))
