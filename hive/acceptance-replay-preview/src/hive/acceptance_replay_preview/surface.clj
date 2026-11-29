(ns hive.acceptance-replay-preview.surface
  "Data-only command surface of the acceptance replay preview.

   This namespace composes the VERIFIED wrapper
   (`autonomous.acceptance.plan` and `autonomous.acceptance.receipt`) and adds
   nothing to it. It is the first, smallest host-facing slice of an acceptance
   surface, and it is deliberately narrower than a product:

     plan     compile a DECLARED workflow into a data-only plan
     receipt  seal a receipt from a synthetic case or a host-configured target
     replay   re-derive a verdict from a supplied or archived sealed receipt

   Four closedness rules, each a way a preview could become an escape hatch:

     1. NO EVALUATION. Input is a MAP, never text. Nothing is `read-string`ed,
        no var is `requiring-resolve`d, and no fn is accepted over the wire
        (`data-only?` refuses one). A caller injects a diagnosis by CONSTRUCTING
        the addon, which is host wiring, not a request.

     2. HOST SCOPING. The synthetic service uses the addon's private state.
        A host may configure a receipt reader for its archive. The request
        supplies a run ID and an independent plan.

     3. NO AMBIENT CAPABILITY. The capability, effect and obligation
        vocabularies are the wrapper's OWN constants, re-exposed here so a
        caller can ask what is admissible instead of guessing. Anything outside
        them is refused by the wrapper, not widened here.

     4. SCOPED. Every answer is stamped with this preview's scope, and `replay`
        refuses an envelope written under another scope. Native receipts use
        the caller's separate plan and run identity and the host diagnosis.
        Preview scope lives on the envelope, leaving the receipt unchanged.

   Replay derives its report from sealed measurements."
  (:require [autonomous.acceptance.adapter :as adapter]
            [autonomous.acceptance.archive :as archive]
            [autonomous.acceptance.binding :as binding]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.string :as str]))

;; =============================================================================
;; Scope and the closed operation set
;; =============================================================================

(def scope-id
  "The one scope this preview writes. A receipt envelope from another scope is
   not replayed here."
  :scope/acceptance-replay-preview)

