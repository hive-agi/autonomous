(ns proved-todo.spec
  "The SINGLE DomainSpec of the proved todo example.

   One value carries every obligation rung this example claims, so no two
   artifacts can drift: the contract authority is `proto/proved_todo/v1/todo.proto`
   and the generated registry under `proved-todo.generated.domain` is its Malli
   projection. On top of that contract this spec adds, in one place:

     * the machine        the proven three-slot / limit-2 todo machine, built by
                          `hive-domain.examples.todo` rather than restated, so
                          its invariants, step laws, liveness law and defective
                          twins are the ones the Ansatz kernel already checks
     * refinement triples `:refine` Hoare triples over the four commands: each
                          is `{P} stmt {Q}` with the truth of the operation as Q
     * information flow   `:flow/lattice` plus `:flow/level` labels and
                          `:derives` on every transition: the user's note is
                          `:personal` and never reaches a `:public` count
     * compatibility      `:compat` UI-required against backend-provided, the
                          behavioural-subtyping pair, with the pre/post direction
                          of each side stated
     * requirements       `:satisfies` on every law, tying it to a requirement id

   The machine's own state type has headroom (`:live`, `:done` up to 3 while the
   limit is 2) so an over-limit add stays INSIDE the type and the kernel sees it
   instead of closing the obligation vacuously. The wire `TodoState` says the
   same thing: `live`/`done` are plain int32 and the bound lives in the proofs."
  (:require [hive-domain.examples.todo :as todo]
            [hive-domain.flow :as flow]))

;; SPDX-License-Identifier: LicenseRef-Proprietary
;; SPDX-FileCopyrightText: Copyright (C) 2026 Pedro Gomes Branquinho. All Rights Reserved.

(def run
  "The id namespace the machine is built under, so this module's obligations
   never collide with another domain's."
  "proved-todo")

(def machine-id
  "The one machine of the example: the todo list."
  (keyword run "list"))

(def limit
  "How many todos may be live at once. The bound the machine's `live-bounded`
   invariant proves and the one the backend refuses over."
  todo/limit)

;; ---------------------------------------------------------------------------
;; The machine
;; ---------------------------------------------------------------------------

(defn base-spec
  "The proven todo machine under `run`, with its invariants, step laws and
   liveness law. `options` is `hive-domain.examples.todo`'s own: `{:twin ...}`
   builds a defective twin instead of the correct machine."
  ([] (base-spec {}))
  ([options] (todo/spec run options)))

(defn twin
  "The defective twin `twin` (`:over-limit`, `:id-reuse`, `:resurrect` or
   `:narrow-type`) under `run`. Each is the same declaration with ONE option
   changed, so a refusal names a real defect and not a different machine."
  [twin]
  (todo/twin-spec twin run))

;; ---------------------------------------------------------------------------
;; Requirements
;; ---------------------------------------------------------------------------

(def requirements
  "What the example is for. Each law names the ids it establishes through
   `:satisfies`, so a reader (and the coverage check) can go from requirement to
   obligation and back. A requirement no law can speak about (the note is a wire
   fact no guard reads; UI parity is a table comparison) is established by
   another rung and named in `established-by` instead."
  {:req/limit "at most two todos are live at once"
   :req/no-id-reuse "an id is never handed out twice"
   :req/gone-final "a removed todo never comes back"
   :req/note-private "the user's note stays :personal and never reaches a count"
   :req/ui-parity "every backend action has exactly one UI affordance"})

(def established-by
  "The requirements no law states, and the rung that establishes each instead:
   the two-command comparison of `flow/flow-violations` and the action-coverage
   table the parity test walks. Naming them keeps `requirements` honest, so the
   coverage test can demand that every requirement be established SOMEWHERE
   rather than pretend a law speaks about a field no law reads."
  {:req/note-private :flow
   :req/ui-parity :ui-parity})

;; ---------------------------------------------------------------------------
;; Hoare refinement triples
;; ---------------------------------------------------------------------------

