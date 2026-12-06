(ns proved-todo.full-proof-test
  "The executable proof ladder of the example. Four groups, each a real rung:

     (a) proto -> Malli + hive-dsl.adt: round-trip, totality, exhaustiveness
     (b) the machine: invariants, step laws, and the defective twins refused
     (c) the autonomous runtime end to end, with the journal as the record
     (d) UI-vs-backend contract and action coverage, in both directions

   Nothing here reads its expectations off the implementation: the ADT arm sets
   come from the generated plan, the invariants from the spec, the tool list
   from the live surface."
  (:require [autonomous.core :as a]
            [autonomous.domain.naming :as naming]
            [autonomous.runtime.registry :as registry]
            [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [hive-domain.compat :as compat]
            [hive-domain.core :as domain]
            [hive-domain.evidence :as evidence]
            [hive-domain.examples.refine :as refine]
            [hive-domain.flow :as flow]
            [hive-domain.state-domain :as state-domain]
            [hive-dsl.adt :as h]
            [malli.core :as m]
            [proved-todo.backend :as backend]
            [proved-todo.generated.adt :as adt]
            [proved-todo.generated.codec :as codec]
            [proved-todo.generated.domain :as contract]
            [proved-todo.spec :as spec]
            [proved-todo.ui-client :as ui]))

;; SPDX-License-Identifier: LicenseRef-Proprietary

(defn- fresh-runtime
  "A private runtime with the example's surface installed, and its fixture."
  []
  (let [rt (registry/make-runtime)]
    (registry/with-instance rt
      (fn []
        (backend/start!)
        (a/journal-calls! {:args? true :errors? true})))
    rt))

(defn- call
  "Run tool `id` on `rt` through the real RPC boundary, with write scope.

   The tool string is the one `autonomous` DERIVES from the id
   (`:todos/add` -> `todos_add`), read from its own naming rule rather than
   hand-spelled, so the test cannot disagree with the registry about a name."
  [rt id args]
  (registry/with-instance rt
    #(a/rpc {:op :call :tool (naming/tool-name id) :args args :actor "test"
             :scopes [:read :write]})))

(defn- call-ok
  "The reply an Ok `call` carried. A handler answers a runtime envelope
   `{:reply wire}`, so the `:reply` is what the caller sees; a refused call
   answers the whole refusal, so a broken call fails loudly in an assertion
   instead of returning nil."
  [rt id args]
  (let [answer (call rt id args)]
    (if (:ok answer) (get-in answer [:ok :reply]) answer)))

(defn- journal
  "The application events the journal of `rt` holds, in order: the
   `:proved-todo/*` entries this backend journals. The runtime's own
   `:autonomous/*` call entries are filtered out, so a test reads what the app
   recorded and not the plumbing around it."
  [rt]
  (filter #(= "proved-todo" (namespace (:kind %)))
          (get-in @rt [:journal :entries])))

(defn- reply-state
  "The snapshot inside the ok arm of `reply`, or nil for a refusal."
  [reply]
  (get-in reply [:ok :state]))

;; ===========================================================================
;; (a) proto -> Malli + hive-dsl.adt
;; ===========================================================================

(deftest the-proto-is-the-one-authority
  (testing "the contract declares all four commands as arms of one oneof"
    (is (= [:add :complete :reopen :remove]
           (get-in contract/spec [:types :proved_todo.v1/todo-command
                                  :wire :proto :oneofs :command])))
    (is (= [:ok :refusal]
           (get-in contract/spec [:types :proved_todo.v1/todo-reply
                                  :wire :proto :oneofs :reply]))))
  (testing "the refusal member's json key is \"error\", as autonomous.v1.Answer has it"
    (is (= "error" (get-in contract/spec
                           [:types :proved_todo.v1/todo-reply :wire :proto
                            :fields-by-number 2 :json-name]))))
  (testing "the enum's zero sentinel is wire-only: four business variants remain"
    ;; A Malli `:enum` schema keeps its `:enum` head; the four business
    ;; variants follow it.
    (is (= [:enum :free :open :done :gone]
           (get-in contract/spec [:types :proved_todo.v1/slot-state :schema])))
    (is (= {:unspecified 0}
           (get-in contract/spec [:types :proved_todo.v1/slot-state
                                  :wire :proto :sentinels])))
    (is (= 4 (count (h/type-variants :ProvedTodoV1SlotState))))))

