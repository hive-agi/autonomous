(ns autonomous.acceptance.evidence-integration-test
  "The wrapper against the REAL diagnosis, not a reference double.

   `autonomous.acceptance.receipt-test` deliberately stands a local
   `reference-diagnosis` in for the `[run-id checks run] -> report` port, so it
   never pins an unreleased coordinate. That proves the SEAM is injected and
   that the wrapper does not decide the verdict; it does not prove that the
   shape the wrapper produces is the shape `hive-test.evidence/diagnose`
   actually reads.

   The test alias pins the actual Hive Test evidence provider. The production
   Autonomous classpath has no dependency on that provider.

   What is shown here, once, on a service-only case:

     1. the real core accepts the wrapper's checks and evidence unchanged --
        no adapter and no shim stands between them;
     2. it answers the SAME verdict an independent expectation computed from the
        plan's own declarations says it should (never read off the run);
     3. evidence ids are stable, so one run's facts join a report by identity;
     4. a replay re-derives the verdict with no adapter call and no second
        effect -- the store is untouched and the adapter's dispatch count does
        not move."
  (:require [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.test :refer [deftest is testing]]
            [hive-test.evidence :as evidence]))

;; =============================================================================
;; The real port: no wrapper, no shim
;; =============================================================================

(defn real-diagnosis
  "`hive-test.evidence/diagnose`, adopted as the port as-is.

   It is `[run-id checks run] -> report` and the report it answers is exactly
   what a receipt stores. Anything this namespace had to reshape here would be a
   seam defect, so nothing is reshaped."
  [run-id checks run]
  (evidence/diagnose run-id checks run))

;; =============================================================================
;; A service-only case, declared here so the obligations are visible
;; =============================================================================

(def ^:private contract
  {:contract/version "1.28.0" :contract/known-revisions ["1.28.0"]})

(def ^:private workflow
  "One create, one delete. Service capability only: no browser is declared, so a
   browser adapter is neither required nor selected."
  {:workflow/id      :wf/svc-only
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
   [{:case/id      :case/svc-only
     :case/persona :escritorio
     :case/intent  :intent/write
     :case/expects {:route-answered       {:expect/status 201}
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
       :checks [{:check/step "delete" :check/obligation :effect-deleted}
                {:check/step "delete" :check/obligation :readback-absent}]}]}]})

(defn- the-plan []
  (let [a (plan/generate workflow)]
    (is (answer/ok? a) (str "the plan refused: " (pr-str (:error a))))
    (:ok a)))

;; =============================================================================
;; A hermetic service: an atom, no socket, no server
;; =============================================================================

(defn- service
  "The service under observation. It answers what IT decides (:answered), never
   what the plan declares, and its readback reads the store rather than the
   write it just watched."
  [{:keys [faults] :or {faults {}}}]
  (let [store (atom {})
        calls (atom 0)
        answered {:create {:expect/status 201}
                  :delete {:expect/status 204}}
        read-value #(if (seq @store) {:expect/status 200} {:expect/status 404})
        value (fn [obligation base] (get faults obligation base))
        obs   (fn [obligation provenance v]
                {:observed/obligation obligation
                 :observed/provenance provenance
                 :observed/value      v})
        observe
        (fn [op ctx]
          (swap! calls inc)
          (let [id   (or (:id (:op/args op)) "new-id")
                obls (set (:step/checked ctx))
                base (get answered (:op/effect op) {:expect/status 200})]
            (case (:op/effect op)
              :create
              (do (swap! store assoc id (:op/args op))
                  (answer/ok
                   (cond-> (if (contains? obls :route-answered)
                             [(obs :route-answered :dispatch
                                   (value :route-answered base))]
                             [])
                     (contains? obls :readback-independent)
                     (conj (obs :readback-independent :readback
                                (value :readback-independent (read-value)))))))

              :delete
              (do (swap! store dissoc id)
                  (answer/ok
                   (cond-> (if (contains? obls :route-answered)
                             [(obs :route-answered :dispatch
                                   (value :route-answered base))]
                             [])
                     (contains? obls :effect-deleted)
                     (conj (obs :effect-deleted :dispatch
                                (value :effect-deleted base)))
                     (contains? obls :readback-absent)
                     (conj (obs :readback-absent :readback
                                (value :readback-absent (read-value))))))))))]
    {:store store
     :calls calls
     :adapter {:adapter/id :svc/only
               :adapter/capability :cap/service
               :adapter/observe observe}}))

