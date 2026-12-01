(ns autonomous.acceptance.settlement-model-test
  "Bounded settlement retry law checked by TLC."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-recife.core :as recife]
            [recife.core :as r]
            [recife.helpers :as rh]))

(defn- advance [state]
  (case (::phase state)
    :submitted
    (assoc state ::phase :persisted ::recorded-key :operation/one
           ::recorded-payload (::payload state) ::effects 1)

    :persisted
    (assoc state ::phase :reply-lost)

    :reply-lost
    (let [same-key? (= :operation/one (::recorded-key state))
          changed? (not= (::recorded-payload state) (::retry-payload state))
          duplicate? (and same-key? (not (::deduplicate? state)))]
      (r/done (if changed?
                (assoc state ::phase :retry-refused)
                (cond-> (assoc state ::phase :acknowledged)
                  duplicate? (update ::effects inc)))))

    (r/done state)))

(r/defproc ^:fair+ fair-settler
  {:procs #{:settler} :local {:pc ::fair-advance}}
  {::fair-advance advance})

(r/defproc unfair-settler
  {:procs #{:settler} :local {:pc ::unfair-advance}}
  {::unfair-advance advance})

(r/defproc interference
  {:procs #{:interference} :local {:pc ::tick}}
  {::tick (fn [state] (update state ::tick not))})

(rh/definvariant at-most-one-effect [state]
  (<= (::effects state) 1))

(rh/defproperty eventually-acknowledged [state]
  (rh/eventually (= :acknowledged (::phase state))))

(rh/defproperty eventually-refused [state]
  (rh/eventually (= :retry-refused (::phase state))))

(defn- model
  "One operation key and one lost reply. The first commit records the key,
   payload, and effect atomically."
  [settler deduplicate? same-payload?]
  (let [property (if same-payload? eventually-acknowledged eventually-refused)]
    {:name ::settlement-retry
     :init-state {::phase :submitted ::recorded-key :operation/none
                  ::payload 17 ::recorded-payload 0
                  ::retry-payload (if same-payload? 17 19)
                  ::deduplicate? deduplicate? ::effects 0 ::tick false}
     :components [settler interference at-most-one-effect property]
     :safety ["at-most-one-effect"]
     :liveness [(if same-payload? "eventually-acknowledged" "eventually-refused")]}))

(deftest lost-reply-retry-under-fair-settlement
  (let [result (recife/check! (model fair-settler true true))]
    (is (= :ok (:status result)) (pr-str result))
    (is (pos? (or (get-in result [:details :distinct-states]) 0)))))

(deftest a-retry-with-a-changed-payload-is-refused
  (let [result (recife/check! (model fair-settler true false))]
    (is (= :ok (:status result)) (pr-str result))
    (is (pos? (or (get-in result [:details :distinct-states]) 0)))))

(deftest settlement-faults-have-real-counterexamples
  (testing "without a fairness assumption the settlement can starve"
    (let [result (recife/check! (model unfair-settler true true))]
      (is (= :fail (:status result)) (pr-str result))
      (is (= :liveness (get-in result [:details :counterexample :violation-type]))
          (pr-str result))))
  (testing "disabling deduplication causes two effects for one key"
    (let [result (recife/check! (model fair-settler false true))
          trace (get-in result [:details :counterexample])]
      (is (= :fail (:status result)) (pr-str result))
      (is (= :safety (:violation-type trace)))
      (is (some #(= 2 (::effects %)) (:states trace)) (pr-str result)))))
