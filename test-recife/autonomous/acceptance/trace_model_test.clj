(ns autonomous.acceptance.trace-model-test
  "TLC checks trace and log binding over bounded arrival and replay schedules."
  (:require [autonomous.acceptance.log :as log]
            [autonomous.acceptance.trace :as trace]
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

(def ^:private log-check
  (-> check
      (dissoc :check/trace)
      (assoc :check/id :check/log :check/obligation :log-observed
             :check/log {:log/request endpoint :log/service "reference"})))

(def ^:private log-fields
  {:span/service :log/service :span/run :log/run :span/case :log/case
   :span/operation :log/operation :span/revision :log/revision :span/request :log/request})

(defn- log-line [span]
  (reduce-kv (fn [entry field key]
               (if (contains? span field) (assoc entry key (get span field)) entry))
             {:log/check :check/log}
             log-fields))

(defn- verifier [state]
  (let [seen (::seen state)
        samples (mapv candidates seen)
        fault (::fault state)
        spans (cond-> samples
                (and (= :stitch fault) (contains? seen :left) (contains? seen :right))
                (conj (assoc (merge (:left candidates) (:right candidates)) :span/id "stitched"))
                (and (= :relabel fault) (contains? seen :foreign))
                (conj (assoc (:foreign candidates) :span/id "relabeled" :span/request request-id)))
        log? (= :log (::kind state))
        check (if log? log-check check)
        raw (merge context {:evidence/check-id (:check/id check)
                            :evidence/source (if log? :log :harness)
                            :evidence/obligation (:check/obligation check)
                            :evidence/provenance (if log? :fixture-log :fixture-span)
                            :evidence/observed :ok
                            :evidence/value (if log?
                                              (into [] (comp (remove #(= "error" (:span/id %)))
                                                             (map log-line)) spans)
                                              spans)})
        evidence (cond-> [raw] (::dispatched? state) (conj reply))
        verify (if log? log/verify trace/verify)]
    (if (= :trust-summary fault)
      (:evidence/observed raw)
      (or (:evidence/observed (first (verify run-id [check] evidence))) :incomplete))))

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

(defn- model
  ([fault invariants] (model :trace fault invariants))
  ([kind fault invariants]
   {:name ::response-evidence :init-state {::phase :open ::seen #{} ::dispatched? false
                                           ::verdict :none ::replay :none ::fault fault
                                           ::kind kind}
    :components (into [trace-lifecycle] (map first) invariants)
    :safety (mapv second invariants)}))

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

(rh/definvariant passing-requires-one-complete-log-line [state]
  (or (not= :ok (::verdict state))
      (and (::dispatched? state) (contains? (::seen state) :complete))))

(deftest log-replay-requires-its-own-complete-entry
  (let [law [passing-requires-one-complete-log-line "passing-requires-one-complete-log-line"]
        stable [replay-agrees-with-seal "replay-agrees-with-seal"]
        result (recife/check! (model :log :none [law stable]))
        reachable (recife/check! (model :log :none [[a-match-is-unreachable "a-match-is-unreachable"]]))]
    (is (= :ok (:status result)) (pr-str result))
    (is (= :ok (::replay (last (get-in reachable [:details :counterexample :states]))))
        (pr-str reachable))
    (doseq [fault [:stitch :relabel :trust-summary]]
      (testing (name fault)
        (let [result (recife/check! (model :log fault [law]))
              trace (get-in result [:details :counterexample])
              broken (last (:states trace))]
          (is (= :fail (:status result)) (pr-str result))
          (is (= :safety (:violation-type trace)))
          (is (= :ok (::verdict broken)))
          (is (not (contains? (::seen broken) :complete))))))))
