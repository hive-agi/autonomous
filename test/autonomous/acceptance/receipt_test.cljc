(ns autonomous.acceptance.receipt-test
  "The acceptance wrapper, held to what it alone can be wrong about.

   Under test and nothing else:

     - the WRAPPER: does it validate before an effect, keep the identity the
       adapter reported, stamp only what the port owns, and replay with no live
       call?
     - the SEAM: is the verdict the diagnosis's, not one the wrapper invented?
       Proven by handing one receipt several different diagnoses.
     - FAILED vs MISSING vs MISMATCHED: does a failed check stay failed, an
       unwitnessed check stay incomplete, and a response that ARRIVED but did
       not match its DECLARED outcome fail?

   `hive-test.evidence` is the intended diagnosis and is NOT released (no
   `hive_test/evidence*` entry in the 0.5.2 or 0.5.3 jar), so no dependency on
   it is declared here. `reference-diagnosis` is a local stand-in for the PORT
   CONTRACT -- `[run-id checks run] -> report` -- written from that namespace's
   documented rules. It exercises the seam without pinning an unreleased peer
   and is REPLACED by, not compared against, the real one when that lands.

   The service adapter is hermetic and in-process: an atom, no socket, no port,
   no server. Its readback reads the atom, never the write it just did, so it is
   an independent observable. No test oracle is generated from the observations:
   expectations come from the plan."
  (:require [autonomous.acceptance.adapter :as adapter]
            [autonomous.acceptance.log :as log]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.planos-fixture :as fx]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.acceptance.wire :as awire]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.test :refer [deftest is testing]]))

;; =============================================================================
;; A reference diagnosis: the port contract, locally
;; =============================================================================

(defn- identity-mismatch
  "Why `ev` is not a witness for `check` in `run-id`, or nil."
  [run-id check ev]
  (cond
    (not= run-id (:evidence/run ev)) :foreign-run
    (not= (:check/operation check) (:evidence/operation ev)) :foreign-operation
    (and (some? (:check/request check))
         (not= (:check/request check) (:evidence/request ev))) :foreign-request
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

(defn- sensor-findings [sensors]
  (into []
        (keep (fn [s]
                (case (:sensor/status s)
                  :absent {:kind :sensor-absent :sensor/id (:sensor/id s)}
                  :dependency-failed {:kind :dependency-unavailable
                                      :sensor/id (:sensor/id s)
                                      :dependency (:sensor/dependency s)}
                  nil)))
        sensors))

(defn reference-diagnosis
  "The injected port: `[run-id checks run] -> report`, plain EDN.

   `run` is `{:evidence [..] :sensors [..]}`. Sensors are folded the three ways
   the real contract separates them: never there is an instrumentation gap, a
   dependency down is an observed infrastructure failure."
  [run-id checks run]
  (let [evidence   (vec (:evidence run))
        problems   (sensor-findings (vec (:sensors run)))
        rows       (mapv #(judge-check run-id % evidence) checks)
        failed?    (fn [r] (= :failed (:check/status r)))
        incomplete (into [] (comp (filter #(= :incomplete (:check/status %)))
                                  (map :check/id))
                         rows)
        causes     (into {} (map (fn [id]
                                   [id (if (seq problems) :sensor-absent :no-witness)]))
                         incomplete)
        any?       (boolean (some failed? rows))]
    {:report/run        run-id
     :report/status     (cond any? :failed
                              (seq incomplete) :incomplete
                              :else :passed)
     :report/pass?      (and (not any?) (empty? incomplete))
     :report/checks     rows
     :report/failures   (filterv failed? rows)
     :report/incomplete incomplete
     :report/causes     causes
     :report/rejected   (into [] (mapcat :rejected) rows)
     :report/sensors    problems}))

;; =============================================================================
;; A hermetic service: an atom, no socket
;; =============================================================================

(def ^:private answered
  "What this service answers per effect, decided by the service and NOT read from
   the plan. `faults` overrides one obligation's value, so a test can drive a
   response that arrived but does not match the declaration."
  {:create {:expect/status 201}
   :update {:expect/status 200}
   :delete {:expect/status 204}
   :read   {:expect/status 200}})

(defn- reference-service [{:keys [faults] :or {faults {}}}]
  (let [store (atom {})
        calls (atom 0)
        ;; a readback reports the STORE, never the write it just watched
        read-value (fn [] (if (seq @store)
                            {:expect/status 200}
                            {:expect/status 404}))
        value (fn [obligation base] (get faults obligation base))
        obs (fn [obligation status provenance v]
              {:observed/obligation obligation
               :observed/status     status
               :observed/provenance provenance
               :observed/value      v})
        observe
        (fn [op ctx]
          (swap! calls inc)
          (let [id   (or (:id (:op/args op)) "new-id")
                ;; observe what this step is CHECKED for, not everything the
                ;; binding declares: an extra observation is rightly refused
                obls (set (:step/checked ctx))
                base (get answered (:op/effect op) {:expect/status 200})]
            (answer/ok
             (case (:op/effect op)
               (:create :update)
               (do (swap! store assoc id (:op/args op))
                   (cond-> (if (contains? obls :route-answered)
                             [(obs :route-answered :ok :dispatch
                                   (value :route-answered base))]
                             [])
                     (contains? obls :effect-written)
                     (conj (obs :effect-written :ok :dispatch
                                (value :effect-written base)))
                     (contains? obls :readback-independent)
                     (conj (obs :readback-independent :ok :readback
                                (value :readback-independent (read-value))))))

               :delete
               (do (swap! store dissoc id)
                   (cond-> (if (contains? obls :route-answered)
                             [(obs :route-answered :ok :dispatch
                                   (value :route-answered base))]
                             [])
                     (contains? obls :effect-deleted)
                     (conj (obs :effect-deleted :ok :dispatch
                                (value :effect-deleted base)))
                     (contains? obls :readback-absent)
                     (conj (obs :readback-absent :absent :readback
                                (value :readback-absent (read-value))))))

               :read
               (cond-> [(obs :route-answered :ok :dispatch
                             (value :route-answered base))]
                 (contains? obls :readback-independent)
                 (conj (obs :readback-independent :ok :readback
                            (value :readback-independent (read-value)))))))))]
    {:store store
     :calls calls
     :adapter {:adapter/id :svc/reference
               :adapter/capability :cap/service
               :adapter/observe observe}}))

;; =============================================================================
;; A plan of our own
;; =============================================================================

(def ^:private contract
  {:contract/version "1.28.0" :contract/known-revisions ["1.28.0"]})

(def ^:private own-workflow
  "A minimal service-only workflow: one create, one delete. Written here so the
   obligations under test are visible in this file, not inferred from a fixture."
  {:workflow/id      :wf/svc-smoke
   :workflow/version "1"
   :workflow/contract {:contract/version "1.28.0"}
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
   [{:case/id      :case/svc-write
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
                                         :contract/revision "1.28.0"}}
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
                                         :contract/revision "1.28.0"}}
       ;; no route-answered here: `:case/expects` declares ONE status per
       ;; obligation, and a delete answers 204 while a create answers 201. The
       ;; real Planos fixture keeps them apart the same way.
       :checks [{:check/step "delete" :check/obligation :effect-deleted}
                {:check/step "delete" :check/obligation :readback-absent}]}]}]})

