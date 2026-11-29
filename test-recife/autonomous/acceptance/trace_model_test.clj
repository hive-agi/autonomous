(ns autonomous.acceptance.trace-model-test
  "TLC checks the trace verifier over bounded arrival and replay schedules."
  (:require [autonomous.acceptance.trace :as trace]
            [clojure.test :refer [deftest is testing]]
            [hive-recife.core :as recife]
            [recife.core :as r]
            [recife.helpers :as rh]))

(def ^:private run-id "model-run")
(def ^:private request-id "model-request")
(def ^:private endpoint {:request/method :put :request/origin "https://model.invalid"
                         :request/path "/groups/one"})

(def ^:private check
  {:check/id :check/trace :check/case :case/denial :check/step :step/deny
   :check/operation :catalog/update :check/revision "catalog-1"
   :check/obligation :trace-observed :check/response-source :api
   :check/response {:check/id :check/response :expect/status 403}
   :check/trace {:trace/request endpoint :trace/service "reference"}})

(def ^:private context
  {:evidence/run run-id :evidence/case :case/denial :evidence/step :step/deny
   :evidence/operation :catalog/update :evidence/revision "catalog-1"
   :evidence/request request-id})

(def ^:private reply
  (merge context {:evidence/check-id :check/response :evidence/source :api
                  :evidence/obligation :route-answered :evidence/provenance :dispatch
                  :evidence/observed :ok
                  :evidence/value {:api/request (assoc endpoint :request/status 403
                                                                :request/correlation request-id)}}))

(def ^:private matched
  {:trace/id "trace" :span/id "complete" :span/service "reference" :span/status :ok
   :span/run run-id :span/case ":case/denial" :span/check :check/trace
   :span/operation :catalog/update :span/revision "catalog-1" :span/request request-id})

(def ^:private candidates
  {:complete matched
   :error (assoc matched :span/id "error" :span/status :error)
   :foreign (assoc matched :span/id "foreign" :span/request "other-request")
   :left (dissoc (assoc matched :span/id "left") :span/request)
   :right (dissoc (assoc matched :span/id "right") :span/revision)})

(defn- verifier [state]
  (let [seen (::seen state)
        samples (mapv candidates seen)
        fault (::fault state)
        spans (cond-> samples
                (and (= :stitch fault) (contains? seen :left) (contains? seen :right))
                (conj (assoc (merge (:left candidates) (:right candidates)) :span/id "stitched"))
                (and (= :relabel fault) (contains? seen :foreign))
                (conj (assoc (:foreign candidates) :span/id "relabeled" :span/request request-id)))
        raw (merge context {:evidence/check-id :check/trace :evidence/source :harness
                            :evidence/obligation :trace-observed
                            :evidence/provenance :fixture-span
                            :evidence/observed :ok
                            :evidence/value spans})
        evidence (cond-> [raw] (::dispatched? state) (conj reply))]
    (or (:evidence/observed (first (trace/verify run-id [check] evidence))) :incomplete)))

(defn- step [{:keys [action candidate] :as state}]
  (case (::phase state)
    :open
    (case action
      :receive (update state ::seen conj candidate)
      :dispatch (assoc state ::dispatched? true)
      :seal (assoc state ::phase :sealed ::verdict (verifier state))
      state)

    :sealed
    (if (= :replay action)
      (assoc state ::phase :replayed ::replay (verifier state))
      state)

    :replayed
    (if (= :seal action) (assoc state ::phase :sealed) state)))

(r/defproc trace-lifecycle
  {:procs #{:host} :local {:pc ::advance}}
  {[::advance {:action #{:receive :dispatch :seal :replay} :candidate (set (keys candidates))}]
   step})

(rh/definvariant passing-requires-one-complete-span [state]
  (or (not= :ok (::verdict state))
      (and (::dispatched? state)
           (contains? (::seen state) :complete)
           (not (contains? (::seen state) :error)))))

(rh/definvariant replay-agrees-with-seal [state]
  (or (not= :replayed (::phase state))
      (= (::verdict state) (::replay state))))

(rh/definvariant a-match-is-unreachable [state]
  (not= :ok (::replay state)))

(defn- model [fault invariants]
  {:name ::trace-check :init-state {::phase :open ::seen #{} ::dispatched? false
                                    ::verdict :none ::replay :none ::fault fault}
   :components (into [trace-lifecycle] (map first) invariants)
   :safety (mapv second invariants)})

(def ^:private binding-law
  [passing-requires-one-complete-span "passing-requires-one-complete-span"])

(deftest exact-span-binding-holds-under-all-bounded-arrival-orders
  (let [result (recife/check! (model :none [binding-law [replay-agrees-with-seal "replay-agrees-with-seal"]]))]
    (is (= :ok (:status result)) (pr-str result))
    (is (pos? (get-in result [:details :distinct-states] 0))))
  (let [result (recife/check! (model :none [[a-match-is-unreachable "a-match-is-unreachable"]]))
        trace (get-in result [:details :counterexample])]
    (is (= :fail (:status result)) (pr-str result))
    (is (= :safety (:violation-type trace)))
    (is (= :ok (::replay (last (:states trace)))))))

(deftest stitched-and-relabelled-inputs-have-counterexamples
  (doseq [[fault required] [[:stitch #{:left :right}] [:relabel #{:foreign}]]]
    (testing (name fault)
      (let [result (recife/check! (model fault [binding-law]))
            trace (get-in result [:details :counterexample])
            broken (last (:states trace))]
        (is (= :fail (:status result)) (pr-str result))
        (is (= :safety (:violation-type trace)))
        (is (= :ok (::verdict broken)))
        (is (every? (::seen broken) required))
        (is (not (contains? (::seen broken) :complete)))))))
