(ns autonomous.sandbox.narrow
  "L1 Promote: what a program is given is never more than what its operator
   and its agent have. Limits only go down; tools only leave; and a program
   runs only while there is room for it. Pure."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.fleet :as fleet]
            [autonomous.domain.naming :as naming]
            [autonomous.sandbox.schema :as schema]
            [clojure.string :as str]))

(defn operator-limits
  "L1 Promote: the Limits no program exceeds: the defaults with what the
   configuration names in `requested` over them."
  [requested]
  (merge schema/default-limits requested))

(defn limits
  "L1 Promote: Limits `maximum` lowered by `requested`, the smaller number
   for each budget. Asking for more changes nothing."
  [maximum requested]
  (merge-with min maximum requested))

(defn tools
  "L1 Promote: the set of tool names `requested` narrows a program to, or
   nil when it names none."
  [requested]
  (when requested (into #{} (map naming/tool-name) requested)))

(defn- session-tool?
  "L1 Promote: true when MCP name `tool` is in the prefix every bridge
   reserves, here or, behind any fleet prefixes, on an app that is a bridge
   itself."
  [tool]
  (boolean (re-find #"(^|__)autonomous_" tool)))

(def ^:private session-tool
  "The refusal of a tool that belongs to a session."
  (answer/refusal :sandbox/session-tool "a program calls the app's tools, not a session's"))

(defn- not-listed
  "L1 Promote: the refusal of `tool`, which is not among the `allowed`."
  [allowed tool]
  (answer/refusal :sandbox/tool-not-listed (str tool " is not in this program's tools")
                  {:tools (vec (sort allowed))}))

(defn- hidden?
  "L1 Promote: true when `tool` has the form of a name another fleet cut
   short, which may stand for any tool of that fleet. A digested name below
   the full length was not cut, and shows all of what it stands for."
  [tool]
  (and (= naming/max-length (count tool))
       (str/includes? tool fleet/separator)
       (fleet/cut? tool)))

(def ^:private hidden-tool
  "The refusal of a name that does not show which tool it stands for."
  (answer/refusal :sandbox/hidden-tool
                  "another fleet shortened this name, so it does not show which tool it is; call it outside a program"))

(defn app-tool
  "L1 Promote: Ok of `tool`, the name a call has in the app that owns it, or
   the refusal of one that belongs to a session or may hide one that does."
  [tool]
  (cond (session-tool? tool) session-tool
        (hidden? tool)       hidden-tool
        :else                (answer/ok tool)))

(defn permitted
  "L1 Promote: Ok of the MCP name of `tool` when a program narrowed to
   `allowed` (nil: not narrowed) may ask for it, else a refusal. It widens
   nothing: the app still checks the agent's own grant. What the name
   resolves to is asked about by app-tool."
  [allowed tool]
  (let [tool (naming/tool-name tool)]
    (cond
      (session-tool? tool)                         session-tool
      (or (nil? allowed) (contains? allowed tool)) (answer/ok tool)
      :else                                        (not-listed allowed tool))))

;; =============================================================================
;; Room for one more program
;; =============================================================================

(defn- busy
  "L1 Promote: the refusal of a program there is no room for."
  [message]
  (answer/refusal :sandbox/busy message))

(defn admit
  "L1 Promote: Ok of `running` ({actor programs}) with one more program of
   `actor`, or a :sandbox/busy refusal when `programs` leaves no room."
  [running {:keys [per-actor total]} actor]
  (cond
    (<= per-actor (get running actor 0))
    (busy "you already run as many programs as this bridge allows; wait for one to end")

    (<= total (reduce + (vals running)))
    (busy "this bridge runs as many programs as it can; try again later")

    :else (answer/ok (update running actor (fnil inc 0)))))

(defn leave
  "L1 Promote: `running` with one program of `actor` fewer."
  [running actor]
  (let [n (dec (get running actor 0))]
    (if (pos? n) (assoc running actor n) (dissoc running actor))))