(def ops
  "The CLOSED set of operations. A request naming anything else is refused with
   this list, so the surface can never grow by accident."
  #{:help :describe :plan :receipt :replay})

(def op-order
  "The operations in advertised order (a set has none)."
  [:help :describe :plan :receipt :replay])

(def max-nodes
  "Longest request carried. A declaration is data, and data that large is not a
   declaration this preview should accept."
  2000)

;; =============================================================================
;; Closedness guards
;; =============================================================================

(defn- nodes
  "Count the nodes of `x`, stopping early once past `max-nodes`."
  [x]
  (loop [stack [x] n 0]
    (cond
      (> n max-nodes) n
      (empty? stack)  n
      :else (let [v (peek stack)
                  more (pop stack)]
              (cond
                (map? v)        (recur (into more (mapcat identity v)) (inc n))
                (coll? v)       (recur (into more v) (inc n))
                :else           (recur more (inc n)))))))

(defn- carries-fn?
  "Does `x` hold a function anywhere? A fn is code, and code is not data."
  [x]
  (cond
    (fn? x)  true
    (map? x) (boolean (some (fn [[k v]] (or (carries-fn? k) (carries-fn? v))) x))
    (coll? x) (boolean (some carries-fn? x))
    :else    false))

(defn data-only?
  "Is `x` data this preview can carry: no function, and within the node budget?"
  [x]
  (and (not (carries-fn? x))
       (<= (nodes x) max-nodes)))

(defn- data-refusal
  "Why `x` is not carryable data, or nil."
  [x]
  (cond
    (carries-fn? x)
    (answer/refusal :preview/not-data
                    (str "the request carries a function; this preview accepts"
                         " DATA only (inject a diagnosis by constructing the"
                         " addon, not over the wire)")
                    {:preview/scope scope-id})

    (> (nodes x) max-nodes)
    (answer/refusal :preview/too-large
                    (str "the request carries more than " max-nodes " nodes")
                    {:preview/scope scope-id :preview/max-nodes max-nodes})

    :else nil))

;; =============================================================================
;; The reference diagnosis: the verified port contract, locally
;; =============================================================================

(defn- identity-mismatch
  "Why `ev` is not a witness for `check` in `run-id`, or nil."
  [run-id check ev]
  (cond
    (not= run-id (:evidence/run ev)) :foreign-run
    (not= (:check/operation check) (:evidence/operation ev)) :foreign-operation
    (not= (:check/revision check) (:evidence/revision ev)) :stale-revision
    (not (contains? (or (:check/sources check) #{:api :browser :db :harness :log})
                    (:evidence/source ev))) :foreign-provenance
    :else nil))

(defn- verdict-of
  "Does `observed` satisfy `want`? -> [:passed|:failed reason]."
  [want observed]
  (cond
    (and (= want :present) (= observed :ok))     [:passed nil]
    (and (= want :absent)  (= observed :absent)) [:passed nil]
    (and (= want :present) (= observed :absent)) [:failed :expected-present-found-absent]
    (and (= want :absent)  (= observed :ok))     [:failed :expected-absent-found-present]
    (= observed :fail)                           [:failed :observed-failure]
    (= observed :error)                          [:failed :observed-error]
    :else                                        [:failed :unsatisfied]))

(defn- rank-of [observed]
  (get {:error 0 :fail 1 :absent 2 :ok 3} observed 4))

(defn- judge-check [run-id check evidence]
  (let [mine (filter #(= (:check/id check) (:evidence/check-id %)) evidence)
        {:keys [ok bad]}
        (reduce (fn [acc ev]
                  (if-let [why (identity-mismatch run-id check ev)]
                    (update acc :bad conj {:check/id    (:check/id check)
                                           :evidence-id (:evidence/id ev)
                                           :reason      why})
                    (update acc :ok conj ev)))
                {:ok [] :bad []} mine)
        w    (first (sort-by (juxt (comp rank-of :evidence/observed)
                                   #(or (:evidence/at %) 0))
                             ok))
        base {:check/id        (:check/id check)
              :check/layer     (:check/layer check)
              :check/operation (:check/operation check)
              :check/want      (:check/want check)
              :rejected        bad}]
    (if-not w
      (assoc base :check/status :incomplete :reason :no-witness)
      (let [[status reason] (verdict-of (:check/want check) (:evidence/observed w))]
        (assoc base
               :check/status status
               :check/witness {:evidence-id (:evidence/id w)
                               :source      (:evidence/source w)
                               :observed    (:evidence/observed w)
                               :at          (:evidence/at w)}
               :check/reason reason)))))

(defn reference-diagnosis
  "The DEFAULT diagnosis port: `[run-id checks run] -> report`, plain EDN.

   It is the documented port contract written locally, so the preview is usable
   offline with no unreleased coordinate. A host that has the real
   `hive-test.evidence/diagnose` injects THAT instead through `make-addon`; the
   two are interchangeable at this seam and this one is never compared against
   the real one.

   `run` is `{:evidence [..] :sensors [..]}`."
  [run-id checks run]
  (let [evidence   (vec (:evidence run))
        rows       (mapv #(judge-check run-id % evidence) checks)
        failed?    (fn [r] (= :failed (:check/status r)))
        incomplete (into [] (comp (filter #(= :incomplete (:check/status %)))
                                  (map :check/id))
                         rows)
        any?       (boolean (some failed? rows))]
    {:report/run        run-id
     :report/status     (cond any? :failed
                              (seq incomplete) :incomplete
                              :else :passed)
     :report/pass?      (and (not any?) (empty? incomplete))
     :report/checks     rows
     :report/failures   (filterv failed? rows)
     :report/incomplete incomplete
     :report/rejected   (into [] (mapcat :rejected) rows)
     :report/sensors    []}))

;; =============================================================================
;; The closed synthetic service: one atom, no socket, no file
;; =============================================================================

(def answered
  "What the synthetic service answers per effect, decided by the SERVICE and not
   read from the plan. `faults` overrides one obligation's value so a caller can
   drive a response that ARRIVED but mismatches its declaration."
  {:create {:expect/status 201}
   :update {:expect/status 200}
   :delete {:expect/status 204}
   :read   {:expect/status 200}})

(defn synthetic-adapter
  "The ONLY adapter this preview will dispatch through: a closed in-process
   service over `store` (an atom the addon owns and resets). No socket, no file,
   no secret, no shared state.

   It answers what IT decides. Its readback reads `store`, never the write it
   just watched, so it is an independent observable rather than the write
   grading its own homework."
  [store calls {:keys [faults] :or {faults {}}}]
  (let [read-value (fn [] (if (seq @store)
                            {:expect/status 200}
                            {:expect/status 404}))
        value (fn [obligation base] (get faults obligation base))
        obs   (fn [obligation provenance v]
                {:observed/obligation obligation
                 :observed/provenance provenance
                 :observed/value      v})
        observe
        (fn [op ctx]
          (swap! calls inc)
          (let [id   (or (:id (:op/args op)) "new-id")
                ;; observe what this step is CHECKED for, not everything its
                ;; binding declares: an extra observation is rightly refused
                obls (set (:step/checked ctx))
                base (get answered (:op/effect op) {:expect/status 200})]
            (answer/ok
             (case (:op/effect op)
               (:create :update)
               (do (swap! store assoc id (:op/args op))
                   (cond-> (if (contains? obls :route-answered)
                             [(obs :route-answered :dispatch
                                   (value :route-answered base))]
                             [])
                     (contains? obls :effect-written)
                     (conj (obs :effect-written :dispatch
                                (value :effect-written base)))
                     (contains? obls :readback-independent)
                     (conj (obs :readback-independent :readback
                                (value :readback-independent (read-value))))))

               :delete
               (do (swap! store dissoc id)
                   (cond-> (if (contains? obls :route-answered)
                             [(obs :route-answered :dispatch
                                   (value :route-answered base))]
                             [])
                     (contains? obls :effect-deleted)
                     (conj (obs :effect-deleted :dispatch
                                (value :effect-deleted base)))
                     (contains? obls :readback-absent)
                     (conj (obs :readback-absent :readback
                                (value :readback-absent (read-value))))))

               ;; :read, and anything else, answers the route only: the closed
               ;; set is binding/effects, and a step outside it never plans
               (cond-> [(obs :route-answered :dispatch
                             (value :route-answered base))]
                 (contains? obls :readback-independent)
                 (conj (obs :readback-independent :readback
                            (value :readback-independent (read-value)))))))))]
    {:adapter/id         :svc/synthetic-preview
     :adapter/capability :cap/service
     :adapter/observe    observe}))

;; =============================================================================
;; A self-contained declaration, so `plan` works with no arguments
;; =============================================================================

(def contract
  {:contract/version "1.0.0" :contract/known-revisions ["1.0.0"]})

(def default-workflow
  "One create, one delete. Service capability only: no browser is declared, so a
   browser adapter is neither required nor selected. Declared HERE so the
   obligations are visible instead of inferred from a fixture."
  {:workflow/id      :wf/preview-smoke
   :workflow/version "1"
   :workflow/contract {:contract/version "1.0.0"}
   :workflow/context {:contract contract}
   :workflow/app
   {:app/controls    {:svc/create {:control/dispatch [:svc/enviar]}
                      :svc/delete {:control/dispatch [:svc/excluir]}}
    :app/routes      [{:route/method :post   :route/template "/api/things"
                       :route/handler ::create}
                      {:route/method :delete :route/template "/api/things/{id}"
                       :route/handler ::delete}]
    :app/transitions {:svc/enviar  {:transition/http [{:method :post :path "/api/things"}]}
                      :svc/excluir {:transition/http [{:method :delete :path "/api/things/{id}"}]}}}
   :workflow/cases
   [{:case/id      :case/preview-write
     :case/persona :escritorio
     :case/intent  :intent/write
     :case/expects {:route-answered       {:expect/status 201}
                    :effect-written       {:expect/status 201}
                    :readback-independent {:expect/status 200}
                    :effect-deleted       {:expect/status 204}
                    :readback-absent      {:expect/status 404}}
     :case/steps
     [{:step/name "create"
       :step/binding {:binding/id :op/create :binding/control :svc/create
                      :binding/dispatch [:svc/enviar]
                      :binding/base-path "/api/things" :binding/form nil
                      :binding/effect :create
                      :binding/expect {:expect/status 201}
                      :binding/obligations [:route-answered :effect-written
                                            :readback-independent]
                      :binding/contract {:contract/operation :svc/create-thing
                                         :contract/revision "1.0.0"}}
       :checks [{:check/step "create" :check/obligation :route-answered}
                {:check/step "create" :check/obligation :readback-independent}]}
      {:step/name "delete"
       :step/binding {:binding/id :op/delete :binding/control :svc/delete
                      :binding/dispatch [:svc/excluir]
                      :binding/base-path "/api/things" :binding/form {:id "new-id"}
                      :binding/effect :delete
                      :binding/expect {:expect/status 204}
                      :binding/obligations [:route-answered :effect-deleted
                                            :readback-absent]
                      :binding/contract {:contract/operation :svc/delete-thing
                                         :contract/revision "1.0.0"}}
       :checks [{:check/step "delete" :check/obligation :effect-deleted}
                {:check/step "delete" :check/obligation :readback-absent}]}]}]})

(def default-case
  "The case the default workflow runs."
  :case/preview-write)

;; =============================================================================
;; describe — what this preview admits, as data
;; =============================================================================

(defn describe
  "The preview's declared surface. Answers what a caller may ask for BEFORE it
   asks, so a refusal is never the first explanation of the vocabulary."
  []
  {:preview/scope        scope-id
   :preview/format       "hive.acceptance-replay-preview/1"
   :preview/ops          (vec op-order)
   ;; OFFERED: what this preview actually provides. Exactly one adapter exists,
   ;; so exactly one capability is served. Kept apart from the VOCABULARY below,
   ;; which is wider: a caller must be able to see that :cap/browser exists as a
   ;; word while learning this preview serves no browser.
   :preview/capabilities #{:cap/service}
   :preview/vocabulary-capabilities (vec (sort (keys adapter/capabilities)))
   :preview/vocabulary-effects  (vec (sort (keys binding/effects)))
   :preview/obligations  (vec (sort (keys receipt/obligation-layers)))
   :preview/verdicts     (vec (sort receipt/verdicts))
   :preview/port         (str "diagnosis: [run-id checks run] -> report; injected by"
                              " the host at construction, default reference-diagnosis")
   :preview/adapter      (str "one closed synthetic in-memory service (:cap/service);"
                              " no browser, no file, no socket, no secret, no shared data")
   :preview/default-workflow (:workflow/id default-workflow)
   :preview/default-case     default-case
   :preview/max-nodes        max-nodes})

;; =============================================================================
;; plan
;; =============================================================================

(defn- workflow-of
  "The declaration a request names: its `:workflow`, else the built-in one."
  [req]
  (or (:workflow req) default-workflow))

(defn plan-op
  "Compile a DECLARED workflow into the wrapper's data-only plan. Pure: no
   adapter, no effect, no run."
  [req]
  (let [wf (workflow-of req)]
    (answer/bind (plan/generate wf)
                 (fn [p]
                   (answer/ok {:preview/scope scope-id
                               :preview/op    :plan
                               :preview/plan  p
                               :preview/summary (:plan/summary p)})))))

;; =============================================================================
;; receipt — the one effectful operation, over the synthetic service only
;; =============================================================================

(defn- plan-of
  "The plan a request names: its `:plan`, else one compiled from its `:workflow`,
   else one compiled from the built-in declaration."
  [req]
  (if (contains? req :plan)
    (answer/ok (:plan req))
    (plan/generate (workflow-of req))))

(defn receipt-op
  "Run ONE planned case over the closed synthetic service and seal a receipt.

   `req` {:plan | :workflow, :run-id \"..\", :case kw, :faults {obligation value}}

   The store and the call counter are the ADDON's, so this run's effects are
   isolated to it, observable, and cleared by the addon's own shutdown. Every
   refusal the wrapper can make before an effect is made before one."
  [store calls diagnosis req]
  (let [run-id  (or (:run-id req) "run-preview")
        case-id (or (:case req) default-case)]
    (answer/bind
     (plan-of req)
     (fn [p]
       (reset! store {})
       (reset! calls 0)
       (answer/bind
        (receipt/run {:diagnosis (or diagnosis reference-diagnosis)
                      :adapters  [(synthetic-adapter store calls req)]
                      :sensors   []}
                     {:plan p :run/id run-id :run/case case-id})
        (fn [r]
          (answer/ok {:preview/scope      scope-id
                      :preview/op         :receipt
                      :preview/receipt    r
                      :preview/verdict    (:receipt/verdict r)
                      :preview/run        run-id
                      :preview/case       case-id
                      :preview/dispatches @calls
                      :preview/checks     (count (:receipt/checks r))
                      :preview/observations (count (:receipt/observations r))})))))))

;; =============================================================================
;; replay — the same verdict from stored data, reaching nothing
;; =============================================================================

(defn- replay-answer [diagnosis r expected]
  (answer/bind
   (receipt/replay {:diagnosis diagnosis} r expected)
   (fn [out]
     (answer/ok (assoc out
                       :preview/scope scope-id
                       :preview/op :replay
                       :preview/run (:replay/run out))))))

(defn- replay-native [diagnosis {:keys [plan run-id]} resolve-receipt]
  (cond
    (not (and (map? plan) (sequential? (:plan/cases plan))
              (string? run-id) (seq run-id)))
    (answer/refusal :preview/expected-identity
                    "native receipt replay requires an independently supplied plan and run_id"
                    {:preview/scope scope-id})

    (not (fn? diagnosis))
    (answer/refusal :preview/diagnosis-required
                    "native receipt replay requires the host diagnosis port"
                    {:preview/scope scope-id})

    :else
    (let [expected {:pin (receipt/pin plan) :run/id run-id}]
      (answer/bind (resolve-receipt run-id)
                   #(replay-answer diagnosis % expected)))))

(defn- read-archived-receipt [reader run-id]
  (try
    (let [result (reader run-id)]
      (if (and (map? result)
               (or (and (= #{:ok} (set (keys result))) (map? (:ok result)))
                   (and (= #{:error} (set (keys result)))
                        (keyword? (get-in result [:error :type])))))
        result
        (answer/refusal :preview/invalid-archive-answer "the host returned an invalid archive answer"
                        {:preview/scope scope-id :run/id run-id})))
    (catch Exception _
      (answer/refusal :preview/archive-read-failed "the host could not read the archive"
                      {:preview/scope scope-id :run/id run-id}))))

(defn replay-op
  "Replay a preview envelope, a supplied native receipt, or an archived native run.
   Native replay uses the caller's plan, run ID and the host diagnosis."
  ([diagnosis req] (replay-op diagnosis nil req))
  ([diagnosis reader req]
   (let [env (:receipt req)
         scope (:preview/scope env)
         r (:preview/receipt env)]
     (cond
       (and (map? req) (not (contains? req :receipt))
            (or (contains? req :run-id) (contains? req :plan)))
       (if (fn? reader)
         (replay-native diagnosis req #(read-archived-receipt reader %))
         (answer/refusal :preview/archive-unavailable "the host has no archived receipt reader"
                         {:preview/scope scope-id}))

       (or (nil? env) (and (map? env) (empty? env)))
       (answer/refusal :preview/no-receipt
                       "a replay needs a sealed receipt"
                       {:preview/scope scope-id})

       (and (map? env) (not (contains? env :preview/scope)) (contains? env :receipt/format))
       (replay-native diagnosis req (constantly (answer/ok env)))

       (not= scope scope-id)
       (answer/refusal :preview/foreign-scope
                       (str "this envelope was written under " (pr-str scope)
                            ", not this preview's scope")
                       {:preview/scope-target scope-id
                        :preview/scope-got scope})

       (nil? r)
       (answer/refusal :preview/no-receipt
                       "a replay needs a sealed receipt (:preview/receipt)"
                       {:preview/scope scope-id})

       :else
       (replay-answer (or diagnosis reference-diagnosis) r {})))))

;; =============================================================================
;; dispatch — the closed entry point
;; =============================================================================

(defn validate-targets!
  "Validate the host's named plan, case and acceptance port bindings."
  [targets]
  (when-not (map? targets)
    (throw (ex-info "Configured targets must be a map" {})))
  (doseq [[id {:keys [plan case port] :as target}] targets]
    (when-not (and (string? id) (not (str/blank? id))
                   (map? target) (map? plan) (sequential? (:plan/cases plan))
                   (keyword? case) (map? port) (fn? (:diagnosis port)))
      (throw (ex-info "A target needs a name, plan, case and diagnosis port" {:target id})))
    (let [checked (receipt/checks-of plan case)
          selected (adapter/select-adapters (:adapters port) plan)]
      (when-let [bad (some #(when (answer/refused? %) %) [checked selected])]
        (throw (ex-info "Configured target cannot run its case"
                        {:target id :outcome (answer/outcome bad)})))))
  targets)

(defn- target-refusal [type message target]
  (answer/refusal type message {:preview/scope scope-id :preview/target target}))

(defn- requested-case? [case-id req]
  (let [given (:case req)]
    (or (not (contains? req :case))
        (= case-id given)
        (= (subs (str case-id) 1) given))))

(defn- reserve-run! [run-ids receipt-archive request target]
  (let [run-id (:run/id request)]
    (if receipt-archive
      (if (contains? @run-ids run-id)
        (target-refusal :preview/run-id-used "this addon instance already used that run_id" target)
        (answer/bind (archive/reserve! receipt-archive request)
                     (fn [claim]
                       (swap! run-ids conj run-id)
                       (answer/ok claim))))
      (if (contains? (first (swap-vals! run-ids conj run-id)) run-id)
        (target-refusal :preview/run-id-used "this addon instance already used that run_id" target)
        (answer/ok nil)))))

(defn- target-receipt [receipt-archive claim target saved]
  (let [result {:preview/scope scope-id
                :preview/op :receipt
                :preview/target target
                :preview/run (:receipt/run saved)
                :preview/case (:receipt/case saved)
                :preview/receipt saved
                :preview/verdict (:receipt/verdict saved)}]
    (if receipt-archive
      (let [stored (archive/save! receipt-archive claim saved)]
        (answer/ok (assoc result :preview/archive
                          (if (answer/ok? stored)
                            {:status :saved}
                            {:status :incomplete :outcome (answer/outcome stored)}))))
      (answer/ok result))))

(defn- run-target [run-ids receipt-archive {:keys [plan case port]} {:keys [run-id target]}]
  (if (or (not (string? run-id)) (str/blank? run-id))
    (target-refusal :preview/expected-run-id "a configured case requires a run_id" target)
    (let [request {:plan plan :run/id run-id :run/case case}]
      (try
        (answer/bind
         (reserve-run! run-ids receipt-archive request target)
         (fn [claim]
           (answer/bind (receipt/run port request)
                        #(target-receipt receipt-archive claim target %))))
        (catch Exception _
          (target-refusal :preview/target-run-failed "the configured case could not finish" target))))))

(defn- target-op [targets run-ids receipt-archive op {:keys [target] :as req}]
  (if-let [{:keys [plan case] :as selected} (get targets target)]
    (cond
      (some #(not (contains? #{:target :case :run-id} %)) (keys req))
      (target-refusal :preview/target-override "the target supplies the plan and execution port" target)

      (not (requested-case? case req))
      (target-refusal :preview/target-case-mismatch "the selected target has a different case" target)

      (= :plan op)
      (answer/ok {:preview/scope scope-id :preview/op :plan :preview/target target
                  :preview/case case :preview/plan plan :preview/summary (:plan/summary plan)})

      :else (run-target run-ids receipt-archive selected req))
    (target-refusal :preview/unknown-target "the host has no configured target with that name" target)))

(defn dispatch
  "Run one operation against this preview.

   `env` carries the fixture state, diagnosis and optional archive and target ports."
  [{:keys [store calls diagnosis read-receipt targets run-ids receipt-archive]} op req]
  (let [req (or req {})]
    (cond
      (not (contains? ops op))
      (answer/refusal :preview/unknown-op
                      (str (pr-str op) " is not an operation of this preview")
                      {:preview/scope scope-id
                       :preview/known (vec op-order)})

      ;; help and describe carry no request, so no data guard applies
      (= :help op)
      (answer/ok {:preview/scope scope-id
                  :preview/op    :help
                  :preview/ops   (vec op-order)
                  :preview/hint  (str "Use describe for the available commands. Replay accepts a"
                                      " receipt or reads an archived run when the host configures a reader.")})

      (= :describe op)
      (answer/ok (assoc (describe) :preview/op :describe
                          :preview/archived-replay? (and (fn? diagnosis) (fn? read-receipt))
                          :preview/durable-targets? (some? receipt-archive)
                          :preview/targets (into (sorted-map)
                                                 (map (fn [[id {:keys [case]}]] [id {:case case}]))
                                                 targets)))

      :else
      (if-let [bad (data-refusal req)]
        bad
        (case op
          :plan    (if (and (map? req) (contains? req :target))
                     (target-op targets run-ids receipt-archive op req)
                     (plan-op req))
          :receipt (if (and (map? req) (contains? req :target))
                     (target-op targets run-ids receipt-archive op req)
                     (receipt-op store calls diagnosis req))
          :replay  (replay-op diagnosis read-receipt req))))))