(defn- own-plan []
  (let [a (plan/generate own-workflow)]
    (is (answer/ok? a) (str "the plan refused: " (pr-str (:error a))))
    (:ok a)))

(defn- execute
  ([plan case-id] (execute plan case-id {}))
  ([plan case-id {:keys [faults adapters run-id sensors]}]
   (let [svc (reference-service {:faults faults})]
     {:svc svc
      :answer (receipt/run {:diagnosis reference-diagnosis
                            :adapters  (or adapters [(:adapter svc)])
                            :sensors   (or sensors [])}
                           {:plan     plan
                            :run/id   (or run-id "run-1")
                            :run/case case-id})})))

(defn- receipt-of []
  (:ok (:answer (execute (own-plan) :case/svc-write {:run-id "run-10"}))))

(defn- other-plan-pin
  "A pin for a plan whose persona differs by one keyword: same workflow, same
   contract revision, DIFFERENT bytes."
  [p]
  (receipt/pin (update-in (:pin/plan p) [:plan/cases 0 :case/persona]
                          (constantly :outro))))

;; =============================================================================
;; Positive: a service-only case runs, passes, ties its identities together
;; =============================================================================

(deftest a-service-only-case-runs-with-no-frontend-at-all
  (let [{:keys [svc answer]} (execute (own-plan) :case/svc-write)]
    (is (answer/ok? answer) (str "refused: " (pr-str (:error answer))))
    (let [r (:ok answer)]
      (testing "one adapter observed it; no browser capability was needed"
        (is (= 2 @(:calls svc)))
        (is (= #{:cap/service} (adapter/required (own-plan)))))
      (testing "the verdict is the diagnosis's, and it passed"
        (is (= :passed (:receipt/verdict r)))
        (is (true? (get-in r [:receipt/report :report/pass?]))))
      (testing "the service was really written then really emptied"
        (is (= {} @(:store svc))))
      (testing "case, run, pin, checks and observations join on wrapper values"
        (is (= "run-1" (:receipt/run r)))
        (is (= :case/svc-write (:receipt/case r)))
        (is (= :wf/svc-smoke (get-in r [:receipt/pin :pin/workflow])))
        (is (= "1.28.0"
               (get-in r [:receipt/pin :pin/contract :contract/version])))
        (is (= 4 (count (:receipt/checks r))))
        (is (= ["run-1" :case/svc-write.create :route-answered]
               (:evidence/id (first (:receipt/observations r))))
            "one evidence id per run, step and obligation")
        (is (every? #(= "run-1" (:evidence/run %))
                    (:receipt/observations r)))
        (is (every? #(= :case/svc-write (:evidence/case %))
                    (:receipt/observations r))))
      (testing "readback provenance is kept apart from dispatch"
        (let [rb (first (filter #(= :readback-independent (:evidence/obligation %))
                                (:receipt/observations r)))]
          (is (= :readback (:evidence/provenance rb)))
          (is (= :ok (:evidence/observed rb))))))))

(deftest the-planos-compiled-writer-case-also-runs-through-the-wrapper
  (testing "the compiler and the wrapper stay separable and still compose"
    (let [a (plan/generate fx/writer-workflow)]
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
      (let [{:keys [answer]} (execute (:ok a) :case/escritorio-write
                                     {:run-id "run-planos"})
            r (:ok answer)]
        (is (answer/ok? answer) (str "refused: " (pr-str (:error answer))))
        (is (= :passed (:receipt/verdict r)))
        (is (= :wf/planos-write (get-in r [:receipt/pin :pin/workflow])))
        (is (= 3 (count (:receipt/checks r))))
        (is (= "run-planos" (:receipt/run r)))))))

;; =============================================================================
;; Missing adapter fails BEFORE any effect
;; =============================================================================

(deftest a-missing-required-adapter-is-refused-before-a-single-effect
  (let [svc (reference-service {})
        a   (receipt/run {:diagnosis reference-diagnosis :adapters []}
                         {:plan (own-plan) :run/id "run-2"
                          :run/case :case/svc-write})]
    (is (= :missing-adapter (answer/outcome a)))
    (is (= [:cap/service] (get-in a [:error :data :missing])))
    (testing "nothing was dispatched, so nothing was written"
      (is (zero? @(:calls svc)))
      (is (= {} @(:store svc))))))

(deftest a-plan-needing-a-browser-is-refused-without-a-browser-adapter
  (let [p   (update-in (own-plan) [:plan/cases 0 :case/steps 0]
                       assoc :op/capability :cap/browser)
        svc (reference-service {})
        a   (receipt/run {:diagnosis reference-diagnosis :adapters [(:adapter svc)]}
                         {:plan p :run/id "run-3" :run/case :case/svc-write})]
    (testing "a browser adapter is optional, selected only by a declared capability"
      (is (= :missing-adapter (answer/outcome a)))
      (is (= [:cap/browser] (get-in a [:error :data :missing])))
      (is (zero? @(:calls svc))))))

(deftest two-adapters-for-one-capability-are-refused-not-ordered
  (let [svc (reference-service {})
        a   (receipt/run {:diagnosis reference-diagnosis
                          :adapters  [(:adapter svc) (:adapter svc)]}
                         {:plan (own-plan) :run/id "run-4"
                          :run/case :case/svc-write})]
    (is (= :ambiguous-adapter (answer/outcome a)))
    (is (zero? @(:calls svc)))))

(deftest a-run-with-no-diagnosis-has-no-verdict
  (let [svc (reference-service {})
        a   (receipt/run {:adapters [(:adapter svc)]}
                         {:plan (own-plan) :run/id "run-5"
                          :run/case :case/svc-write})]
    (is (= :unsupplied-diagnosis (answer/outcome a)))
    (is (zero? @(:calls svc)))))

;; =============================================================================
;; The declared outcome: a response that ARRIVED but mismatches FAILS
;; =============================================================================

(deftest a-present-response-that-mismatches-its-declaration-fails
  (testing "the service answers 409 where the plan declared 201"
    (let [{:keys [answer]} (execute (own-plan) :case/svc-write
                                    {:faults {:route-answered {:expect/status 409}}})
          r (:ok answer)]
      (is (= :failed (:receipt/verdict r)))
      (is (some #(= :case/svc-write.create.route-answered (:check/id %))
                (get-in r [:receipt/report :report/failures])))
      (testing "the value actually observed is recorded, not elided"
        (let [ev (first (filter #(= :case/svc-write.create.route-answered
                                    (:evidence/check-id %))
                                (:receipt/observations r)))]
          (is (= :fail (:evidence/observed ev)))
          (is (= {:expect/status 201} (:evidence/declared ev)))
          (is (= 409 (:expect/status (:evidence/value ev)))))))))

(deftest expectation-verdict-is-pure-and-declaration-driven
  (testing "a matching value passes"
    (is (= :ok (receipt/expectation-verdict {:expect/status 201}
                                            {:expect/status 201}))))
  (testing "a present but wrong value fails"
    (is (= :fail (receipt/expectation-verdict {:expect/status 201}
                                              {:expect/status 409}))))
  (testing "positive evidence must cover every comparable expectation"
    (let [declared {:expect/status 201 :expect/present true}]
      (is (nil? (receipt/expectation-verdict declared {:expect/status 201})))
      (is (= :fail (receipt/expectation-verdict declared {:expect/status 409})))
      (is (= :ok (receipt/expectation-verdict declared
                                              {:expect/status 201 :expect/present true})))))
  (testing "an absent expectation is its own declared outcome"
    (is (= :ok (receipt/expectation-verdict {:expect/present :absent}
                                            {:expect/present :absent}))))
  (testing "unjudgeable is nil, never a guess"
    (is (nil? (receipt/expectation-verdict nil {:expect/status 201})))
    (is (nil? (receipt/expectation-verdict {} {:expect/status 201})))
    (is (nil? (receipt/expectation-verdict {:expect/status 201} nil)))
    (is (nil? (receipt/expectation-verdict {:expect/status 201}
                                           {:something/else 1})))))

(deftest an-unjudgeable-observation-leaves-the-check-incomplete
  (let [svc     (reference-service {})
        wrapped (update (:adapter svc) :adapter/observe
                        (fn [observe]
                          (fn [op ctx]
                            (answer/bind
                             (observe op ctx)
                             #(answer/ok
                               (mapv (fn [o]
                                       (assoc o :observed/value {:unrelated 1}))
                                     %))))))
        a       (receipt/run {:diagnosis reference-diagnosis :adapters [wrapped]}
                             {:plan (own-plan) :run/id "run-14"
                              :run/case :case/svc-write})
        r       (:ok a)]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (is (= :incomplete (:receipt/verdict r)))
    (testing "no evidence was manufactured for an unjudgeable declaration"
      (is (empty? (:receipt/observations r))))
    (testing "so every check is missing, and none failed"
      (is (= 4 (count (get-in r [:receipt/report :report/incomplete]))))
      (is (empty? (get-in r [:receipt/report :report/failures]))))))

;; =============================================================================
;; Identity: what the adapter reported is KEPT, a contradiction is refused
;; =============================================================================

(defn- with-claim [claim value]
  "An adapter that stamps `claim` = `value` on every observation."
  (update (:adapter (reference-service {})) :adapter/observe
          (fn [observe]
            (fn [op ctx]
              (answer/bind (observe op ctx)
                           #(answer/ok (mapv (fn [o] (assoc o claim value)) %)))))))

(deftest a-wrong-revision-is-refused-not-relabelled
  (let [a (receipt/run {:diagnosis reference-diagnosis
                        :adapters  [(with-claim :observed/revision "9.9.9")]}
                       {:plan (own-plan) :run/id "run-15"
                        :run/case :case/svc-write})]
    (is (= :contradictory-identity (answer/outcome a)))
    (is (= :observed/revision (get-in a [:error :data :field])))
    (is (= "9.9.9" (get-in a [:error :data :reported])))
    (is (= "1.28.0" (get-in a [:error :data :declared])))))

(deftest a-wrong-source-is-refused-not-relabelled
  (let [a (receipt/run {:diagnosis reference-diagnosis
                        :adapters  [(with-claim :observed/source :browser)]}
                       {:plan (own-plan) :run/id "run-16"
                        :run/case :case/svc-write})]
    (is (= :contradictory-identity (answer/outcome a)))
    (is (= :observed/source (get-in a [:error :data :field])))
    (is (= :browser (get-in a [:error :data :reported])))
    (is (= :api (get-in a [:error :data :declared])))))

(deftest a-wrong-run-is-refused-not-relabelled
  (let [a (receipt/run {:diagnosis reference-diagnosis
                        :adapters  [(with-claim :observed/run "run-somebody-else")]}
                       {:plan (own-plan) :run/id "run-17"
                        :run/case :case/svc-write})]
    (is (= :contradictory-identity (answer/outcome a)))
    (is (= :observed/run (get-in a [:error :data :field])))
    (is (= "run-somebody-else" (get-in a [:error :data :reported])))))

(deftest an-agreeing-identity-claim-is-kept-verbatim
  (let [a (receipt/run {:diagnosis reference-diagnosis
                        :adapters  [(with-claim :observed/revision "1.28.0")]}
                       {:plan (own-plan) :run/id "run-18"
                        :run/case :case/svc-write})]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (let [r (:ok a)]
      (is (= :passed (:receipt/verdict r)))
      (testing "the adapter's own claim survives into the evidence"
        (is (every? #(= "1.28.0" (:evidence/revision %))
                    (:receipt/observations r)))))))

(deftest an-observation-the-plan-never-declared-is-refused
  (let [wrapped (update (:adapter (reference-service {})) :adapter/observe
                        (fn [observe]
                          (fn [op ctx]
                            (answer/bind
                             (observe op ctx)
                             #(answer/ok
                               (conj (vec %)
                                     {:observed/obligation :effect-written
                                      :observed/status :ok}))))))
        a       (receipt/run {:diagnosis reference-diagnosis :adapters [wrapped]}
                             {:plan (own-plan) :run/id "run-8"
                              :run/case :case/svc-write})]
    (is (= :undeclared-observation (answer/outcome a)))
    (is (= :effect-written (get-in a [:error :data :obligation])))))

;; =============================================================================
;; The port seam: the verdict is the diagnosis's, never the wrapper's
;; =============================================================================

(deftest the-wrapper-does-not-infer-independent-readback-from-the-obligation
  (let [service (:adapter (reference-service {}))
        wrapped (update service :adapter/observe
                        (fn [observe]
                          (fn [op ctx]
                            (answer/bind
                             (observe op ctx)
                             (fn [observations]
                               (answer/ok
                                (mapv (fn [obs]
                                        (if (= :readback-absent (:observed/obligation obs))
                                          (dissoc obs :observed/provenance)
                                          obs))
                                      observations)))))))
        result (receipt/run {:diagnosis reference-diagnosis :adapters [wrapped]}
                            {:plan (own-plan) :run/id "run-unlabelled"
                             :run/case :case/svc-write})]
    (is (= :unindependent-readback (answer/outcome result)))))

(deftest the-wrapper-does-not-decide-the-verdict
  (let [svc (reference-service {})
        p   (own-plan)]
    (testing "the same evidence, three diagnoses, three verdicts"
      (doseq [v [:passed :failed :incomplete]]
        (let [a (receipt/run {:diagnosis (fn [_ _ _]
                                          {:report/status v
                                           :report/pass? (= v :passed)})
                              :adapters  [(:adapter svc)]}
                             {:plan p :run/id "run-9"
                              :run/case :case/svc-write})]
          (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
          (is (= v (:receipt/verdict (:ok a)))))))))

;; =============================================================================
;; Portable receipt, and offline replay that reaches nothing
;; =============================================================================

(deftest a-receipt-is-portable-and-replays-to-the-same-verdict
  (let [r    (receipt-of)
        text (wire/print-edn r)
        back (wire/read-edn text)
        a    (receipt/replay {:diagnosis reference-diagnosis} back {})]
    (testing "it survives the wire unchanged"
      (is (= r back))
      (is (string? text)))
    (testing "replay re-derives the same verdict from stored observations"
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
      (is (= :passed (:replay/verdict (:ok a))))
      (is (= :passed (:replay/stored (:ok a))))
      (is (true? (:replay/agrees? (:ok a)))))))

(deftest replay-refuses-checks-that-disagree-with-the-pinned-plan
  (let [saved (receipt-of)
        replay (fn [r] (receipt/replay {:diagnosis reference-diagnosis} r {}))]
    (doseq [edited [(assoc saved :receipt/checks [])
                   (assoc-in saved [:receipt/checks 0 :check/declared :expect/status] 200)
                   (update saved :receipt/pin dissoc :pin/plan)
                   (assoc-in saved [:receipt/pin :pin/contract :contract/version] "other")]]
      (is (= :malformed-receipt (answer/outcome (replay edited)))))))

(deftest replay-rederives-ordinary-checks-from-measured-values-and-identity
  (let [saved (receipt-of)
        fact [:receipt/observations 0]
        replay (fn [r] (:ok (receipt/replay {:diagnosis reference-diagnosis} r {})))]
    (testing "a stored green badge cannot override the status"
      (let [r (replay (assoc-in saved (conj fact :evidence/value :expect/status) 503))]
        (is (= :failed (:replay/verdict r)))
        (is (false? (:replay/agrees? r)))))
    (testing "a missing measurement or foreign step cannot fill the check"
      (is (= :incomplete
             (:replay/verdict (replay (update-in saved (conj fact :evidence/value)
                                                dissoc :expect/status)))))
      (is (= :incomplete
             (:replay/verdict (replay (assoc-in saved (conj fact :evidence/step) :step/other))))))
    (testing "native status wins over its stale copied value"
      (let [with-response (assoc-in saved (conj fact :evidence/value :api/request)
                                    {:request/correlation (get-in saved (conj fact :evidence/request))
                                     :request/status 409})]
        (is (= :failed (:replay/verdict (replay with-response))))))))

(deftest replay-accepts-a-receipt-written-without-sensor-records
  (let [older (dissoc (receipt-of) :receipt/sensors)
        replayed (receipt/replay {:diagnosis reference-diagnosis} older {})]
    (is (answer/ok? replayed))
    (is (true? (get-in replayed [:ok :replay/agrees?])))))

(deftest replay-calls-no-adapter-and-needs-none
  (let [{:keys [svc answer]} (execute (own-plan) :case/svc-write {:run-id "run-11"})
        r      (:ok answer)
        before @(:calls svc)
        a      (receipt/replay {:diagnosis reference-diagnosis} r {})]
    (testing "the adapter was dispatched by the run and by nothing after it"
      (is (= 2 before))
      (is (= before @(:calls svc))))
    (testing "replay takes no adapters at all, so it cannot reach the application"
      (is (answer/ok? a) (str "refused: " (pr-str (:error a)))))))

(deftest replay-preserves-a-failure
  (let [{:keys [answer]} (execute (own-plan) :case/svc-write
                                  {:run-id "run-12"
                                   :faults {:route-answered {:expect/status 409}}})
        r (:ok answer)
        a (receipt/replay {:diagnosis reference-diagnosis} r {})]
    (is (= :failed (:receipt/verdict r)))
    (is (= :failed (:replay/verdict (:ok a))))
    (is (true? (:replay/agrees? (:ok a))))
    (is (= (get-in r [:receipt/report :report/failures])
           (get-in (:ok a) [:replay/report :report/failures]))
        "the same failed checks, with the same witnesses")))

(deftest replay-preserves-a-missing-witness
  (let [wrapped (update (:adapter (reference-service {})) :adapter/observe
                        (fn [observe]
                          (fn [op ctx]
                            (answer/bind
                             (observe op ctx)
                             #(answer/ok
                               (vec (remove (fn [o]
                                              (= :readback-absent
                                                 (:observed/obligation o)))
                                            %)))))))
        r  (:ok (receipt/run {:diagnosis reference-diagnosis :adapters [wrapped]}
                             {:plan (own-plan) :run/id "run-13"
                              :run/case :case/svc-write}))
        a  (receipt/replay {:diagnosis reference-diagnosis} r {})]
    (is (= :incomplete (:receipt/verdict r)))
    (is (= :incomplete (:replay/verdict (:ok a))))
    (testing "missing stays missing on replay; it never becomes failed"
      (is (true? (:replay/agrees? (:ok a))))
      (is (empty? (get-in (:ok a) [:replay/report :report/failures]))))))

(deftest replay-keeps-a-failure-and-a-missing-witness-apart
  (let [wrapped (update (:adapter (reference-service {})) :adapter/observe
                        (fn [observe]
                          (fn [op ctx]
                            (answer/bind
                             (observe op ctx)
                             (fn [obs]
                               ;; one run yielding BOTH kinds: the delete's
                               ;; readback never arrives, and its effect
                               ;; observation says the write did not land
                               (answer/ok
                                (mapv (fn [o]
                                        (if (= :effect-deleted
                                               (:observed/obligation o))
                                          (assoc o :observed/status :fail
                                                 :observed/value {:expect/status 500})
                                          o))
                                      (remove (fn [o]
                                                (= :readback-absent
                                                   (:observed/obligation o)))
                                              obs))))))))
        r  (:ok (receipt/run {:diagnosis reference-diagnosis :adapters [wrapped]}
                             {:plan (own-plan) :run/id "run-19"
                              :run/case :case/svc-write}))
        a  (:ok (receipt/replay {:diagnosis reference-diagnosis} r {}))]
    (is (= :failed (:receipt/verdict r)))
    (is (= :failed (:replay/verdict a)))
    (is (true? (:replay/agrees? a)))
    (is (= [:case/svc-write.delete.effect-deleted]
           (mapv :check/id (get-in a [:replay/report :report/failures]))))
    (is (= [:case/svc-write.delete.readback-absent]
           (get-in a [:replay/report :report/incomplete])))))

;; =============================================================================
;; Malformed receipts, and identity that does not match
;; =============================================================================

(deftest a-receipt-of-another-format-is-refused
  (doseq [bad [(assoc (receipt-of) :receipt/format "other/9")
               (dissoc (receipt-of) :receipt/checks)
               (dissoc (receipt-of) :receipt/observations)
               (dissoc (receipt-of) :receipt/case)
               (assoc (receipt-of) :receipt/observations [42])
               (assoc (receipt-of) :receipt/sensors {})
               (assoc (receipt-of) :receipt/sensors [:not-a-sensor-row])
               (assoc-in (receipt-of) [:receipt/report :report/status] :green)
               "not a receipt"]]
    (let [a (receipt/replay {:diagnosis reference-diagnosis} bad {})]
      (is (= :malformed-receipt (answer/outcome a)) (pr-str bad)))))

(deftest a-receipt-from-another-run-is-not-replayed-as-this-one
  (let [a (receipt/replay {:diagnosis reference-diagnosis} (receipt-of)
                          {:run/id "run-other"})]
    (is (= :foreign-run (answer/outcome a)))
    (is (= "run-other" (get-in a [:error :data :want])))
    (is (= "run-10" (get-in a [:error :data :got])))))

(deftest a-receipt-written-against-another-pin-is-refused
  (let [r (receipt-of)]
    (testing "another contract revision"
      (let [other {:pin/workflow         (:pin/workflow (:receipt/pin r))
                   :pin/workflow-version (:pin/workflow-version (:receipt/pin r))
                   :pin/contract         {:contract/version "9.9.9"}
                   :pin/plan-digest      (get-in r [:receipt/pin :pin/plan-digest])}]
        (is (= :pin-mismatch
               (answer/outcome (receipt/replay {:diagnosis reference-diagnosis}
                                               r {:pin other}))))))
    (testing "same workflow and revision, a DIFFERENT plan"
      (let [other (other-plan-pin (:receipt/pin r))]
        (is (= (:pin/workflow other) (get-in r [:receipt/pin :pin/workflow]))
            "same workflow")
        (is (not= (:pin/plan other) (get-in r [:receipt/pin :pin/plan]))
            "different bytes")
        (is (= :pin-mismatch
               (answer/outcome (receipt/replay {:diagnosis reference-diagnosis}
                                               r {:pin other}))))))
    (testing "its own pin is accepted"
      (is (answer/ok? (receipt/replay {:diagnosis reference-diagnosis} r
                                      {:run/id "run-10"
                                       :pin (:receipt/pin r)}))))))

(deftest a-changed-plan-changes-the-pin
  (let [a (receipt/pin (own-plan))
        b (receipt/pin (update-in (own-plan) [:plan/cases 0 :case/persona]
                                  (constantly :outro)))]
    (is (not (receipt/same-pin? a b)))
    (is (= (:pin/workflow a) (:pin/workflow b)) "same workflow")
    (is (not= (:pin/plan a) (:pin/plan b)) "different bytes")
    (is (not= (:pin/plan-digest a) (:pin/plan-digest b))
        "the label differs too, but does not decide it")))

(deftest the-pin-compares-plans-in-full-not-by-digest
  (testing "pins carrying no plan fall back to the digest, which is weaker"
    (is (receipt/same-pin? {:pin/workflow :wf/x :pin/workflow-version "1"
                            :pin/contract {} :pin/plan-digest "abcdef01"}
                           {:pin/workflow :wf/x :pin/workflow-version "1"
                            :pin/contract {} :pin/plan-digest "abcdef01"})))
  (testing "when both carry their plan, the plan decides"
    (let [a (receipt/pin (own-plan))
          b (assoc (receipt/pin (own-plan)) :pin/plan-digest "deadbeef")]
      (is (receipt/same-pin? a b)
          "a forged differing digest cannot make the same plan differ")
      (is (receipt/same-pin? b a)
          "nor the other way round"))))

;; =============================================================================
;; Checks: projection, and the refusals that keep a layer honest
;; =============================================================================

(deftest checks-carry-the-plan-expectation-not-a-run-value
  (let [checks (:ok (receipt/checks-of (own-plan) :case/svc-write))]
    (is (= 4 (count checks)))
    (testing "an absence obligation wants :absent"
      (is (= :absent
             (:check/want (first (filter #(= :case/svc-write.delete.readback-absent
                                             (:check/id %))
                                         checks))))))
    (testing "layers are assigned by obligation, never guessed"
      (is (= :api
             (:check/layer (first (filter #(= :route-answered (:check/obligation %))
                                          checks)))))
      (is (= :persistence
             (:check/layer (first (filter #(= :effect-deleted (:check/obligation %))
                                          checks))))))
    (testing "the declaration is carried through, unjudged"
      (is (= {:expect/status 404}
             (:check/declared (first (filter #(= :case/svc-write.delete.readback-absent
                                                 (:check/id %))
                                             checks))))))))

(deftest an-unknown-case-is-refused
  (let [a (receipt/checks-of (own-plan) :case/nope)]
    (is (= :unknown-case (answer/outcome a)))
    (is (= [:case/svc-write] (get-in a [:error :data :known])))))

(deftest a-plan-with-no-contract-revision-cannot-produce-checks
  (let [a (receipt/checks-of (dissoc (own-plan) :workflow/contract) :case/svc-write)]
    (is (= :unsupplied-contract (answer/outcome a)))))

(deftest an-obligation-with-no-declared-layer-is-refused
  (let [p (update-in (own-plan) [:plan/cases 0 :case/checks 0]
                     assoc :check/obligation :something-new)
        a (receipt/checks-of p :case/svc-write)]
    (is (= :unknown-obligation (answer/outcome a)))
    (is (= :something-new (get-in a [:error :data :obligation])))))

;; =============================================================================
;; The digest is stable, and order-independent
;; =============================================================================

(deftest the-digest-does-not-depend-on-map-order
  (is (= (receipt/digest "abc") (receipt/digest "abc")))
  (is (not= (receipt/digest "abc") (receipt/digest "abd")))
  (is (re-matches #"^[0-9a-f]{8}$" (receipt/digest "anything")))
  (testing "two maps with the same entries, inserted in different orders"
    (is (= (receipt/digest
            (wire/print-edn (receipt/canonical (array-map :a 1 :b 2 :c 3))))
           (receipt/digest
            (wire/print-edn (receipt/canonical (array-map :c 3 :b 2 :a 1)))))))
  (testing "and the same declaration always yields the same pin"
    (is (receipt/same-pin? (receipt/pin (own-plan)) (receipt/pin (own-plan))))))

;; =============================================================================
;; ONE host-neutral wrapper carries the compiler's concrete pins into BOTH
;; the receipt and the replay
;; =============================================================================

(def ^:private pinned-wire
  "The wire a compile is pinned to, as PROJECTED data.

   Built with `wire/inventory` from a spec map rather than read off disk, so
   this proof needs no JVM file access: it is the same host-neutral wrapper a
   ClojureWasm or ClojureScript host would run. `plan-artifact-test` already
   proves the JVM intake reads the REAL released artifact; this proves the
   wrapper does not drop what that intake projected."
  (awire/inventory
   {:domain/id      :svc/v1
    :domain/version "0.3.0"
    :metadata       {:source      :protobuf
                     :proto/files ["svc/v1/svc.proto"]}
    :operations     {:svc/create-thing {:operation/input :svc/Thing}
                     :svc/delete-thing {:operation/input :svc/Id}}}))

(def ^:private pinned-authority
  "An authz-contract projection, as data.

   Not a grants table: `escritorio` holds WRITE_THING because the projection's
   own composite says so, and READ_THING is atomic yet absent from that
   composite, which is what makes a capability check mean something."
  {:registry-version    "1.27.0"
   :schema-version      "1.0"
   :atomic-capabilities #{"WRITE_THING" "READ_THING"}
   :composites          {"escritorio" ["WRITE_THING" "funcionario"]}})

(defn- anchored-workflow
  "`own-workflow` with BOTH anchors attached and a step DECLARING the capability
   it needs, so the compile is gated on wire membership and on the projection
   and not merely on the app declaration."
  [wire* authority*]
  (-> own-workflow
      (update :workflow/context assoc :wire wire* :authority authority*)
      (assoc-in [:workflow/cases 0 :case/steps 0 :step/binding :binding/authority]
                {:authority/persona    :escritorio
                 :authority/capability :perm/WRITE_THING})
      (assoc :workflow/id :wf/svc-pinned)))

(deftest the-workflow-can-pin-a-fixture-readiness-check
  (let [pin {:fixture/id "service-test"
             :fixture/fingerprint (str "sha256:" (apply str (repeat 64 "a")))
             :fixture/services ["api"]}
        check {:check/obligation :fixture-ready :check/step "create"
               :check/expect {:expect/ready true} :check/fixture pin}
        workflow (update-in own-workflow [:workflow/cases 0 :case/steps 0 :checks] conj check)
        compiled (:ok (plan/generate workflow))
        case-id (get-in compiled [:plan/cases 0 :case/id])
        gate (some #(when (= :fixture-ready (:check/obligation %)) %)
                   (:ok (receipt/checks-of compiled case-id)))]
    (is (= :infrastructure (:check/layer gate)))
    (is (= #{:harness} (:check/sources gate)))
    (is (= pin (:check/fixture gate)))
    (let [bad (update-in compiled [:plan/cases 0 :case/checks]
                         #(mapv (fn [row] (if (= :fixture-ready (:check/obligation row))
                                           (assoc row :check/fixture "unbound")
                                           row)) %))]
      (is (= :invalid-fixture-check (answer/outcome (receipt/checks-of bad case-id)))))))

(deftest a-trace-check-requires-a-pinned-route-and-paired-response
  (let [check {:check/obligation :trace-observed :check/step "create"
               :check/expect {:expect/trace true}
               :check/trace {:trace/service "thing-service"
                             :trace/request {:request/method :post
                                             :request/origin "https://things.invalid"
                                             :request/path "/api/things"}}}
        with-trace (update-in own-workflow [:workflow/cases 0 :case/steps 0 :checks] conj check)
        plan (:ok (plan/generate with-trace))
        case-id :case/svc-write
        trace-check (some #(when (= :trace-observed (:check/obligation %)) %)
                          (:ok (receipt/checks-of plan case-id)))]
    (is (= (:check/trace check) (:check/trace trace-check)))
    (is (= :api (:check/response-source trace-check)))
    (is (= #{:harness} (:check/sources trace-check)))
    (is (= 201 (get-in trace-check [:check/response :expect/status])))
    (let [missing (update-in plan [:plan/cases 0 :case/checks]
                             #(remove (comp #{:route-answered} :check/obligation) %))]
      (is (= :invalid-trace-check (answer/outcome (receipt/checks-of missing case-id)))))))

(deftest unbound-log-evidence-cannot-carry-a-verdict
  (let [row {:evidence/check-id :check/removed
             :evidence/obligation :log-observed :evidence/observed :ok}
        verified (log/verify "run" [] [row])]
    (is (= [(dissoc row :evidence/observed)] verified))
    (is (empty? (log/usable verified)))))

(deftest a-log-check-pins-the-service-and-paired-response
  (let [check {:check/obligation :log-observed :check/step "create"
               :check/expect {:expect/log true}
               :check/log {:log/service "thing-service"
                           :log/request {:request/method :post
                                         :request/origin "https://things.invalid"
                                         :request/path "/api/things"}}}
        with-log (update-in own-workflow [:workflow/cases 0 :case/steps 0 :checks] conj check)
        plan (:ok (plan/generate with-log))
        case-id :case/svc-write
        log-check (some #(when (= :log-observed (:check/obligation %)) %)
                        (:ok (receipt/checks-of plan case-id)))]
    (is (= (:check/log check) (:check/log log-check)))
    (is (= :api (:check/response-source log-check)))
    (is (= #{:log} (:check/sources log-check)))
    (is (= 201 (get-in log-check [:check/response :expect/status])))
    (let [missing (update-in plan [:plan/cases 0 :case/checks]
                             #(remove (comp #{:route-answered} :check/obligation) %))]
      (is (= :invalid-log-check (answer/outcome (receipt/checks-of missing case-id)))))))

(deftest the-one-wrapper-carries-the-compilers-pins-into-receipt-and-replay
  (let [a (plan/generate (anchored-workflow pinned-wire pinned-authority))]
    (is (answer/ok? a) (str "the anchored compile refused: " (pr-str (:error a))))
    (let [p       (:ok a)
          anchors (:plan/anchors p)]
      (testing "the compiler projects both anchors by identity, apart"
        (is (= :svc/v1 (get-in anchors [:wire :wire/id])))
        (is (= "0.3.0" (get-in anchors [:wire :wire/version])))
        (is (= :domain-spec/edn (get-in anchors [:wire :wire/format])))
        (is (= :authz/contract (get-in anchors [:authority :authority/id])))
        (is (= "1.27.0" (get-in anchors [:authority :authority/version])))
        (is (not= (get-in anchors [:wire :wire/version])
                  (get-in anchors [:authority :authority/version]))
            "a wire change must not look like an authority change"))

      (testing "the anchors GATE the compile: an undeclared operation is refused"
        (let [r (plan/generate
                 (assoc-in (anchored-workflow pinned-wire pinned-authority)
                           [:workflow/cases 0 :case/steps 1 :step/binding
                            :binding/contract :contract/operation]
                           :svc/drop-thing))]
          (is (= :wire-operation-undeclared (answer/outcome r)))
          (is (= :svc/drop-thing (get-in r [:error :data :want])))
          (is (= :svc/v1 (get-in r [:error :data :wire :wire/id]))
              "the refusal names the artifact it actually read")))

      (testing "and a withheld capability is refused, not assumed"
        (let [r (plan/generate
                 (assoc-in (anchored-workflow pinned-wire pinned-authority)
                           [:workflow/cases 0 :case/steps 0 :step/binding
                            :binding/authority :authority/capability]
                           :perm/READ_THING))]
          (is (= :authority-refused (answer/outcome r))
              "READ_THING is atomic but not in escritorio's composite")))

      (testing "the wrapper seals the SAME concrete pins into the receipt"
        (let [{:keys [answer]} (execute p :case/svc-write {:run-id "run-pinned"})
              r  (:ok answer)]
          (is (answer/ok? answer) (str "the run refused: " (pr-str (:error answer))))
          (is (= :passed (:receipt/verdict r)))
          (let [rp (:receipt/pin r)]
            (testing "the receipt pins the canonical plan, anchors included"
              (is (= anchors (get-in rp [:pin/plan :plan/anchors]))
                  "the exact anchors the compiler projected survive into the pin")
              (is (= :svc/v1 (get-in rp [:pin/plan :plan/anchors :wire :wire/id])))
              (is (= "0.3.0" (get-in rp [:pin/plan :plan/anchors :wire :wire/version])))
              (is (= "1.27.0"
                     (get-in rp [:pin/plan :plan/anchors :authority :authority/version]))))

            (testing "replay accepts it against its own pin, with no adapter call"
              (let [rr (receipt/replay {:diagnosis reference-diagnosis} r {:pin rp})]
                (is (answer/ok? rr) (str "replay refused: " (pr-str (:error rr))))
                (is (= :passed (:replay/verdict (:ok rr))))
                (is (true? (:replay/agrees? (:ok rr))))))

            (testing "and refuses a receipt written against ANOTHER authority edition"
              (let [drifted (receipt/pin
                             (assoc-in p [:plan/anchors :authority :authority/version]
                                       "1.28.0"))
                    rr      (receipt/replay {:diagnosis reference-diagnosis}
                                            r {:pin drifted})]
                (is (= :pin-mismatch (answer/outcome rr)))
                (is (not= (:pin/plan-digest drifted) (:pin/plan-digest rp))
                    "the label differs too, but the canonical plan is what decides")))

            (testing "and refuses one written against ANOTHER wire"
              (let [drifted (receipt/pin
                             (assoc-in p [:plan/anchors :wire :wire/version] "0.4.0"))]
                (is (= :pin-mismatch
                       (answer/outcome (receipt/replay
                                        {:diagnosis reference-diagnosis} r {:pin drifted})))
                    "a wire drift is caught at replay, not silently re-baselined")))))))))