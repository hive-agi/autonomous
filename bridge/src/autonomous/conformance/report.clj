(ns autonomous.conformance.report
  "The verdict of a conformance run. Pure.

   Language:
   CaseRow  {:id :says :status}, with :step (0-based), :request, :answer and
            :problem when its :status is :failed.
   Row      {:level :status :cases}, :status one of :passed, :failed and
            :unsupported.
   Report   the Rows of the levels that were run."
  (:require [autonomous.conformance.pattern :as pattern]
            [autonomous.mcp.json :as json]))

(defn passed?
  "L0 Promote: did this Row or CaseRow pass?"
  [row]
  (= :passed (:status row)))

(defn row
  "L1 Promote: the Row of level `id` whose CaseRows are `cases`. A level that
   ran no case has failed: nothing was shown."
  [id cases]
  {:level id :cases cases
   :status (if (and (seq cases) (every? passed? cases)) :passed :failed)})

(defn unsupported
  "L1 Promote: the Row of level `id` the runtime does not support: a failure
   when the level was `required?`."
  [id required?]
  {:level id :cases [] :status (if required? :failed :unsupported)})

(defn conformant?
  "L1 Promote: true when a level of `report` passed and none failed."
  [report]
  (boolean (and (some passed? report) (not-any? #(= :failed (:status %)) report))))

;; =============================================================================
;; As text
;; =============================================================================

(defn- shown
  "L0 Promote: `x` as a person reads it."
  [x]
  (if (= pattern/absent x) "nothing" (json/write x)))

(defn- difference
  "L1 Promote: the line that says where an answer differs."
  [{:keys [path expected actual]}]
  (str "          at " (json/write path) " expected " (shown expected) ", found " (shown actual)))

(defn- case-lines
  "L1 Promote: a CaseRow as lines."
  [{:keys [id says step request answer problem] :as c}]
  (if (passed? c)
    [(str "  ok      " id "  " says)]
    [(str "  FAILED  " id "  " says)
     (str "          step " (inc step) " sent " (json/write request))
     (str "          answered " (json/write answer))
     (difference problem)]))

(defn- row-lines
  "L1 Promote: a Row as lines."
  [{:keys [level status cases]}]
  (into [(str level ": " (name status))] (mapcat case-lines) cases))

(defn- verdict
  "L1 Promote: the last line of `report`."
  [report]
  (let [cases (mapcat :cases report)]
    (str (count (filter passed? cases)) " of " (count cases) " cases passed: "
         (if (conformant? report) "conformant" "NOT conformant"))))

(defn lines
  "L2 Promote: Report `report` as lines a person reads."
  [report]
  (conj (into [] (mapcat row-lines) report) (verdict report)))