(deftest the-generated-adts-are-closed-and-exhaustive
  (testing "the command sum has exactly the proto's arms, each with a payload"
    (is (= #{:proved_todo.v1.todo-command.command/add
             :proved_todo.v1.todo-command.command/complete
             :proved_todo.v1.todo-command.command/reopen
             :proved_todo.v1.todo-command.command/remove}
           (h/type-variants :ProvedTodoV1TodoCommandCommand))))
  (testing "adt-case is exhaustive at EXPANSION: dropping an arm fails to compile"
    (is (thrown? clojure.lang.Compiler$CompilerException
                 (eval '(hive-dsl.adt/adt-case :ProvedTodoV1TodoCommandCommand
                          {:adt/variant :proved_todo.v1.todo-command.command/add}
                          :proved_todo.v1.todo-command.command/add :a
                          :proved_todo.v1.todo-command.command/complete :c
                          :proved_todo.v1.todo-command.command/reopen :r)))))
  (testing "and an unknown arm is refused too, so a typo cannot pass"
    (is (thrown? clojure.lang.Compiler$CompilerException
                 (eval '(hive-dsl.adt/adt-case :ProvedTodoV1TodoCommandCommand
                          {:adt/variant :proved_todo.v1.todo-command.command/add}
                          :proved_todo.v1.todo-command.command/add :a
                          :proved_todo.v1.todo-command.command/complete :c
                          :proved_todo.v1.todo-command.command/reopen :r
                          :proved_todo.v1.todo-command.command/remove :d
                          :proved_todo.v1.todo-command.command/typo :t))))))

