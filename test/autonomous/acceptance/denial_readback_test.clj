(ns autonomous.acceptance.denial-readback-test
  (:require [autonomous.acceptance.receipt :as receipt]
            [autonomous.acceptance.receipt-test :refer [reference-diagnosis]]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.test :refer [deftest is testing]]))

(def ^:private target
  {:request/method :put :request/origin "https://fixture.invalid"
   :request/path "/api/groups/group-1"})

(def ^:private plan
  {:workflow/id :workflow/deny-write :workflow/version "1"
   :workflow/contract {:contract/version "catalog-1"}
   :plan/cases
   [{:case/id :case/denial
     :case/steps [{:step/id :step/update :op/id :catalog/update :op/case :case/denial
                   :op/route {:route/method :put :route/path "/api/groups/group-1"}}]
     :case/checks [{:check/id :check/refused :check/step :step/update
                    :check/obligation :route-answered
                    :check/expect {:expect/status 403}}
                   {:check/id :check/unchanged :check/step :step/update
                    :check/obligation :readback-independent
                    :check/expect {:expect/present true :expect/unchanged true}
                    :check/readback {:readback/request target
                                     :readback/record-id "group-1"
                                     :readback/record-source :before-action}}]}]})

(defn fixture-plan [origin]
  (-> plan
      (assoc-in [:plan/cases 0 :case/checks 0 :check/expect :expect/refusal]
                "capability-denied")
      (assoc-in [:plan/cases 0 :case/checks 1 :check/readback :readback/request :request/origin]
                origin)))

(def ^:private protected
  {:record/id "group-1" :record/version 4
   :record/value {:name "original" :effects []}})

(defn- execute
  [{:keys [api-request state-after reader diagnosis run-id expected-refusal reported-refusal]
    :or {api-request (assoc target :request/correlation "request-17" :request/status 403)
         state-after protected
         reader identity
         diagnosis reference-diagnosis
         run-id "denial-17"}}]
  (let [plan (cond-> plan expected-refusal
               (assoc-in [:plan/cases 0 :case/checks 0 :check/expect :expect/refusal]
                         expected-refusal))
        timeline (atom [])
        queries (atom [])
        persist (atom protected)
        adapter {:adapter/id :http/direct :adapter/capability :cap/service
                 :adapter/observe
                 (fn [_ _]
                   (swap! timeline conj :dispatch)
                   (reset! persist state-after)
                   (answer/ok
                    [{:observed/obligation :route-answered
                      :observed/request "request-17"
                      :observed/source :api
                      :observed/value (cond-> {:expect/status (:request/status api-request)
                                               :api/request api-request}
                                        reported-refusal (assoc :expect/refusal reported-refusal))}]))}
        result (receipt/run
                {:diagnosis diagnosis
                 :adapters [adapter]
                 :readback (fn [query]
                             (swap! timeline conj (:readback/phase query))
                             (swap! queries conj query)
                             (reader {:readback/identity query :readback/record @persist}))}
                {:plan plan :run/id run-id :run/case :case/denial})]
    {:result result :timeline timeline :queries queries :plan plan}))

(defn denial-example
  "Seal a direct denial receipt with optional injected diagnosis and protected-row fault."
  [options]
  (execute options))

(deftest a-native-denial-is-judged-by-the-raw-http-reason
  (let [expected "capability-denied"
        other "scope-denied"
        request (assoc target :request/correlation "request-17" :request/status 403)
        exercised (fn [raw reported]
                    (execute {:api-request (cond-> request raw (assoc :response/refusal raw))
                              :expected-refusal expected
                              :reported-refusal reported}))
        passed (exercised expected other)
        saved (get-in passed [:result :ok])
        replay (fn [observed]
                 (receipt/replay {:diagnosis reference-diagnosis} observed
                                 {:run/id (:receipt/run saved)
                                  :pin (receipt/pin (:plan passed))}))]
    (is (= :passed (:receipt/verdict saved)))
    (is (= [:before :dispatch :after] @(:timeline passed)))
    (is (= :failed (get-in (exercised other expected) [:result :ok :receipt/verdict])))
    (is (= :incomplete (get-in (exercised nil expected) [:result :ok :receipt/verdict])))
    (is (= :passed (get-in (replay saved) [:ok :replay/verdict])))
    (is (= :failed
           (get-in (replay (assoc-in saved [:receipt/observations 0 :evidence/value :api/request
                                           :response/refusal] other))
                   [:ok :replay/verdict])))))