(def ^:private frame
  "The variables a command may change: the three slots, and the three counters."
  #{:slot-1 :slot-2 :slot-3 :next :live :done})

(defn- slot
  "The state field of slot `r`."
  [r]
  (keyword (str "slot-" r)))

(defn- var-of [x] [:var x])

(defn command-of
  "The command a transition id belongs to: its name with the `-<slot>` suffix
   removed and, for a remove, the `-open` / `-done` state folded in. The
   machine has five transition families per slot for four commands."
  [transition-id]
  (let [n (name transition-id)]
    (keyword (-> n
                 (clojure.string/replace #"-[0-9]+$" "")
                 (clojure.string/replace #"^remove-(open|done)$" "remove")))))

(defn transition-command
  "The proto `TodoCommand` arm a machine transition id implements."
  [transition-id]
  {:add :add :complete :complete :reopen :reopen :remove :remove}
  (command-of transition-id))

(defn add-triple
  "`{P} add(r) {Q}`: from a free slot `r` that is the next id and, above the
   limit, with fewer than two live todos, the slot opens and the counters move."
  [r]
  (let [s (slot r)]
    {:pre (if (> r 2)
            [:and [:var :next] [:= [:var :next] r] [:< [:var :live] 2]]
            [:and [:var :next] [:= [:var :next] r]])
     :post [:and [:= (var-of s) :open]
            [:= [:var :next] [:+ [:var :next] 1]]
            [:= [:var :live] [:+ [:var :live] 1]]]
     :frame frame
     :stmt [:assign {s :open
                     :next [:+ [:var :next] 1]
                     :live [:+ [:var :live] 1]}]}))

(defn complete-triple
  "`{P} complete(r) {Q}`: an open slot becomes done and the done count rises."
  [r]
  (let [s (slot r)]
    {:pre [:= (var-of s) :open]
     :post [:and [:= (var-of s) :done] [:= [:var :done] [:+ [:var :done] 1]]]
     :frame frame
     :stmt [:assign {s :done :done [:+ [:var :done] 1]}]}))

(defn reopen-triple
  "`{P} reopen(r) {Q}`: a done slot is open again and the done count falls."
  [r]
  (let [s (slot r)]
    {:pre [:= (var-of s) :done]
     :post [:and [:= (var-of s) :open] [:= [:var :done] [:- [:var :done] 1]]]
     :frame frame
     :stmt [:assign {s :open :done [:- [:var :done] 1]}]}))

(defn remove-triple
  "`{P} remove(r) {Q}`: an open or done slot is gone, and `:gone` is final."
  [r]
  (let [s (slot r)]
    {:pre [:in (var-of s) #{:open :done}]
     :post [:and [:= (var-of s) :gone] [:= [:var :live] [:- [:var :live] 1]]]
     :frame frame
     :stmt [:assign {s :gone :live [:- [:var :live] 1]}]}))

(defn triples
  "The refinement triple of every (command, slot) pair, by `[command slot]`.
   These are the four commands of the proto, one triple per slot each."
  []
  (into {}
        (for [r [1 2 3]
              [command f] [[:add add-triple] [:complete complete-triple]
                           [:reopen reopen-triple] [:remove remove-triple]]]
          [[command r] (f r)])))

(def triple-vars
  "Program variable -> the state type of the slot / counter it stands for, for
   the refinement checker. Every variable a triple may name is typed here."
  {:slot-1 :proved-todo.state/slot :slot-2 :proved-todo.state/slot
   :slot-3 :proved-todo.state/slot :next :proved-todo.state/counter
   :live :proved-todo.state/counter :done :proved-todo.state/counter})

;; ---------------------------------------------------------------------------
;; Information flow
;; ---------------------------------------------------------------------------

(def flow
  "The information-flow annotation: a three-level lattice and the labels.

   `:note` is the only `:personal` state and nothing derives from it, so a
   public count can never carry what the user typed. `:next` is `:internal`:
   it is not shown, and it reaches the public slots and the public `live` count
   through every add guard — a real narrowing flow, declassified below with a
   reason rather than quietly re-labelled `:public`."
  {:flow/lattice [:public :internal :personal]
   :labels {:note :personal
            :next :internal
            :live :public
            :done :public
            :slot-1 :public :slot-2 :public :slot-3 :public}})

(def declassify
  "Why an `:internal` id may reach the `:public` slots and live count: the
   allocator is a counter, so what it releases is the shape of the request
   order (which free id came next), never its content."
  {:from :internal :to :public
   :reason "the next id is a counter, not user content"})

(defn derives-of
  "`:derives` of one transition: every variable its update writes, mapped to the
   variables it may be derived from. The guard reads are IMPLICIT dependencies
   and are included — a guard on `:next` or on a slot decides, and so leaks
   into, the variable it guards — which is exactly `flow/dependencies`."
  [transition]
  (if (:derives transition) transition (assoc transition :derives {})))

;; ---------------------------------------------------------------------------
;; Compatibility: UI requires, backend provides
;; ---------------------------------------------------------------------------

(def ui-required
  "What the UI needs of a backend, in the behavioural-subtyping pair.

   The UI demands MORE of its own input (precondition: the slot it addresses is
   inside the model, 1..3, because it renders at most three rows) and accepts
   LESS of the answer (postcondition: any arm of the reply oneof at all)."
  {:name :ui-required
   :params {:slot :proved-todo.v1/slot
            :reply-arm :proved-todo.v1/reply-arm}
   :pre [:and [:>= [:var :slot] 1] [:<= [:var :slot] 3]]
   :post [:in [:var :reply-arm] #{:ok :refusal}]})

(def backend-provided
  "What the backend supplies. A WEAKER precondition (any slot from 1 up: a
   slot past the model is answered with a typed `out-of-slots` refusal, not
   rejected) and the same postcondition (the reply oneof has exactly the two
   arms the UI accepts).

   Both halves are the direction a caller can rely on: every call the UI can
   make is one the backend honours, and everything the backend promises is at
   least what the UI needs."
  {:name :backend-provided
   :params {:slot :proved-todo.v1/slot
            :reply-arm :proved-todo.v1/reply-arm}
   :pre [:>= [:var :slot] 1]
   :post [:in [:var :reply-arm] #{:ok :refusal}]})

(def ui-reply-arms
  "How a reply arm is shown. The UI matches every arm of the oneof, so a third
   arm added to the proto breaks the UI's `adt-case` at expansion instead of
   falling through at run time."
  {:ok {:kind :state-panel}
   :refusal {:kind :banner}})

(def ui-actions
  "The UI affordances, one per backend tool, by the tool keyword the UI
   dispatches. The parity test compares this against the backend's registered
   tools, so an action with no affordance (or the reverse) is drift."
  {:todos/add {:kind :form :label "Add" :command :add}
   :todos/complete {:kind :button :label "Complete" :command :complete}
   :todos/reopen {:kind :button :label "Reopen" :command :reopen}
   :todos/remove {:kind :button :label "Remove" :command :remove}
   :todos/state {:kind :view :label "List" :command nil}})

;; ---------------------------------------------------------------------------
;; The spec
;; ---------------------------------------------------------------------------

(defn spec
  "The whole DomainSpec: the proven machine, the requirement tags, the flow
   annotation and the compatibility pair, as ONE value. The machine's law ids
   are the ones `todo/spec` declares, so the tags below are attached to real
   laws, not invented names."
  []
  (let [base (base-spec)
        law-tags
        (fn [law-id]
          (let [n (name law-id)]
            (cond
              (= "live-bounded" n) [:req/limit]
              (re-find #"^next-never-decreases" n) [:req/no-id-reuse]
              (re-find #"^gone-is-final" n) [:req/gone-final]
              (re-find #"^open-eventually-settled" n) [:req/limit]
              :else [])))
        labelled
        (update base :laws
                (fn [laws]
                  (into (empty laws)
                        (map (fn [[id law]]
                               [id (cond-> law
                                     (seq (law-tags id))
                                     (assoc :satisfies (mapv str (law-tags id))))]))
                        laws)))]
    (-> labelled
        (update :types
                (fn [types]
                  (-> types
                      ;; The state type carries the field labels of the flow
                      ;; annotation, so the checker sees which field is which.
                      (update (keyword run "state")
                              assoc :flow/fields (:labels flow))
                      ;; The counter type the triples type their variables with.
                      (assoc :proved-todo.state/slot
                             {:schema [:enum :free :open :done :gone]})
                      (assoc :proved-todo.state/counter
                             {:schema [:int {:min 0 :max 4}]})
                      ;; The compatibility operand types. The slot is an int
                      ;; the boundary validates; the reply arm is the closed
                      ;; set the reply oneof has, which is what a compat
                      ;; postcondition can speak about.
                      (assoc :proved-todo.v1/slot {:schema :int})
                      (assoc :proved-todo.v1/reply-arm
                             {:schema [:enum :ok :refusal]}))))
        (assoc :flow/lattice (:flow/lattice flow))
        (assoc-in [:machines machine-id :transitions]
                  (into {}
                        (map (fn [[id transition]]
                               ;; `flow/dependencies` is exactly the right answer:
                               ;; every updated variable -> its own reads plus the
                               ;; guard's, as implicit dependencies. Computing it
                               ;; rather than writing it out is what keeps the
                               ;; declaration from drifting from the guards.
                               [id (assoc transition
                                         :derives (flow/dependencies transition)
                                         :declassify declassify)]))
                        (get-in base [:machines machine-id :transitions])))
        ;; The counters are `:public` and the note `:personal`, which is what
        ;; makes the label on the state type meaningful rather than a blanket.
        (update-in [:types (keyword run "state") :schema]
                   (fn [schema]
                     (let [counter [:int {:min 0 :max 3}]]
                       [:map {:closed true}
                        [:slot-1 (keyword run "slot")] [:slot-2 (keyword run "slot")]
                        [:slot-3 (keyword run "slot")]
                        [:next [:int {:min 1 :max 4}]]
                        [:live counter] [:done counter]
                        [:note [:string {:default ""}]]])))
        ;; The machine state carries the user's note. No transition and no
        ;; invariant reads it (`todo/spec` calls it a wire fact), so adding it
        ;; changes no obligation; it is on the state so the flow annotation has
        ;; a field to label and the information-flow check has a target.
        (assoc-in [:machines machine-id :initial :note] "")
        (update-in [:machines machine-id :state-domain]
                   (fn [values] (mapv #(assoc % :note "") values)))
        (assoc :metadata
               {:refine/triples (triples)
                :refine/vars triple-vars
                :compat/required ui-required
                :compat/provided backend-provided
                :compat/actions ui-actions
                :requirements requirements
                :established-by established-by}))))