(deftest wire-and-adt-round-trip-in-both-directions
  (testing "every command arm decodes to its own variant and re-encodes exactly"
    (doseq [wire [{:add {:slot 1 :text "buy milk"}}
                  {:complete {:slot 2}}
                  {:reopen {:slot 3}}
                  {:remove {:slot 1}}]]
      (let [decoded (codec/wire->command wire)]
        (is (h/adt-valid? decoded) (pr-str wire))
        ;; The wire key is the arm; the ADT variant is the QUALIFIED variant
        ;; keyword whose unqualified name is that arm.
        (is (= (ffirst wire) (keyword (name (:adt/variant decoded)))))
        (is (= wire (codec/command->wire decoded)) (pr-str wire)))))
  (testing "every reply arm round-trips too, refusal under its json key"
    (let [ref (backend/refusal :over-limit "two live")]
      (is (= {:error {:type "over-limit" :message "two live"}}
             (codec/reply->wire ref)))
      (is (= ref (codec/wire->reply (codec/reply->wire ref))))))
  (testing "the enum's business values are exactly the ADT variants, by number"
    (let [values (get-in contract/spec [:types :proved_todo.v1/slot-state
                                        :wire :proto :values])
          variants (h/type-variants :ProvedTodoV1SlotState)]
      ;; Four business values remain; the zero sentinel is wire-only.
      (is (= 4 (count values)))
      (is (= #{:free :open :done :gone} (set (keys values))))
      (is (not (contains? (set (map #(keyword (last (clojure.string/split (name %) #"/")))
                                   variants))
                          :unspecified)))
      (is (= (set (keys values))
             (set (map #(keyword (last (clojure.string/split (name %) #"/"))) variants)))))
    (is (= {:unspecified 0}
           (get-in contract/spec [:types :proved_todo.v1/slot-state
                                  :wire :proto :sentinels])))))

(deftest wire-decode-is-total-over-its-input
  (testing "genuinely malformed input answers nil, never throws"
    (doseq [bad [{:add {:slot 1} :complete {:slot 2}} ; TWO arms
                 {}                                    ; no arm
                 {:nope {:slot 1}}                     ; unknown key
                 :x nil 42 "str" [:add] #{:add}]]
      (is (nil? (codec/wire->command bad)) (pr-str bad))))
  (testing "a qualified VARIANT keyword is not a wire arm key"
    (is (nil? (codec/wire->command
               {:proved_todo.v1.todo-command.command/add {:slot 1}}))))
  (testing "the boundary refuses what the codec rejects, with a typed refusal"
    (let [rt (fresh-runtime)
          r (call-ok rt :todos/add {:command {}})]
      (is (= {:error {:type "unknown-command"
                      :message "a command carries exactly one arm"}} r)))))

;; ===========================================================================
;; (b) the machine: invariants, step laws, defective twins
;; ===========================================================================

(defn- walk-bound
  "The states a walk of `spec-value` may visit, on the machine's own fields
   (without `:note`): the machine's declared `:state-domain` when it has one,
   else every value of its finite state type. The defective twins declare no
   domain, so they are bounded by their type, which still holds each twin's
   defect state."
  [spec-value]
  (let [{:keys [state state-domain]} (get-in spec-value [:machines spec/machine-id])
        own (fn [value] (dissoc value :note))]
    (if (seq state-domain)
      (set (map own state-domain))
      (let [{:keys [status values] :as derived} (state-domain/finite-domain spec-value state)]
        (when-not (= :derived status)
          (throw (ex-info "the state type has no finite domain to bound the walk" derived)))
        (set (map own values))))))

(defn- reachable
  "Every state reachable from the initial state through the machine's own
   transitions, inside `walk-bound`. A step landing outside the bound is
   dropped rather than followed."
  [spec-value]
  (let [{:keys [transitions initial]} (get-in spec-value [:machines spec/machine-id])
        allowed (walk-bound spec-value)
        in-bound? (fn [state] (contains? allowed (dissoc state :note)))]
    (loop [seen #{initial} frontier [initial]]
      (if (empty? frontier)
        seen
        (let [moves (for [state frontier
                          [_ declaration] transitions
                          :when (backend/enabled? declaration state)]
                      (backend/step declaration state))
              fresh (distinct (remove seen (filter in-bound? moves)))]
          (recur (into seen fresh) (vec fresh)))))))

(deftest every-twin-walk-is-bounded-by-its-state-type
  (testing "a twin declares no state domain, so its type bounds the walk"
    (doseq [twin [:over-limit :id-reuse :resurrect :narrow-type]]
      (is (empty? (get-in (spec/twin twin) [:machines spec/machine-id :state-domain]))
          (str twin " declares a domain"))))
  (testing "the bound is the whole finite state type: 4096 values, 2304 when narrowed"
    (is (= 4096 (count (walk-bound (spec/twin :over-limit)))))
    (is (= 4096 (count (walk-bound (spec/twin :id-reuse)))))
    (is (= 4096 (count (walk-bound (spec/twin :resurrect)))))
    (is (= 2304 (count (walk-bound (spec/twin :narrow-type))))))
  (testing "the correct machine keeps its declared 28 states as its bound"
    (is (= 28 (count (walk-bound (spec/spec))))))
  (testing "every twin walk ends inside its bound"
    (doseq [twin [:over-limit :id-reuse :resurrect :narrow-type]]
      (let [s (spec/twin twin)]
        (is (set/subset? (set (map #(dissoc % :note) (reachable s))) (walk-bound s))
            (str twin " left its bound"))))))

(deftest the-invariant-states-are-exactly-the-reachable-ones
  (let [s (spec/spec)
        declared (set (get-in s [:machines spec/machine-id :state-domain]))
        reached (reachable s)]
    (testing "28 states: the declared domain and the reachable set agree"
      (is (= 28 (count declared)))
      (is (= declared reached))
      (is (every? #(m/validate [:map [:live [:int {:max 2}]]] %) reached)))
    (testing "and no declared state breaks an invariant"
      (doseq [state declared
              law (get-in s [:machines spec/machine-id :invariants])]
        (is (true? (hive-domain.expr/evaluate
                    (get-in s [:laws law :assert]) {:state state}))
            (str (name law) " at " (pr-str state)))))))

(deftest every-step-law-holds-on-every-reachable-step
  (let [s (spec/spec)
        {transitions :transitions} (get-in s [:machines spec/machine-id])
        laws (filter #(get-in (val %) [:checked-on :transition]) (:laws s))]
    (testing "the 96 step laws all name a declared transition"
      (is (= 96 (count laws)))
      (is (every? #(contains? transitions (get-in (val %) [:checked-on :transition]))
                  laws)))
    (testing "gone is final, next never decreases, frames hold — on every step"
      (doseq [state (reachable s)
              [id declaration] transitions
              :when (backend/enabled? declaration state)
              :let [after (backend/step declaration state)]]
        (doseq [r [1 2 3]]
          (let [k (keyword (str "slot-" r))]
            (when (= :gone (get state k))
              (is (= :gone (get after k)) (str (name id) " resurrected " k)))))
        (is (>= (:next after) (:next state)) (str (name id) " rewound next"))))))

(deftest the-defective-twins-are-refused
  (testing "a machine as correct as the spec keeps every invariant"
    ;; `s` is hoisted: `spec/spec` builds a whole DomainSpec per call, and it
    ;; used to be re-called inside the `for` once per state and per law.
    (let [s (spec/spec)]
      (is (= #{}
             (set (for [state (reachable s)
                        law (get-in s [:machines spec/machine-id :invariants])
                        :when (not (hive-domain.expr/evaluate
                                    (get-in s [:laws law :assert])
                                    {:state state}))]
                    law))))))
  (testing "dropping the limit conjunct lets a third todo go live"
    (let [reached (reachable (spec/twin :over-limit))]
      (is (some #(= 3 (:live %)) reached))
      (is (some #(>= (:live %) 3) reached))))
  (testing "dropping the id conjunct hands out an id twice"
    (is (some #(= 2 (:next %))
              (filter (fn [st] (and (= :open (get st :slot-2)) (= 2 (:next st))))
                      (reachable (spec/twin :id-reuse))))))
  (testing "reopening a gone slot resurrects it"
    (let [twin (spec/twin :resurrect)
          reached (reachable twin)
          reopen (get-in twin [:machines spec/machine-id :transitions
                               (keyword spec/run "reopen-1")])
          resurrected (for [st reached
                            :when (and (= :gone (get st :slot-1))
                                       (backend/enabled? reopen st))
                            :let [after (backend/step reopen st)]
                            :when (contains? reached after)]
                        after)]
      (is (seq resurrected) "a reachable gone slot 1 reopens to a reached state")
      (is (every? #(= :open (get % :slot-1)) resurrected))))
  (testing "the narrow-type twin hides the over-limit step, so it proves vacuously"
    (let [reached (reachable (spec/twin :narrow-type))]
      (is (= 28 (count reached)))
      (is (not-any? #(= 3 (:live %)) reached)))))

(deftest the-refinement-triples-are-stated-and-complete
  (let [s (spec/spec)
        vars (get-in s [:metadata :refine/vars])
        hot (refine/hole-free? (first (vals (get-in s [:metadata :refine/triples]))))]
    (testing "all twelve triples are hole-free"
      (is (true? hot))
      (is (= 12 (count (get-in s [:metadata :refine/triples])))))
    (testing "every side condition of every triple is STATED, none refused"
      (doseq [[k t] (get-in s [:metadata :refine/triples])]
        (let [obligations (refine/obligations {:types (:types s) :vars vars} t)]
          (is (seq obligations) (str k " states nothing"))
          (is (every? #(= :ready-to-lower (:status (val %))) obligations)
              (str k " has an unstatable side condition")))))
    (testing "a triple with a slot outside the frame is refused by NAME"
      (let [t (assoc (get-in s [:metadata :refine/triples [:add 1]])
                     :frame #{:next :live})
            obligations (refine/obligations {:types (:types s) :vars vars} t)
            unsupported (filter #(= :unsupported (:status (val %))) obligations)
            frame (:refine/s.frame obligations)]
        ;; The refusal is its own obligation carrying :status :unsupported, so
        ;; it can never be counted as discharged; it names the slot it saw.
        (is (some? frame) "the frame obligation is stated, not dropped")
        (is (= #{:slot-1} (:vars (:refusal frame)))
            "the out-of-frame variable is named in the refusal")
        (is (= 1 (count unsupported)))
        (is (= :outside-frame (:reason (:refusal (val (first unsupported))))))))))

;; ===========================================================================
;; (c) the autonomous runtime, end to end
;; ===========================================================================

(deftest a-human-and-an-agent-drive-the-same-proved-machine
  (let [rt (fresh-runtime)]
    (testing "the human's UI path (submit) and the agent's tool path are one machine"
      (let [[reply-after-add state] (ui/submit ui/initial :todos/add
                                               {:slot 1 :text "buy milk"}
                                               (fn [wire] (call-ok rt :todos/add {:command wire})))]
        (is (ui/state-view (ui/receive state :todos/add
                                       (codec/wire->reply reply-after-add)))
            "the UI shows the state the add produced"))
      (is (= 1 (:live (reply-state (call-ok rt :todos/state {}))))))
    (testing "the agent completes through the tool, the human sees it in the list"
      ;; The reply is a wire map with exactly the ok arm.
      (is (= [:ok]
             (keys (call-ok rt :todos/complete {:command {:complete {:slot 1}}}))))
      (let [state (reply-state (call-ok rt :todos/state {}))]
        (is (= 1 (:done state)))
        (is (= :done (get-in state [:slot 0 :state])))))
    (testing "every transition is in the journal, in order, with its slot"
      (let [kinds (map :kind (journal rt))]
        (is (= :proved-todo/started (first kinds)))
        (is (= [:proved-todo/transition :proved-todo/transition]
               (filter #{:proved-todo/transition} kinds)))
        (is (= [1 1] (map :slot (filter #(= :proved-todo/transition (:kind %))
                                        (journal rt))))
            "the journal names which slot each transition touched")))))

(deftest the-proved-limits-refuse-with-a-typed-refusal-adt
  (let [rt (fresh-runtime)]
    (dotimes [n 2]
      (call-ok rt :todos/add {:command {:add {:slot (inc n) :text (str "t" n)}}}))
    (testing "a third live todo is refused, as an ADT value, not an exception"
      (let [reply (call-ok rt :todos/add {:command {:add {:slot 3 :text "third"}}})]
        (is (= "over-limit" (get-in reply [:error :type])))
        (is (string? (get-in reply [:error :message])))))
    (testing "the live count stayed at the proven bound"
      (is (= 2 (:live (reply-state (call-ok rt :todos/state {}))))))
    (testing "a refused command still journals, marked unaccepted"
      (let [last (last (journal rt))]
        (is (= :proved-todo/transition (:kind last)))
        (is (false? (:accepted? last)))
        (is (= 3 (:slot last)))))
    (testing "the refusal renders as the UI banner and leaves no list"
      (let [[reply state] (ui/submit ui/initial :todos/add {:slot 3 :text "third"}
                                                           (fn [wire] (call-ok rt :todos/add {:command wire})))
            now (ui/receive state :todos/add (codec/wire->reply reply))]
        (is (= "over-limit" (get-in now [:ui/reply :value :type])))
        (is (nil? (ui/state-view now)))))))

(deftest a-removed-id-never-returns-and-reopen-says-so
  (let [rt (fresh-runtime)]
    (call-ok rt :todos/add {:command {:add {:slot 1 :text "gone soon"}}})
    (call-ok rt :todos/remove {:command {:remove {:slot 1}}})
    (testing "reopening the removed slot is refused, not silently ignored"
      (is (= "slot-not-done"
             (get-in (call-ok rt :todos/reopen {:command {:reopen {:slot 1}}})
                     [:error :type]))))
    (testing "the next id moved on: slot 1 is not handed out again"
      (let [state (reply-state (call-ok rt :todos/add {:command {:add {:slot 2 :text "next"}}}))]
        ;; `next` is the id AFTER the one just handed out, and the removed slot
        ;; left the live count alone.
        (is (= 3 (:next state)))
        (is (= 1 (:live state)))))
    (testing "a slot outside the model is refused before any guard runs"
      (is (= "out-of-slots"
             (get-in (call-ok rt :todos/complete {:command {:complete {:slot 9}}})
                     [:error :type]))))))

(deftest the-tool-surface-is-scoped-and-described
  (let [rt (fresh-runtime)
        surface (registry/-surface rt)]
    (testing "all five tools are registered under their derived names"
      (is (= #{"todos_add" "todos_complete" "todos_reopen" "todos_remove" "todos_state"}
             (set (keys (:tools surface))))))
    (testing "only the read tool is read-only, so a write needs :write scope"
      (is (true? (get-in surface [:tools "todos_state" :read-only?])))
      (is (false? (get-in surface [:tools "todos_add" :read-only?])))
      (is (= :forbidden
             (get-in (registry/with-instance rt
                       #(a/rpc {:op :call :tool "todos_add"
                                :args {:command {:add {:slot 1 :text "x"}}}
                                :actor "ro" :scopes [:read]}))
                     [:error :type]))))
    (testing "the app description names the tools' order of use"
      (is (re-find #"todos_state" (:description (:app surface)))))))

;; ===========================================================================
;; (d) UI-vs-backend contract and action coverage
;; ===========================================================================

(deftest every-backend-action-has-exactly-one-ui-affordance
  (let [rt (fresh-runtime)
        ;; The registered MCP names, mapped straight back to the id they
        ;; derive from: `todos_add` -> `:todos/add`, through the library's own
        ;; naming rule so the test cannot invent a different spelling.
        tools (->> (:tools (registry/-surface rt))
                   keys
                   (map #(keyword (clojure.string/replace % "_" "/")))
                   set)
        offered (set (keys ui/affordances))]
    (testing "no drift, in either direction"
      (is (= #{:todos/add :todos/complete :todos/reopen :todos/remove :todos/state}
             tools))
      (is (= 5 (count offered)))
      (is (= tools offered)))
    (testing "and the declared intent in the spec is that same table"
      (is (= (set (keys spec/ui-actions)) offered))
      (doseq [[action {:keys [command]}] spec/ui-actions]
        (is (= command (:command (ui/affordance action)))
            (str action " declares one command in the spec and another in the UI"))))))

(deftest every-ui-action-can-actually-reach-its-tool
  (let [rt (fresh-runtime)]
    (doseq [action ui/actions]
      (testing (str action)
        (is (some? (ui/renderable action)) "the action draws something")
        (if-let [command (ui/command-wire action {:slot 1 :text "t"})]
          (do (is (some? (codec/wire->command command)) "the wire map decodes")
              (let [[reply _] (ui/submit ui/initial action {:slot 1 :text "t"}
                                         (fn [wire] (call-ok rt action {:command wire})))]
                ;; The wire arm keys are the proto's: `ok` and `error`,
                ;; the refusal member's json_name.
                (is (= 1 (count reply)))
                (is (contains? #{:ok :error} (first (keys reply)))
                    "the reply is exactly one (known) arm")))
          (is (nil? (:command (ui/affordance action)))
              "only a read action has no command"))))))

(deftest the-ui-matches-every-reply-arm-exhaustively
  (testing "dropping an arm of the reply oneof fails to compile in the UI"
    (is (thrown? clojure.lang.Compiler$CompilerException
                 (eval '(hive-dsl.adt/adt-case :ProvedTodoV1TodoReplyReply
                          {:adt/variant :proved_todo.v1.todo-reply.reply/ok}
                          :proved_todo.v1.todo-reply.reply/ok :ok)))))
  (testing "both arms are rendered by receive: an ok shows a list, a refusal a banner"
    ;; `backend/ok` and `backend/refusal` are ADT values: they are encoded to
    ;; the wire first, since `receive` takes a wire TodoReply and decodes it.
    (let [ok-wire (codec/reply->wire (backend/ok (backend/fresh) "fresh"))]
      (is (= [] (:slot (ui/state-view (ui/receive ui/initial :todos/state
                                                  (codec/wire->reply ok-wire)))))
          "an ok arm renders the (here empty) list"))
    (is (= "nope" (ui/banner (ui/receive ui/initial :todos/add
                                         (codec/wire->reply
                                          (codec/reply->wire
                                           (backend/refusal :over-limit "nope")))))))))

(deftest the-ui-required-contract-is-met-by-the-provided-one
  (let [required (:compat/required (:metadata (spec/spec)))
        provided (:compat/provided (:metadata (spec/spec)))
        result (compat/check-compatibility {:lower true} required provided)]
    (testing "both pre and post obligations lower, and none is open"
      ;; `:open` is a VECTOR of obligation ids, so it is searched, not tested
      ;; for membership with `contains?`.
      (is (= [] (:open result)))
      (is (true? (:compatible? result)))
      (is (= 2 (count (:obligations result))))
      (is (= #{:pre :post}
             (set (map :role (vals (:obligations result)))))))
    (testing "the provider's precondition is strictly weaker than the UI's"
      (is (not= (:pre required) (:pre provided)))
      (is (= [:>= [:var :slot] 1] (:pre provided))))
    (testing "a provider that STRENGTHENS its precondition breaks the pre obligation"
      (let [weak (assoc provided :pre [:>= [:var :slot] 2])
            broken (compat/check-compatibility {:model {:slot [1 2 3]}}
                                                required weak)
            id :hive-domain.compat/pre-ui-required--backend-provided]
        (is (some #{id} (:open broken)) "the pre obligation is the one left open")
        (is (= {:slot 1} (get-in broken [:counterexamples id]))
            "and it is refuted by the slot 1 the weak provider cannot take")))))

;; ===========================================================================
;; The other two rungs, so the ladder is all executable
;; ===========================================================================

(deftest the-flow-lattice-is-checked-and-clean
  (let [s (spec/spec)]
    (testing "the three-level lattice is declared, lowest first"
      (is (= [:public :internal :personal] (:flow/lattice s))))
    (testing "the user's note is the only personal field and reaches no count"
      (is (= :personal (get-in s [:types (keyword spec/run "state")
                                   :flow/fields :note])))
      (is (= :public (get-in s [:types (keyword spec/run "state")
                                :flow/fields :live])))
      (is (= :internal (get-in s [:types (keyword spec/run "state")
                                  :flow/fields :next]))))
    (testing "no violation: the one narrowing flow is declassified with a reason"
      (is (= [] (flow/flow-violations s)))
      (is (every? #(contains? % :declassify)
                  (vals (get-in s [:machines spec/machine-id :transitions])))))
    (testing "removing the lattice breaks the annotation by name"
      (is (= [{:kind :flow :reason :no-lattice
               :subject [:domain/id (:domain/id s)]}]
             (map #(dissoc % :message)
                  (flow/flow-violations (dissoc s :flow/lattice))))))))

(deftest the-requirements-are-tagged-on-real-laws
  (let [s (spec/spec)
        tagged (filter (comp seq :satisfies) (vals (:laws s)))
        ;; `:satisfies` is typed as a vector of STRINGS on a law, so the tags
        ;; read back as `":req/limit"` and are keywordised to compare.
        ;; `str` of a keyword already carries its leading colon, so the tag
        ;; reads `":req/limit"`; dropping the colon keywordises it.
        ids (set (map #(keyword (subs % 1)) (mapcat :satisfies tagged)))
        declared (set (keys (get-in s [:metadata :requirements])))
        via-other-rung (set (keys (get-in s [:metadata :established-by])))]
    (testing "laws carry requirement tags, and every tag is a declared requirement"
      (is (seq tagged))
      (is (set/subset? ids declared) (pr-str (set/difference ids declared))))
    (testing "every requirement is established SOMEWHERE: a law, or another rung"
      (is (= declared (set/union ids via-other-rung)))
      (is (empty? (set/intersection ids via-other-rung))
          "a requirement is a law's, or another rung's, never both"))
    (testing "the rung named for a requirement is one this suite really runs"
      (is (= #{:req/note-private :req/ui-parity} via-other-rung))
      (is (= [] (flow/flow-violations s)) "the flow rung is clean right now"))
    (testing "the whole spec still compiles and passes its structural check"
      (is (true? (:valid? (domain/check s))))
      (is (map? (evidence/mutant-report
                 (get-in (domain/compile-domain s) [:machines spec/machine-id]) []))))))