(defn- replay [saved]
  (receipt/replay {:diagnosis reference-diagnosis}
                  (wire/read-edn (wire/print-edn saved))
                  {:pin (receipt/pin plan)}))

(deftest the-direct-denial-correlates-two-independent-snapshots
  (let [{:keys [result queries timeline]} (execute {})
        saved (:ok result)
        [api db] (:receipt/observations saved)
        [before after] @queries]
    (is (= :passed (:receipt/verdict saved)) (pr-str result))
    (is (= [:before :dispatch :after] @timeline))
    (is (not (contains? before :request/id)))
    (is (= (assoc before :readback/phase :after :request/id "request-17") after))
    (is (= [:api :db] (mapv :evidence/source [api db])))
    (is (= "request-17" (:evidence/request db)))
    (is (= :passed (get-in (replay saved) [:ok :replay/verdict])))
    (is (= [:before :dispatch :after] @timeline))
    (testing "replay requires the original before snapshot and its identity"
      (is (= :incomplete
             (get-in (replay (update-in saved [:receipt/observations 1 :evidence/value]
                                        dissoc :readback/before))
                     [:ok :replay/verdict])))
      (is (= :incomplete
             (get-in (replay (assoc-in saved [:receipt/observations 1 :evidence/value
                                             :readback/before :readback/identity :readback/phase]
                                        :after))
                     [:ok :replay/verdict]))))))

(deftest a-403-with-any-observed-protected-change-fails
  (doseq [after [(assoc protected :record/version 5)
                 (assoc-in protected [:record/value :name] "rewritten")
                 (assoc-in protected [:record/value :effects] [:written])
                 nil]]
    (testing (pr-str after)
      (let [saved (get-in (execute {:state-after after}) [:result :ok])]
        (is (= :failed (:receipt/verdict saved)))
        (is (= :failed (get-in (replay saved) [:ok :replay/verdict])))))))

(deftest a-missing-or-foreign-snapshot-does-not-prove-denial
  (doseq [reader [(fn [_] nil)
                  (fn [row]
                    (if (= :before (get-in row [:readback/identity :readback/phase]))
                      (assoc row :readback/record nil)
                      row))
                  (fn [row] (assoc-in row [:readback/identity :run/id] "old-run"))
                  (fn [row] (assoc-in row [:readback/record :record/id] "group-2"))
                  (fn [row] (update row :readback/record dissoc :record/version))]]
    (let [saved (get-in (execute {:reader reader}) [:result :ok])]
      (is (= :incomplete (:receipt/verdict saved)))
      (is (= :incomplete (get-in (replay saved) [:ok :replay/verdict]))))))

(deftest a-post-dispatch-reader-cannot-replace-the-baseline
  (let [saved (get-in
               (execute {:state-after (assoc-in protected [:record/value :name] "rewritten")
                         :reader #(assoc % :readback/before %)})
               [:result :ok])]
    (is (= :failed (:receipt/verdict saved)))
    (is (= :failed (get-in (replay saved) [:ok :replay/verdict])))))

(deftest a-browser-absence-witness-cannot-substitute-for-a-direct-refusal
  (let [browser-only (assoc-in plan [:plan/cases 0 :case/steps 0 :op/capability] :cap/browser)]
    (is (= :invalid-readback-check
           (answer/outcome (receipt/checks-of browser-only :case/denial))))))

(deftest only-the-exact-correlated-refusal-can-discharge-the-unchanged-check
  (let [request (assoc target :request/correlation "request-17" :request/status 403)]
    (doseq [[api-request expected]
            [[(assoc request :request/path "/api/groups/other") :incomplete]
             [(assoc request :request/origin "https://wrong.invalid") :incomplete]
             [(assoc request :request/correlation "foreign") :incomplete]
             [(assoc request :request/status 200) :failed]]]
      (let [{:keys [result timeline]} (execute {:api-request api-request})
            saved (:ok result)]
        (is (= expected (:receipt/verdict saved)) (pr-str api-request))
        (is (= [:before :dispatch] @timeline))
        (is (= protected (get-in saved [:receipt/observations 1 :evidence/value
                                        :readback/before :readback/record])))))))
