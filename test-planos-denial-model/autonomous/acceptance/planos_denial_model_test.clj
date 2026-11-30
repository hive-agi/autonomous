(ns autonomous.acceptance.planos-denial-model-test
  "Connect a TLC refusal proof and its counterexamples to the pinned Planos fixture."
  (:require [autonomous.acceptance.denial-fixture :as db]
            [autonomous.acceptance.planos-denial-candidate-test :as candidate]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.acceptance.testing :as verification]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.test :refer [deftest is testing]]
            [hive-recife.core :as recife]
            [hive-test.evidence :as evidence]
            [recife.core :as r]
            [recife.helpers :as rh]))

(defn- verdict [state]
  (let [{:keys [status refusal run-id]} (::expected state)
        {:keys [code reason summary correlation]} (::response state)
        policy (::policy state)]
    (cond
      (or (not= status code)
          (not= refusal (if (= :trust-summary policy) summary reason))) :failed
      (and (not= :ignore-correlation policy) (not= run-id correlation)) :incomplete
      (and (not= :ignore-readback policy) (not= (::before state) (::record state))) :failed
      :else :passed)))

(defn- execute-step [state]
  (case (::phase state)
    :requested
    (assoc state ::phase :sampled ::before (::record state))

    :sampled
    (let [{:keys [status refusal run-id]} (::expected state)]
      (cond-> (assoc state ::phase :answered
                     ::response {:code status :summary refusal
                                 :reason (if (= :wrong-reason (::fault state)) :scope-denied refusal)
                                 :correlation (if (= :foreign-request (::fault state)) :foreign run-id)})
        (= :write-effect (::fault state))
        (update-in [::record :record/value :effect-count] inc)))

    :answered
    (r/done (assoc state ::phase :sealed ::verdict (verdict state)))

    (r/done state)))

(r/defproc denial-proof
  {:procs #{:actor} :local {:pc ::execute-step}}
  {::execute-step execute-step})

(r/defproc unrelated-writer
  {:procs #{:other} :local {:pc ::other-write}}
  {::other-write (fn [state] (update state ::other-record-changed? not))})

(rh/definvariant passing-denial-has-independent-evidence [state]
  (or (not= :passed (::verdict state))
      (let [response (::response state)
            expected (::expected state)]
        (and (= [(:status expected) (:refusal expected) (:run-id expected)]
                ((juxt :code :reason :correlation) response))
             (= (::before state) (::record state))
             (= (:record-id expected) (:record/id (::before state)))))))

(rh/definvariant no-denial-proof-passes [state]
  (not= :passed (::verdict state)))

(defn- plan-witness [compiled]
  (let [{case-id :case/id} (first (:plan/cases compiled))
        [route db] (:ok (receipt/checks-of compiled case-id))
        target (:check/readback db)]
    {:case-id case-id
     :path (get-in target [:readback/request :request/path])
     :record-id (:readback/record-id target)
     :status (get-in route [:check/declared :expect/status])
     :refusal (get-in route [:check/declared :expect/refusal])}))

(defn- model-expectation [witness]
  ;; Recife's TLC values use keywords for the finite identity and reason domains.
  {:case-id (:case-id witness)
   :status (:status witness)
   :refusal (keyword (:refusal witness))
   :run-id :fixture-run
   :record-id :protected-row})

(defn- model [expected fault policy property]
  {:name ::planos-denial-evidence
   :init-state {::phase :requested
                ::expected expected
                ::fault fault
                ::policy policy
                ::verdict :pending
                ::before {}
                ::response {}
                ::record {:record/id (:record-id expected) :record/version 1
                          :record/value {:name :before :effect-count 0}}
                ::other-record-changed? false}
   :components [denial-proof unrelated-writer
                (if (= :coverage property)
                  no-denial-proof-passes
                  passing-denial-has-independent-evidence)]
   :safety [(if (= :coverage property)
              "no-denial-proof-passes"
              "passing-denial-has-independent-evidence")]})

(defn- tlc-witness [result property]
  (let [trace (get-in result [:details :counterexample])
        path (mapv #(select-keys % [::phase ::expected ::fault ::policy ::before
                                   ::response ::record ::verdict ::other-record-changed?])
                   (:states trace))
        leaf (last path)]
    (is (= :fail (:status result)) (pr-str result))
    (is (= :safety (:violation-type trace)))
    (is (= :sealed (::phase leaf)))
    (is (= :passed (::verdict leaf)))
    {:path path :property property :violation-type (:violation-type trace)}))

