(ns proved-todo.ui-client
  "The frontend/UI side, portable `.cljc` exactly as a browser would ship it.

   It holds a UI state machine, an affinity table (action -> command), and a
   reply renderer that matches the `TodoReply` oneof through an EXHAUSTIVE
   `adt-case`: a third arm added to the proto breaks this file at expansion
   instead of falling through at run time.

   The affinity table is the ACTION-COVERAGE contract. It is keyed by the
   backend tool keyword, and `proved-todo.spec/ui-actions` is the same table's
   declared intent, so the parity test can assert both directions: every
   backend tool has an affordance here, and every affordance names a real
   tool. The tool names are the ones `autonomous` derives (`:todos/add` is
   `todos_add`), so the UI dispatches the same strings the agent does."
  (:require [hive-dsl.adt :as h]
            [proved-todo.generated.adt :as _adt]
            [proved-todo.spec :as spec]))

;; SPDX-License-Identifier: LicenseRef-Proprietary

;; ---------------------------------------------------------------------------
;; UI state
;; ---------------------------------------------------------------------------

(def initial
  "The UI state a page starts in: no reply, no error, every tool idle."
  {:ui/reply nil
   :ui/busy? false
   :ui/armed nil
   :ui/history []})

(defn armed
  "Arm `action` for the next submit (a click on the Remove button, then a
   confirmation). Arming twice different actions replaces the first."
  [state action]
  (assoc state :ui/armed action))

(defn disarm [state] (assoc state :ui/armed nil))

;; ---------------------------------------------------------------------------
;; Affordances: exactly one per backend tool
;; ---------------------------------------------------------------------------

(def affordances
  "The whole UI surface, by backend tool keyword. `:kind` is how it renders,
   `:command` the `TodoCommand` arm it sends (nil for a read). `spec/ui-actions`
   declares the same table; the parity test compares them."
  {:todos/add {:kind :form :label "Add" :command :add :fields [:text]}
   :todos/complete {:kind :button :label "Complete" :command :complete}
   :todos/reopen {:kind :button :label "Reopen" :command :reopen}
   :todos/remove {:kind :button :label "Remove" :command :remove :destructive? true}
   :todos/state {:kind :view :label "List" :command nil}})

(def actions
  "Every action the UI can dispatch, in menu order."
  [:todos/state :todos/add :todos/complete :todos/reopen :todos/remove])

(defn affordance
  "The affordance of `action`, or nil when the UI does not offer it."
  [action]
  (get affordances action))

(defn renderable
  "The rendered control of `action`: what a page draws. Nil for an unknown
   action, so a menu built by `actions` can never draw nothing."
  [action]
  (when-let [{:keys [kind label fields destructive?]} (affordance action)]
    (cond-> {:action action :kind kind :label label}
      fields (assoc :fields fields)
      destructive? (assoc :destructive? true))))

;; ---------------------------------------------------------------------------
;; Dispatch
;; ---------------------------------------------------------------------------

(defn command-wire
  "The wire map a submit of `action` sends, or nil when `action` commands
   nothing (a read) or `args` is missing its payload.

   The slot is taken from `args` (`{:slot n :text s}`); a form's `text` is
   required, every other command needs only the slot."
  [action args]
  (when-let [command (:command (affordance action))]
    (case command
      :add (when-let [text (:text args)]
             {:add {:slot (:slot args) :text text}})
      :complete (when-let [slot (:slot args)] {:complete {:slot slot}})
      :reopen (when-let [slot (:slot args)] {:reopen {:slot slot}})
      :remove (when-let [slot (:slot args)] {:remove {:slot slot}})
      nil)))

(defn submit
  "Perform a UI submit of `action` with `args`.

   `invoke` is the host's transport — a real tool call in the browser, a stub in
   a test. The UI never touches the store itself, so the same dispatcher drives
   both a human click and the agent.

   Answers `[reply state']`, or nil when the UI cannot make the call (a read
   action, or a missing payload). The state disarms and goes busy until
   `receive` settles it."
  [state action args invoke]
  (when-let [command (command-wire action args)]
    ;; A transport answers the reply wire map itself; a transport written to
    ;; answer `[reply ...]` (a page that also hands back its own state) is
    ;; read from its first element. Either shape is accepted, so the browser
    ;; adapter and a test stub both drive this unchanged.
    (let [answer (invoke command)
          reply  (if (map? answer) answer (first answer))]
      [reply (-> state (disarm) (assoc :ui/busy? true))])))

;; ---------------------------------------------------------------------------
;; Receiving a reply: exhaustive over the oneof
;; ---------------------------------------------------------------------------

(defn receive
  "`state` after reply `reply` (a wire `TodoReply`) to `action`.

   The oneof is matched EXHAUSTIVELY through the generated ADT, so every arm of
   the proto has a rendering and a third arm cannot be silently ignored. The
   whole ADT value is kept on `:ui/reply` — variant included — so `state-view`,
   `banner` and `refusal?` read which arm it was from the value itself, rather
   than from a sibling the renderer would have to keep in step."
  [state action reply]
  (if-not (h/adt-valid? reply)
    (-> state (assoc :ui/busy? false)
        (update :ui/history conj {:action action :error :malformed-reply}))
    (h/adt-case ProvedTodoV1TodoReplyReply reply
      :proved_todo.v1.todo-reply.reply/ok
      (-> state
          (assoc :ui/busy? false :ui/reply reply)
          (update :ui/history conj {:action action :accepted? true}))

      :proved_todo.v1.todo-reply.reply/refusal
      (-> state
          (assoc :ui/busy? false :ui/reply reply)
          (update :ui/history conj {:action action :error (:value reply)})))))

(defn refusal?
  "True when the last reply was a refusal."
  [state]
  (= :proved_todo.v1.todo-reply.reply/refusal
     (:adt/variant (:ui/reply state))))

(defn state-view
  "The list `state` is showing, or nil when it holds no accepted reply."
  [state]
  (when (and (:ui/reply state)
             (= :proved_todo.v1.todo-reply.reply/ok (:adt/variant (:ui/reply state))))
    (get-in state [:ui/reply :value :state])))

(defn banner
  "The message a refusal shows, or nil."
  [state]
  (when-let [r (:ui/reply state)]
    (when (= :proved_todo.v1.todo-reply.reply/refusal (:adt/variant r))
      (:message (:value r)))))