(defn- run-case [svc run-id]
  (receipt/run {:diagnosis real-diagnosis :adapters [(:adapter svc)] :sensors []}
               {:plan (the-plan) :run/id run-id :run/case :case/svc-only}))

(defn- independent-expectation
  "The check statuses the DECLARATION asks for, computed from the plan alone.

   This is the independent oracle: it is derived from :case/expects and the
   obligations the case names, never from anything the run reported. It says
   every check of this case passes, because the service is written to answer
   each declared outcome."
  [checks]
  (into {} (map (fn [c] [(:check/id c) :passed])) checks))

;; =============================================================================
;; The proof
;; =============================================================================

(deftest the-real-diagnosis-accepts-the-wrapper-shape-unchanged
  (let [checks (:ok (receipt/checks-of (the-plan) :case/svc-only))
        a      (run-case (service {}) "run-real")]
    (is (answer/ok? a) (str "the wrapper refused: " (pr-str (:error a))))
    (let [r      (:ok a)
          report (:receipt/report r)]
      (testing "the report is the REAL core's: it carries keys the reference double has not"
        (is (contains? report :report/explained))
        (is (contains? report :report/rejected))
        (is (= "run-real" (:report/run report))))
      (testing "the verdict is the real core's, and it is the declared one"
        (is (= :passed (:report/status report)))
        (is (= :passed (:receipt/verdict r)))
        (is (true? (:report/pass? report))))
      (testing "every check the plan declares was judged, none invented"
        (is (= (set (map :check/id checks))
               (set (map :check/id (:report/checks report)))))
        (is (= (independent-expectation checks)
               (into {} (map (juxt :check/id :check/status))
                     (:report/checks report)))
            "the real core answers the independent expectation"))
      (testing "no witness was rejected: the wrapper's identity fields satisfy it"
        (is (empty? (:report/rejected report))))
      (testing "one observation per declared check, and no browser adapter involved"
        (is (= 4 (count (:receipt/observations r))))
        (is (= #{:api} (set (map :evidence/source (:receipt/observations r)))))))))

(deftest a-real-failure-is-the-real-cores-and-replays-to-it
  (let [run (run-case (service {:faults {:route-answered {:expect/status 409}}})
                      "run-real-red")
        r   (:ok run)
        report (:receipt/report r)
        a   (receipt/replay {:diagnosis real-diagnosis} r {})]
    (is (answer/ok? run) (str "refused: " (pr-str (:error run))))
    (testing "a response that ARRIVED but mismatched its declaration FAILS"
      (is (= :failed (:report/status report)))
      (is (= :failed (:receipt/verdict r)))
      (is (= [:case/svc-only.create.route-answered]
             (mapv :check/id (:report/failures report)))))
    (testing "replay re-derives that failure from stored observations alone"
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
      (is (= :failed (:replay/verdict (:ok a))))
      (is (true? (:replay/agrees? (:ok a))))
      (is (= (mapv :check/id (:report/failures report))
             (mapv :check/id (get-in (:ok a) [:replay/report :report/failures])))))))

(deftest evidence-ids-are-stable-across-identical-runs
  (let [ids-of (fn [run-id]
                 (let [r (:ok (run-case (service {}) run-id))]
                   (mapv :evidence/id (:receipt/observations r))))
        a (ids-of "run-same")
        b (ids-of "run-same")]
    (testing "the same run id and the same plan yield the same evidence identities"
      (is (= a b))
      (is (= 4 (count a))))
    (testing "the ids name run, step and obligation, so a report joins on them"
      (is (= ["run-same" :case/svc-only.create :route-answered] (first a))))))

(deftest replay-preserves-the-cause-of-a-missing-readback
  (let [run-id "run-missing-readback"
        check-id :case/svc-only.create.readback-independent
        selected (update (:adapter (service {})) :adapter/observe
                         (fn [observe]
                           (fn [operation context]
                             (answer/bind
                              (observe operation context)
                              (fn [observations]
                                (answer/ok
                                 (filterv #(not= :readback-independent
                                                 (:observed/obligation %))
                                          observations)))))))]
    (doseq [[status cause] [[:absent :sensor-absent]
                            [:dependency-failed :dependency-unavailable]]]
      (let [sensor (cond-> {:sensor/id :sensor/readback
                           :sensor/run run-id
                           :sensor/status status
                           :sensor/witnesses [check-id]}
                     (= status :dependency-failed)
                     (assoc :sensor/dependency :svc/storage))
            result (receipt/run {:diagnosis real-diagnosis
                                 :adapters [selected]
                                 :sensors [sensor]}
                                {:plan (the-plan)
                                 :run/id run-id
                                 :run/case :case/svc-only})
            saved (wire/read-edn (wire/print-edn (:ok result)))
            replayed (receipt/replay {:diagnosis real-diagnosis} saved {})
            report (:receipt/report saved)]
        (is (answer/ok? result))
        (is (= :incomplete (:report/status report)))
        (is (= cause (get-in report [:report/causes check-id])))
        (is (= [sensor] (:receipt/sensors saved)))
        (is (= report (get-in replayed [:ok :replay/report])))))))

(deftest replay-reaches-nothing-and-writes-nothing-twice
  (let [svc   (service {})
        r     (:ok (run-case svc "run-effect"))
        calls @(:calls svc)
        store @(:store svc)
        a     (receipt/replay {:diagnosis real-diagnosis} r {})]
    (testing "the run dispatched both steps and emptied the store"
      (is (= 2 calls))
      (is (= {} store)))
    (testing "replay called no adapter and wrote no second effect"
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
      (is (= calls @(:calls svc)))
      (is (= store @(:store svc)))
      (is (true? (:replay/agrees? (:ok a)))))))

;; =============================================================================
;; The pinned provider carries the released judgement fixes
;; =============================================================================

(defn- witness
  "One observation of `check-id` in run \"run-pin\", observed as `observed` at `at`."
  [check-id observed at]
  {:evidence/id        ["run-pin" check-id at]
   :evidence/run       "run-pin"
   :evidence/check-id  check-id
   :evidence/operation :svc/create-thing
   :evidence/revision  "1.28.0"
   :evidence/source    :api
   :evidence/observed  observed
   :evidence/at        at})

(deftest contradictory-positive-witness-fails-an-expected-absence
  (testing "under :want :absent, an exact :ok witness beside an :absent one is a failure, not a pass"
    (let [checks [{:check/id :c/no-dup :check/operation :svc/create-thing
                   :check/revision "1.28.0" :check/layer :persistence
                   :check/want :absent}]
          report (real-diagnosis "run-pin" checks
                                 {:evidence [(witness :c/no-dup :absent 1000)
                                             (witness :c/no-dup :ok 2000)]})
          row    (first (:report/checks report))]
      (is (= :failed (:report/status report)))
      (is (= :failed (:check/status row)))
      (is (= :ok (get-in row [:witness :observed]))))))

(deftest malformed-dependencies-are-reported-not-thrown
  (testing "plan validation reports a scalar :check/depends-on as a structured problem instead of throwing"
    (let [checks [{:check/id :c/bad :check/operation :svc/create-thing
                   :check/revision "1.28.0" :check/layer :api
                   :check/want :present :check/depends-on 5}]
          problems (try (evidence/plan-problems checks)
                        (catch #?(:clj Throwable :cljs :default) e
                          {::thrown (ex-message e)}))]
      (is (vector? problems) (str "plan-problems threw: " (::thrown problems)))
      (is (= [{:path [:checks 0 :check/depends-on]
               :problem "depends-on must be a vector of check ids"}]
             problems)))))
