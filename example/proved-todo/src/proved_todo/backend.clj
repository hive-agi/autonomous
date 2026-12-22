(ns proved-todo.backend
  "The backend runtime: the proved machine, driven through `autonomous` tools.

   Nothing here decides anything. Every command is decoded into the generated
   `TodoCommand` ADT, dispatched by an EXHAUSTIVE `adt-case` (so a fifth command
   added to the proto breaks this file at expansion), and applied by the machine
   transition whose guard the proven spec declares. A command whose guard does
   not hold is refused with the `TodoReply` refusal ADT — never silently
   ignored — and every accepted transition is journaled by `autonomous`, so the
   agent, the human and the tests read one record of what happened.

   Boundaries validate with the generated Malli registry, which is the proto's
   own projection: a bad slot or an empty text never reaches the machine."
  (:require [autonomous.core :as a]
            [hive-domain.expr :as expr]
            [hive-dsl.adt :as h]
            [proved-todo.generated.adt :as adt]
            [proved-todo.generated.codec :as codec]
            [proved-todo.spec :as spec]
            [clojure.walk]
            [proved-todo.generated.domain :as contract]))

;; SPDX-License-Identifier: LicenseRef-Proprietary

(declare snapshot-of execute)

;; ---------------------------------------------------------------------------
;; Reply values
;; ---------------------------------------------------------------------------

(defn refusal
  "A typed refusal value: the refusal arm of `TodoReply`."
  [type message]
  {:adt/type :ProvedTodoV1TodoReplyReply
   :adt/variant :proved_todo.v1.todo-reply.reply/refusal
   :value {:type (name type) :message message}})

(defn ok
  "An accepted reply value carrying `state`."
  [state message]
  {:adt/type :ProvedTodoV1TodoReplyReply
   :adt/variant :proved_todo.v1.todo-reply.reply/ok
   :value {:state (snapshot-of state) :message message}})

(defn ok-reply?
  "True when `reply` is the accepted arm."
  [reply]
  (= :proved_todo.v1.todo-reply.reply/ok (:adt/variant reply)))

;; ---------------------------------------------------------------------------
;; The machine
;; ---------------------------------------------------------------------------

(def machine
  "The machine of the proved spec, read once."
  (delay (get-in (spec/spec) [:machines spec/machine-id])))

(defn transition-for
  "The transition implementing `command` on `slot`, or nil when the machine
   declares none. A remove picks the open or the done transition from the
   state; every other command has exactly one."
  [command slot state]
  (let [transitions (:transitions @machine)
        action (if (= :remove command)
                 (if (= :done (get state (keyword (str "slot-" slot))))
                   "remove-done" "remove-open")
                 (name command))]
    ;; `action` is already a string; `str` of a KEYWORD would carry its colon
    ;; and name the wrong transition (`:proved-todo/:add-1`).
    (get transitions (keyword spec/run (str action "-" slot)))))

(defn enabled?
  "True when `transition`'s guard holds in `state`."
  [transition state]
  (true? (expr/evaluate (:guard transition) {:state state})))

(defn step
  "`state` after `transition`, by evaluating its updates against `state`."
  [transition state]
  (into state
        (map (fn [[k expression]] [k (expr/evaluate expression {:state state})]))
        (:updates transition)))

;; ---------------------------------------------------------------------------
;; The store
;; ---------------------------------------------------------------------------

(def store
  "The one list this runtime serves. The machine state only: a todo's text is a
   wire fact no guard reads, so it lives in `texts` beside it and never changes
   a proof obligation."
  (atom nil))

(def texts
  "Slot -> the text of the todo allocated there."
  (atom {}))

(defn fresh
  "A fresh list: every slot free, id 1 next, nothing live, note empty."
  []
  (assoc (get-in @machine [:initial]) :note ""))

(defn snapshot-of
  "The wire view of `state`: the public counts, the note, and the allocated
   slots only (a free slot holds no todo)."
  [state]
  {:live (:live state) :done (:done state) :next (:next state)
   :note (:note state)
   :slot (vec (for [r [1 2 3]
                    :let [s (keyword (str "slot-" r))]
                    :when (not= :free (get state s))]
                {:id r :state (get state s) :text (get @texts r "")}))})

;; ---------------------------------------------------------------------------
;; Applying a command
;; ---------------------------------------------------------------------------

(defn- outcome
  "`[reply next-state]` of `transition` accepted in `state`, with `label`."
  [transition state label]
  [(ok (step transition state) label) (step transition state)])

(defn- guarded
  "`[reply next-state]` of `command` on `slot`: refused with `reason` unless the
   transition exists and its guard holds, accepted otherwise."
  [state command slot reason label]
  (let [t (when (<= 1 slot 3) (transition-for command slot state))]
    (cond
      (not (<= 1 slot 3))
      [(refusal :out-of-slots (str "slot " slot " is outside 1..3")) state]

      (not (and t (enabled? t state)))
      [(refusal reason (str "cannot " (name command) " at slot " slot)) state]

      :else (outcome t state (label slot)))))

