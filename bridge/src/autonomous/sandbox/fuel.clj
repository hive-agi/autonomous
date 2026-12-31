(ns autonomous.sandbox.fuel
  "L1 Promote: the fuel of a program over all its steps.

   {:left units, :slice units}: what no step was given yet, and what the next
   one gets. A host does not say how much of its fuel a step used, so a step
   is charged all it was given: the sum over the steps never exceeds the
   program's limit. A step stopped for want of fuel runs again with twice as
   much, which repeats no call. Pure.")

(def least
  "The least worth giving: a guest needs nearly this much to start."
  3000000)

(defn share
  "L1 Promote: the fuel of a program under `limits`: a slice for each step it
   can need, one more than its calls."
  [{:keys [fuel calls]}]
  {:left fuel :slice (max least (quot fuel (inc calls)))})

(defn grant
  "L1 Promote: the units the next step gets: a slice, or all that is left when
   that would not make two."
  [{:keys [left slice]}]
  (if (< left (* 2 slice)) left slice))

(defn spend
  "L1 Promote: `fuel` after the next step."
  [fuel]
  (update fuel :left - (grant fuel)))

(defn grow
  "L1 Promote: `fuel` with a slice twice as large, for a step that a slice was
   not enough for; nil when no more than that slice is left."
  [{:keys [left slice] :as fuel}]
  (when (< slice left) (assoc fuel :slice (* 2 slice))))

(defn step-left?
  "L1 Promote: true when there is a slice for one more step."
  [{:keys [left slice]}]
  (<= slice left))
