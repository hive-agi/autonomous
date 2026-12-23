(ns autonomous.conformance
  "Does a runtime speak the autonomous protocol? The cases are data
   (resources/autonomous/protocol/v1/conformance.json), so a runtime in any
   language is judged by the same ones, and a runner in any language can
   read them. This is the reference runner.

   The runtime under test registers the app kit.json describes. A `send` is
   all the runner needs of it: (fn [request] answer), both JSON data with
   string keys. `channel-send` makes one of any bridge channel, so a
   websocket, an HTTP endpoint and an nREPL are tested alike.

   Language:
   Pattern  what a step expects; an object matches by the keys it names.
   Step     one request and the pattern of its answer.
   Case     steps run in order, stopping at the first that fails.
   Level    a group of cases. Only core is required; a runtime that answers
            unknown-op to a level's probe does not support it.
   Report   {:level :status :cases}, one per level."
  (:require [autonomous.bridge.port :as port]
            [autonomous.domain.message :as message]
            [autonomous.domain.naming :as naming]
            [autonomous.mcp.json :as json]
            [autonomous.runtime.registry :as registry]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def resource-root "autonomous/protocol/v1/")

(defn load-json
  "Collect: the JSON data of protocol resource `path`, e.g. \"kit.json\"."
  [path]
  (json/read-data (slurp (io/resource (str resource-root path)))))

;; =============================================================================
;; Patterns (pure)
;; =============================================================================

(defn- whole? [x]
  (or (integer? x) (and (number? x) (== x (Math/rint (double x))))))

(def ^:private json-types
  {"string"    string?
   "number"    number?
   "integer"   whole?
   "boolean"   boolean?
   "object"    map?
   "array"     sequential?
   "null"      nil?
   "any"       (constantly true)
   "tool-name" naming/valid-tool-name?})

(defn- operator
  "The [name operand] of pattern `p` when it is an operator, an object whose
   one key starts with $."
  [p]
  (when (and (map? p) (= 1 (count p)))
    (let [[k v] (first p)]
      (when (and (string? k) (= \$ (first k))) [k v]))))

(defn- mismatch [path expected actual]
  {:path path :expected expected :actual actual})

(declare problem)

(defn- object-problem [bound path p v]
  (if (map? v)
    (some (fn [[k pk]]
            (if (contains? v k)
              (problem bound (conj path k) pk (get v k))
              (mismatch (conj path k) pk ::absent)))
          p)
    (mismatch path p v)))

(defn- array-problem [bound path p v]
  (if (and (sequential? v) (= (count p) (count v)))
    (some (fn [[i pi vi]] (problem bound (conj path i) pi vi))
          (map vector (range) p v))
    (mismatch path p v)))

(defn- distinct-at?
  "True when every map of `rows` holds a value of its own under `k`."
  [k rows]
  (and (every? #(contains? % k) rows)
       (or (empty? rows) (apply distinct? (map #(get % k) rows)))))

(defn- mentions?
  "True when a string or an object key somewhere in JSON value `v` contains
   `text`."
  [text v]
  (some #(and (string? %) (str/includes? % text)) (tree-seq coll? seq v)))

(defn- soon?
  "True when `v` is a time in epoch ms at most `ms` from now."
  [ms v]
  (and (whole? v) (<= v (+ (registry/now-ms) ms))))

(defn- operator-problem
  "Operators that hold patterns for the elements or the whole of `v` answer
   the innermost difference; the others compare `v` itself."
  [bound path [op operand :as p] v]
  (let [holds? (fn [q] (some #(nil? (problem bound path q %)) v))
        rows?  (sequential? v)
        whole  #(when-not % (mismatch path (into {} [p]) v))]
    (case op
      "$all"      (some #(problem bound path % v) operand)
      "$each"     (if rows?
                    (some (fn [[i x]] (problem bound (conj path i) operand x)) (map-indexed vector v))
                    (whole false))
      "$type"     (whole ((json-types operand) v))
      "$get"      (whole (= (get bound operand) v))
      "$or"       (whole (some #(nil? (problem bound path % v)) operand))
      "$has"      (whole (and rows? (every? holds? operand)))
      "$lacks"    (whole (and rows? (not-any? holds? operand)))
      "$distinct" (whole (and rows? (distinct-at? operand v)))
      "$nowhere"  (whole (not (mentions? operand v)))
      "$until"    (whole (soon? operand v)))))

(defn problem
  "Promote: nil when JSON value `v` matches pattern `p` under the values
   `bound` by earlier steps, else the first {:path :expected :actual} where
   it does not."
  ([bound p v] (problem bound [] p v))
  ([bound path p v]
   (if-let [o (operator p)]
     (operator-problem bound path o v)
     (cond
       (map? p)                       (object-problem bound path p v)
       (sequential? p)                (array-problem bound path p v)
       (and (number? p) (number? v))  (when-not (== p v) (mismatch path p v))
       :else                          (when-not (= p v) (mismatch path p v))))))

(defn- substitute
  "Pattern or request `x` with every {\"$get\": name} replaced by its value."
  [bound x]
  (let [[op operand] (operator x)]
    (cond
      (= "$get" op)   (get bound operand)
      (map? x)        (update-vals x #(substitute bound %))
      (sequential? x) (mapv #(substitute bound %) x)
      :else           x)))

(def default-caller
  "Who a step's request comes from when it names no one."
  {"actor" "kit-agent" "scopes" ["read" "write"]})

(defn step-request
  "Promote: the request step `step` sends, given the values `bound` so far."
  [bound step]
  (let [req (substitute bound (get step "request"))]
    (if (get step "bare") req (merge default-caller req))))

;; =============================================================================
;; Running
;; =============================================================================

(def ^:private retry-every-ms 25)

(defn- attempt
  "Boundary: [answer problem] of sending `request` until its answer matches
   `expect` or `within-ms` is up; once when `within-ms` is nil."
  [send bound request expect within-ms]
  (let [deadline (+ (registry/now-ms) (or within-ms 0))]
    (loop []
      (let [a (send request)
            p (problem bound expect a)]
        (if (and p (< (registry/now-ms) deadline))
          (do (Thread/sleep (long retry-every-ms)) (recur))
          [a p])))))

(defn run-case
  "Boundary: case `c` run through `send`: {:id :says :status}, with :step
   (0-based), :request, :answer and :problem when it failed."
  [send c]
  (let [head {:id (get c "id") :says (get c "says")}]
    (loop [bound {} i 0 [step & more] (get c "steps")]
      (if (nil? step)
        (assoc head :status :passed)
        (let [request (step-request bound step)
              [a p]   (attempt send bound request (get step "expect") (get step "within-ms"))]
          (if p
            (assoc head :status :failed :step i :request request :answer a :problem p)
            (recur (into bound (map (fn [[k path]] [k (get-in a path)])) (get step "bind"))
                   (inc i) more)))))))

(defn- supported?
  "Boundary: false when the runtime answers unknown-op to the level's probe."
  [send level]
  (let [probe (get level "probe")]
    (or (nil? probe)
        (not= "unknown-op" (get-in (send (merge default-caller probe)) ["error" "type"])))))

(defn- applicable?
  "Boundary: false when case `c` needs a level the runtime lacks."
  [send suite c]
  (if-let [needed (get c "needs")]
    (supported? send (some #(when (= needed (get % "level")) %) (get suite "levels")))
    true))

(defn- run-level [send suite required? level]
  (let [id (get level "level")]
    (if (supported? send level)
      (let [rows (into [] (comp (filter #(= id (get % "level")))
                                (filter #(applicable? send suite %))
                                (map #(run-case send %)))
                       (get suite "cases"))]
        {:level id :cases rows
         :status (if (and (seq rows) (every? #(= :passed (:status %)) rows)) :passed :failed)})
      {:level id :cases [] :status (if required? :failed :unsupported)})))

(defn run-suite
  "Boundary: the Report of every level run through `send`. opts: :levels, a
   set of level names to run, each of which must then be supported (default:
   every level, only core required), and :suite, the conformance data."
  ([send] (run-suite send {}))
  ([send {:keys [levels suite]}]
   (let [suite (or suite (load-json "conformance.json"))]
     (into []
           (comp (filter #(or (empty? levels) (contains? levels (get % "level"))))
                 (map #(run-level send suite (contains? (or (not-empty levels) #{"core"}) (get % "level")) %)))
           (get suite "levels")))))

(defn conformant?
  "Promote: true when a level of `report` passed and none failed. A level
   that ran no case has failed: nothing was shown."
  [report]
  (boolean (and (some #(= :passed (:status %)) report)
                (not-any? #(= :failed (:status %)) report))))

(defn channel-send
  "A `send` through bridge channel `channel` to its runtime `runtime-id`
   (nil: the one it picks)."
  [channel runtime-id]
  (fn [request]
    (message/write (port/-send channel (message/read-request request) runtime-id))))

;; =============================================================================
;; Report as text
;; =============================================================================

(defn- shown [x]
  (if (= ::absent x) "nothing" (json/write x)))

(defn- case-lines [{:keys [id says status step request answer problem]}]
  (if (= :passed status)
    [(str "  ok      " id "  " says)]
    [(str "  FAILED  " id "  " says)
     (str "          step " (inc step) " sent " (json/write request))
     (str "          answered " (json/write answer))
     (str "          at " (json/write (:path problem)) " expected " (shown (:expected problem))
          ", found " (shown (:actual problem)))]))

(defn report-lines
  "Promote: Report `report` as lines a person reads."
  [report]
  (let [passed (count (filter #(= :passed (:status %)) (mapcat :cases report)))
        total  (count (mapcat :cases report))]
    (-> (into []
              (mapcat (fn [{:keys [level status cases]}]
                        (into [(str level ": " (name status))] (mapcat case-lines) cases)))
              report)
        (conj (str passed " of " total " cases passed: "
                   (if (conformant? report) "conformant" "NOT conformant"))))))