(defn apply-command
  "`[reply next-state]` of one decoded command value against `state`.

   Both arms of the oneof are matched through the generated ADT, so adding a
   command to the proto is a compile error until this fn handles it. The slot
   range is checked here; the machine's own guard decides the rest, which is
   what makes an over-limit add and a resurrect different refusals."
  [state command]
  (h/adt-case ProvedTodoV1TodoCommandCommand command
    :proved_todo.v1.todo-command.command/add
    (let [{:keys [slot text]} (:value command)]
      (if-not (<= 1 slot 3)
        [(refusal :out-of-slots (str "slot " slot " is outside 1..3")) state]
        (let [t (transition-for :add slot state)]
          (cond
            (not (enabled? t state))
            [(refusal (if (>= (:live state) spec/limit) :over-limit :out-of-slots)
                      (str "cannot add at slot " slot ": ids are handed out in order "
                           "and at most " spec/limit " todos are live"))
             state]

            :else (let [next (step t state)]
                    (swap! texts assoc slot text)
                    [(ok next (str "added at slot " slot)) next])))))

    :proved_todo.v1.todo-command.command/complete
    (guarded state :complete (:slot (:value command)) :slot-not-open
             #(str "completed slot " %))

    :proved_todo.v1.todo-command.command/reopen
    (guarded state :reopen (:slot (:value command)) :slot-not-done
             #(str "reopened slot " %))

    :proved_todo.v1.todo-command.command/remove
    (guarded state :remove (:slot (:value command)) :slot-not-live
             #(str "removed slot " %))))

(defn command-of
  "The decoded command value of a `{:command wire}` input, or nil when the wire
   map is not exactly one arm. Total: a malformed map answers nil."
  [{:keys [command]}]
  (codec/wire->command command))

;; ---------------------------------------------------------------------------
;; The runtime
;; ---------------------------------------------------------------------------

(def reply-input
  "The boundary input of every mutating tool: one arm of `TodoCommand`, its
   payload validated where the payload exists."
  [:map {:closed true}
   [:command
    [:multi {:dispatch (comp some? first seq)}
     [true :any]
     [false :any]]]])

(defn- inline
  "`schema` with every type id of the generated contract replaced by that
   type's own schema, recursively, so a tool's input schema stands alone (the
   runtime compiles it without the contract's registry)."
  [schema]
  (let [types (:types contract/spec)]
    (clojure.walk/prewalk
     (fn [x] (if (and (qualified-keyword? x) (contains? types x))
               (inline (get-in types [x :schema]))
               x))
     schema)))

(defn command-input
  "The boundary input schema of the tool for `arm` of `TodoCommand`: exactly
   `{:command {arm payload}}`, the payload the proto's own message schema,
   with the slot narrowed to the backend's declared precondition (`slot >= 1`,
   `spec/backend-provided`) and an add's text non-empty. Closed at every
   level, so a second arm, no arm or an unknown key is refused by the runtime
   before the handler runs."
  [arm]
  (let [payload (inline (get-in contract/spec [:types :proved_todo.v1/todo-command :schema]))
        arm-schema (some (fn [entry] (when (and (vector? entry) (= arm (first entry)))
                                       (last entry)))
                         payload)
        narrowed (mapv (fn [entry]
                         (if (vector? entry)
                           (case (first entry)
                             :slot [:slot [:int {:min 1}]]
                             :text [:text [:string {:min 1}]]
                             entry)
                           entry))
                       arm-schema)]
    [:map {:closed true}
     [:command [:map {:closed true} [arm narrowed]]]]))

(defn register!
  "Install the tool surface and the app description on the bound runtime.
   Every tool declares its `:input` (`command-input`), so the runtime refuses
   a malformed call as `:invalid-args` at the boundary and the handler only
   ever sees one arm of the proto's own command."
  []
  (a/set-app-info!
   {:name "proved-todo"
    :description (str "A todo list proved against a DomainSpec: at most two live "
                      "todos, ids handed out in order, a removed id never returns. "
                      "Read todos_state first; it lists the allocated slots.")})
  (a/reg-tool :todos/state
    {:description "The current list: counts, the next id, the note and the allocated slots."
     :read-only? true
     :input [:map {:closed true}]
     :handler (fn [_ _] {:reply (codec/reply->wire (ok @store ""))})})
  (doseq [[id arm description] [[:todos/add :add "Add a todo at the next free slot (its text)."]
                                [:todos/complete :complete "Mark the todo at `slot` done."]
                                [:todos/reopen :reopen "Reopen the done todo at `slot`."]
                                [:todos/remove :remove "Remove the live todo at `slot` for good."]]]
    (a/reg-tool id
      {:description description
       :input (command-input arm)
       ;; A refusal is a normal answer, not an exception: the agent reads it and
       ;; corrects. Same ADT value the UI matches on. The whole args map is
       ;; handed on — `execute` reads its `:command` — so the tool path and the
       ;; human UI path meet in one function and not two.
       ;; `invoke-kind :fn` calls the handler with (args grant).
       :handler (fn [args _grant] {:reply (execute args)})})))

(defn execute
  "Apply the `{:command wire}` `input` (the path a tool handler and the human UI
   share). Journals every outcome. Answers the reply in wire form."
  [input]
  (let [decoded (command-of input)]
    (if-not decoded
      (let [r (refusal :unknown-command "a command carries exactly one arm")]
        (a/journal! {:kind :proved-todo/refused :type "unknown-command"})
        (codec/reply->wire r))
      (let [[reply next] (apply-command @store decoded)]
        (a/journal! {:kind :proved-todo/transition
                     :command (h/adt-variant decoded)
                     :slot (:slot (:value decoded))
                     :accepted? (ok-reply? reply)
                     :reply (codec/reply->wire reply)})
        (when (ok-reply? reply) (reset! store next))
        (codec/reply->wire reply)))))

(defn start!
  "Reset the store and the texts, register the surface, journal the startup."
  []
  (reset! store (fresh))
  (reset! texts {})
  (register!)
  (a/journal! {:kind :proved-todo/started :state (snapshot-of @store)}))
