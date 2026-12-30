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
   Step     one request and the pattern of its answer
            (autonomous.conformance.pattern).
   Case     steps run in order, stopping at the first that fails.
   Level    a group of cases. Only core is required; a runtime that answers
            unknown-op to a level's probe does not support it.
   Report   what came of it (autonomous.conformance.report)."
  (:require [autonomous.bridge.port :as port]
            [autonomous.conformance.pattern :as pattern]
            [autonomous.conformance.report :as report]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.message :as message]
            [autonomous.mcp.json :as json]
            [autonomous.runtime.registry :as registry]
            [clojure.java.io :as io]))

(def resource-root "autonomous/protocol/v1/")

(defn load-json
  "Collect: the JSON data of protocol resource `path`, e.g. \"kit.json\"."
  [path]
  (json/read-data (slurp (io/resource (str resource-root path)))))

;; =============================================================================
;; A case
;; =============================================================================

(def default-caller
  "Who a step's request comes from when it names no one."
  {"actor" "kit-agent" "scopes" ["read" "write"]})

(defn step-request
  "L1 Promote: the request step `step` sends, given the values `bound` so far."
  [bound step]
  (let [request (pattern/substitute bound (get step "request"))]
    (if (get step "bare") request (merge default-caller request))))

(def ^:private retry-every-ms 25)

(defn- attempt
  "L3 Boundary: [answer problem] of sending `request` until its answer matches
   `expect` or `within-ms` is up; once when `within-ms` is nil."
  [send bound request expect within-ms]
  (let [deadline (+ (registry/now-ms) (or within-ms 0))]
    (loop []
      (let [a (send request)
            p (pattern/problem bound expect a)]
        (if (and p (< (registry/now-ms) deadline))
          (do (Thread/sleep (long retry-every-ms)) (recur))
          [a p])))))

(defn- kept
  "L1 Promote: `bound` with the values of answer `a` that `step` binds."
  [bound step a]
  (into bound (map (fn [[k path]] [k (get-in a path)])) (get step "bind")))

(defn- attempts
  "L4 Boundary: the first `attempt` of `step`'s `times` (default 1) whose
   answer is wrong, else the last."
  [send bound request {:strs [expect within-ms times] :or {times 1}}]
  (loop [n times]
    (let [[_ p :as end] (attempt send bound request expect within-ms)]
      (if (or p (<= n 1)) end (recur (dec n))))))

(defn- run-step
  "L4 Boundary: Ok of the values bound after `step`, the `i`th of its case, or
   an :error of what it sent and what is wrong with the answer."
  [send bound [i step]]
  (let [request (step-request bound step)
        [a p]   (attempts send bound request step)]
    (if p
      {:error {:step i :request request :answer a :problem p}}
      (answer/ok (kept bound step a)))))

(defn run-case
  "L4 Boundary: the CaseRow of case `c` run through `send`."
  [send c]
  (let [end (answer/reduce-answer (partial run-step send) {} (map-indexed vector (get c "steps")))]
    (merge {:id (get c "id") :says (get c "says") :status (if (answer/ok? end) :passed :failed)}
           (:error end))))

;; =============================================================================
;; A level, and all of them
;; =============================================================================

(defn- supported?
  "L3 Boundary: false when the runtime answers unknown-op to the probe of
   `level`; a level without one is asked for in any case."
  [send level]
  (let [probe (get level "probe")]
    (or (nil? probe)
        (not= "unknown-op" (get-in (send (merge default-caller probe)) ["error" "type"])))))

(defn- applicable?
  "L3 Boundary: false when case `c` needs a level of `suite` the runtime
   lacks."
  [send suite c]
  (if-let [needed (get c "needs")]
    (supported? send (some #(when (= needed (get % "level")) %) (get suite "levels")))
    true))

(defn- run-level
  "L4 Boundary: the Row of `level` of `suite` run through `send`."
  [send suite required? {id "level" :as level}]
  (if (supported? send level)
    (report/row id (into [] (comp (filter #(= id (get % "level")))
                                  (filter #(applicable? send suite %))
                                  (map #(run-case send %)))
                         (get suite "cases")))
    (report/unsupported id required?)))

(defn run-suite
  "L4 Boundary: the Report of every level run through `send`. opts: :levels, a
   set of level names to run, each of which must then be supported (default:
   every level, only core required), and :suite, the conformance data."
  ([send] (run-suite send {}))
  ([send {:keys [levels suite]}]
   (let [suite    (or suite (load-json "conformance.json"))
         required (or (not-empty levels) #{"core"})
         asked?   (if (seq levels) #(contains? levels (get % "level")) any?)]
     (mapv #(run-level send suite (contains? required (get % "level")) %)
           (filter asked? (get suite "levels"))))))

(defn channel-send
  "L3 Boundary: a `send` through bridge channel `channel` to its runtime
   `runtime-id` (nil: the one it picks)."
  [channel runtime-id]
  (fn [request]
    (message/write (port/-send channel (message/read-request request) runtime-id))))
