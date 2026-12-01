(ns hive.acceptance-replay-preview.real-diagnosis-test
  "The preview against the REAL diagnosis, not the reference double.

   `reference-diagnosis` is the documented port contract written locally. That
   proves the seam is injected and that the preview does not decide the verdict;
   it does NOT prove the shape the preview produces is the shape
   `hive-test.evidence/diagnose` actually reads.

   This namespace closes that gap and nothing else. `hive-test.evidence` is
   loaded from the pinned Hive Test worktree with the :test-real alias. The
   preview exercises the real function with no unpublished dependency coordinate. That is the same technique the wrapper's own
   `autonomous.acceptance.evidence-integration-test` uses, and for the same
   reason: `hive_test/evidence*` is absent from the 0.5.2 and 0.5.3 jars.

   What is shown, once, on a service-only case:

     1. the real core accepts the preview's checks and evidence UNCHANGED — no
        shim stands between them;
     2. it answers the verdict the preview's own declarations imply;
     3. a replay through the same real port agrees with the stored verdict and
        reaches nothing."
  (:require [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.test :refer [deftest is testing]]
            [hive.acceptance-replay-preview.addon :as addon]
            [hive.acceptance-replay-preview.surface :as surface]
            [hive-addon.protocol :as p]
            [hive-test.evidence :as evidence]))

(defn- real-diagnosis
  "`hive-test.evidence/diagnose` adopted as the port AS-IS.

   It is `[run-id checks run] -> report` and the report it answers is exactly
   what a receipt stores. Anything this namespace had to reshape here would be
   a seam defect, so nothing is reshaped."
  [run-id checks run]
  (evidence/diagnose run-id checks run))

(defn- real
  "The preview constructed with the REAL port injected at construction time --
   the only supported way to supply a diagnosis, since a fn is never accepted
   over the wire."
  []
  (let [ad (addon/make-addon {:diagnosis real-diagnosis})]
    (p/initialize! ad {})
    ad))

(defn- call [ad params]
  (let [{:keys [content isError]} ((:handler (first (p/tools ad))) params)]
    {:answer (wire/read-edn (:text (first content)))
     :error? (boolean isError)}))

(defn- ok-of [ad params]
  (let [{:keys [answer error?]} (call ad params)]
    (when error?
      (throw (ex-info (str "refused: " (pr-str answer)) {:refusal answer})))
    (:ok answer)))

(deftest the-real-diagnosis-accepts-the-preview-shape-unchanged
  (let [ad (real)
        r  (ok-of ad {"command" "receipt" "run_id" "run-real"})
        report (get-in r [:preview/receipt :receipt/report])]
    (testing "the report is the REAL core's: it carries keys the double has not"
      (is (contains? report :report/explained))
      (is (contains? report :report/rejected))
      (is (= "run-real" (:report/run report))))
    (testing "and it agrees with the preview's own verdict"
      (is (= :passed (:report/status report)))
      (is (= :passed (:preview/verdict r)))
      (is (true? (:report/pass? report))))
    (testing "every declared check was judged, none invented"
      (is (= 4 (:preview/checks r)))
      (is (= 4 (count (:report/checks report))))
      (is (every? #(= :passed (:check/status %)) (:report/checks report))))
    (testing "no witness was rejected: the preview's identity fields satisfy it"
      (is (empty? (:report/rejected report))))
    (testing "one observation per declared check, all from the service"
      (is (= 4 (:preview/observations r)))
      (is (= #{:api} (set (map :evidence/source
                               (get-in r [:preview/receipt :receipt/observations]))))))))

(deftest a-real-failure-is-the-real-cores-and-replays-to-it
  (let [ad  (real)
        env (ok-of ad {"command" "receipt" "run_id" "run-real-red"
                       "faults" {:route-answered {:expect/status 409}}})
        report (get-in env [:preview/receipt :receipt/report])]
    (is (= :failed (:preview/verdict env)))
    (is (= :failed (:report/status report)))
    (is (= [:case/preview-write.create.route-answered]
           (mapv :check/id (:report/failures report))))
    (testing "the replay, through the SAME real port, re-derives that failure"
      (let [rp (ok-of ad {"command" "replay" "receipt" env})]
        (is (= :failed (:replay/verdict rp)))
        (is (true? (:replay/agrees? rp)))
        (is (= (mapv :check/id (:report/failures report))
               (mapv :check/id (get-in rp [:replay/report :report/failures]))))))))

(deftest the-tool-replays-a-native-receipt-with-a-separate-plan-and-run-identity
  (let [ad (real)
        plan (:preview/plan (ok-of ad {"command" "plan"}))
        run-id "native-service-3"
        calls (atom 0)
        adapter (surface/synthetic-adapter (atom {}) calls
                                           {:faults {:route-answered {:expect/status 409}}})
        raw (get-in
             (receipt/run {:diagnosis evidence/diagnose :adapters [adapter]}
                          {:plan plan :run/id run-id :run/case surface/default-case})
             [:ok])
        request {"command" "replay" "receipt" raw "plan" plan "run_id" run-id}
        result (call ad request)
        replay (get-in result [:answer :ok])]
    (is (= :failed (:receipt/verdict raw)))
    (is (false? (:error? result)) (pr-str result))
    (is (= :failed (:replay/verdict replay)))
    (is (= run-id (:replay/run replay)))
    (is (= [:case/preview-write.create.route-answered]
           (mapv :check/id (get-in replay [:replay/report :report/failures]))))
    (is (= 2 @calls))
    (is (zero? @(-> ad :state deref :calls)))
    (testing "the supplied run and plan are matched independently"
      (doseq [[edited problem] [[(dissoc request "plan") :preview/expected-identity]
                                [(dissoc request "run_id") :preview/expected-identity]
                                [(assoc request "run_id" "foreign") :foreign-run]
                                [(assoc request "plan" (assoc plan :workflow/version "changed"))
                                 :pin-mismatch]
                                [(assoc-in request ["receipt" :receipt/checks] [])
                                 :malformed-receipt]]]
        (is (= problem (answer/outcome (:answer (call ad edited)))))))
    (testing "an imported receipt needs the injected diagnosis"
      (let [without-diagnosis (addon/make-addon)]
        (p/initialize! without-diagnosis {})
        (is (= :preview/diagnosis-required
               (answer/outcome (:answer (call without-diagnosis request)))))))))

(deftest replay-through-the-real-port-reaches-nothing
  (let [ad  (real)
        env (ok-of ad {"command" "receipt" "run_id" "run-real-replay"})
        before @(-> ad :state deref :calls)
        rp  (ok-of ad {"command" "replay" "receipt" env})]
    (is (= 2 before) "the run dispatched both steps")
    (is (true? (:replay/agrees? rp)))
    (is (= before @(-> ad :state deref :calls)) "replay called no adapter")))