(defn- compile-witness [bundle origin witness]
  (let [result (answer/bind
                (candidate/candidate-workflow bundle origin)
                #(verification/compile-counterexample (constantly %) witness))]
    (or (:ok result) (throw (ex-info "Could not compile the TLC witness" result)))))

(defn- fixture-record [record-id record]
  (-> record
      (assoc :record/id record-id)
      (update-in [:record/value :name] name)))

(defn- replay-witness [container bundle expected witness expected-verdict]
  (let [state (last (:path witness))
        {:keys [path record-id case-id]} expected
        run-id (str "tlc-planos-" (name (::fault state)))
        {:keys [code reason summary correlation]} (::response state)
        reason (name reason)
        summary (name summary)
        correlation (if (= :fixture-run correlation) run-id (name correlation))
        effect-count (get-in state [::record :record/value :effect-count])
        {:keys [result plan timeline writes]}
        (db/run-direct-denial!
         container {:path path :record-id record-id :case-id case-id :run-id run-id
                    :actor "agentes" :refusal reason :summary-refusal summary
                    :response-correlation correlation :emit-effect? (pos? effect-count)
                    :plan-for-origin #(compile-witness bundle % witness)})
        saved (:ok result)
        [api db] (:receipt/observations saved)
        response (get-in api [:evidence/value :api/request])
        readback (:evidence/value db)
        joined? (= [reason correlation] [(:refusal expected) run-id])
        replay (receipt/replay {:diagnosis evidence/diagnose}
                               (wire/read-edn (wire/print-edn saved))
                               {:run/id run-id :pin (receipt/pin plan)})]
    (is (= (model-expectation expected) (::expected state)))
    (is (= expected (plan-witness plan)))
    (is (= ["PUT"] writes))
    (is (= [path code reason correlation]
           ((juxt :request/path :request/status :response/refusal :request/correlation) response)))
    (is (= summary (get-in api [:evidence/value :expect/refusal])))
    (is (= (fixture-record record-id (::before state))
           (get-in readback [:readback/before :readback/record])))
    (is (= (if joined? [:before :dispatch :after] [:before :dispatch]) timeline))
    (is (= (when joined? (fixture-record record-id (::record state)))
           (:readback/record readback)))
    (is (= witness (get-in saved [:receipt/pin :pin/plan :plan/model-counterexample])))
    (is (= expected-verdict (:receipt/verdict saved)) (pr-str result))
    (is (= expected-verdict (get-in replay [:ok :replay/verdict])))
    (is (= :pin-mismatch
           (answer/outcome
            (receipt/replay {:diagnosis evidence/diagnose} saved
                            {:pin (receipt/pin (dissoc plan :plan/model-counterexample))}))))))

(deftest tlc-denial-counterexamples-match-native-run-and-replay
  (let [bundle (candidate/candidate-bundle)
        witness (plan-witness (candidate/compile-candidate bundle "http://127.0.0.1:18493"))
        scenarios [[:none :correct :coverage :passed]
                   [:wrong-reason :trust-summary :safety :failed]
                   [:write-effect :ignore-readback :safety :failed]
                   [:foreign-request :ignore-correlation :safety :incomplete]]
        receipts
        (mapv (fn [[fault policy property expected-verdict]]
                (testing (name fault)
                  (let [expected (model-expectation witness)
                        safety (recife/check! (model expected fault :correct :safety))]
                    (is (= :ok (:status safety)) (pr-str safety))
                    (is (pos? (or (get-in safety [:details :distinct-states]) 0)))
                    {:trace (tlc-witness (recife/check! (model expected fault policy property)) property)
                     :verdict expected-verdict})))
              scenarios)]
    (db/with-postgres
      (fn [container]
        (db/prepare-protected-record! container (:record-id witness))
        (doseq [{:keys [trace verdict]} receipts :when (seq (:path trace))]
          (testing (name (::fault (last (:path trace))))
            (replay-witness container bundle witness trace verdict)))))))
