(ns autonomous.acceptance.recife-connector-test
  "Optional host integration against the real hive-recife checker."
  (:require [autonomous.acceptance.testing :as testing]
            [clojure.test :refer [deftest is]]
            [hive-recife.core :as recife]
            [hive-recife.examples.verdict-handoff :as example]))

(deftest recife-check-retains-a-real-temporal-counterexample
  (let [pin {:workflow/id :wf/verdict-handoff :workflow/version "1"}
        spec (-> (example/safety-spec)
                 (assoc :name :verdict-handoff/unfair-liveness
                        :liveness ["eventually-committed"])
                 (update :components conj example/eventually-committed))
        raw (recife/check! spec)
        checked (testing/recife-verdict pin raw)
        counterexample (get-in checked [:recife/details :counterexample])
        violation (get-in checked [:recife/details :trace-info :violation])]
    (is (= :fail (:status raw)))
    (is (= :failed (:recife/status checked)))
    (is (= pin (:recife/pin checked)))
    (is (= :liveness (:violation-type counterexample)))
    (is (seq (:states counterexample)))
    (is (contains? #{:stuttering :back-to-state} (:type violation)))
    (is (= (get-in raw [:details :trace-info :violation]) violation))))

(deftest recife-check-preserves-pin-and-normalizes-its-result
  (let [pin {:workflow/id :wf/verdict-handoff :workflow/version "1"}
        raw (recife/check! (example/safety-spec))
        normalized (testing/recife-verdict pin raw)]
    (is (= :ok (:status raw)) "the opt-in fixture is a known-safe live check")
    (is (= pin (:recife/pin normalized)))
    (is (= (:details raw) (:recife/details normalized)))
    (is (= :passed (:recife/status normalized)))
    (is (pos? (get-in raw [:details :generated-states])))
    (is (= :failed (:recife/status
                    (testing/recife-verdict pin
                                            {:status :fail
                                             :details {:counterexample {:path [:a :b]}}}))))
    (is (= :incomplete (:recife/status
                        (testing/recife-verdict pin
                                                {:status :skip
                                                 :details {:reason :budget}}))))))
