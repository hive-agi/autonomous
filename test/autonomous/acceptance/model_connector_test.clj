(ns autonomous.acceptance.model-connector-test
  "Test-boundary integrations for schema sampling, finite models and receipts.
   Samples retain sampled provenance; one generated form travels through the
   existing planner, runner and replay path against a hermetic service."
  (:require [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.planos-fixture :as fixture]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.acceptance.testing :as testing]
            [autonomous.domain.answer :as answer]
            [clojure.test :refer [deftest is testing]]
            [hive-schemas.test :as schemas]
            [hive-test.stateful :as stateful]
            [malli.core :as m]))

(def ^:private form-schema
  [:map
   [:id [:enum "group-1" "group-2" "group-3"]]
   [:name :string]
   [:description :string]])
(def ^:private state-schema
  [:map [:submitted? :boolean]
   [:reply [:enum :none :pending :lost :received]]
   [:effects [:vector :keyword]] [:seen-keys [:set :keyword]]
   [:operation-key [:maybe :keyword]]])
(def operation-key :settlement-42)

(defn- commit-effect [model deduplicate?]
  (let [op-key (:operation-key model)
        already-seen? (contains? (:seen-keys model) op-key)]
    (cond-> (assoc model :reply :pending)
      (or (not deduplicate?) (not already-seen?)) (update :effects conj op-key)
      true (update :seen-keys conj op-key))))

(defn settlement-machine
  "A test-owned model of a lost settlement response followed by same-key retry."
  [deduplicate?]
  {:init (fn [] {:submitted? false :reply :none :effects []
                 :seen-keys #{} :operation-key nil})
   :commands
   {:submit {:pre (fn [{:keys [submitted?]} _] (not submitted?))
             :next (fn [model _] (assoc model :submitted? true
                                         :operation-key operation-key))}
    :commit {:pre (fn [{:keys [submitted? reply]} _]
                    (and submitted? (= :none reply)))
             :next (fn [model _] (commit-effect model deduplicate?))}
    :lose-reply {:pre (fn [{:keys [reply]} _] (= :pending reply))
                 :next (fn [model _] (assoc model :reply :lost))}
    :retry {:pre (fn [{:keys [reply]} _] (= :lost reply))
            :next (fn [model _]
                    (-> (commit-effect model deduplicate?)
                        (assoc :reply :received)))}}
   :invariants {:at-most-one-durable-effect
                 (fn [{:keys [effects]}]
                   (<= (count (filter #{operation-key} effects)) 1))}
   :goals {:reply-stays-reachable
           (fn [{:keys [reply]}] (= :received reply))}})

(def ^:private declared-outcomes
  ;; Independent expectations: this table is test-owned, never read from a run.
  {:route-answered {:create {:expect/status 201}
                    :update {:expect/status 200}
                    :delete {:expect/status 204}}
   :effect-written {:update {:expect/status 200}}
   :effect-deleted {:delete {:expect/status 204}}})

(defn- generated-workflow [form]
  (assoc-in fixture/writer-workflow
            [:workflow/cases 0 :case/steps 1 :step/binding :binding/form]
            form))

(defn- diagnosis [run-id checks {:keys [evidence]}]
  (let [rows (mapv (fn [check]
                     (let [fact (some #(when (= (:check/id check)
                                                (:evidence/check-id %)) %)
                                      evidence)
                           verdict (when fact
                                     (receipt/expectation-verdict
                                      (:check/declared check) (:evidence/value fact)))]
                       {:check/id (:check/id check)
                        :check/status (case verdict
                                        :ok :passed
                                        :fail :failed
                                        :incomplete)}))
                   checks)
        statuses (set (map :check/status rows))
        status (cond
                 (contains? statuses :failed) :failed
                 (contains? statuses :incomplete) :incomplete
                 :else :passed)]
    {:report/run run-id
     :report/status status
     :report/pass? (= :passed status)
     :report/checks rows
     :report/failures (filterv #(= :failed (:check/status %)) rows)
     :report/explained []
     :report/rejected []}))

(defn- service-adapter [sample]
  (let [store (atom {})
        calls (atom 0)]
    {:store store
     :calls calls
     :adapter {:adapter/id :svc/generated-case
               :adapter/capability :cap/service
               :adapter/observe
               (fn [op ctx]
                 (swap! calls inc)
                 (case (:op/effect op)
                   :create (swap! store assoc :created true)
                   :update (swap! store assoc :updated (:op/args op))
                   :delete (reset! store {})
                   nil)
                 (answer/ok
                  (mapv (fn [obligation]
                          {:observed/obligation obligation
                           :observed/provenance :dispatch
                           :observed/value (get-in declared-outcomes
                                                    [obligation (:op/effect op)]
                                                    {:expect/status 200})
                           :observed/detail {:sample/seed (:sample/seed sample)
                                             :sample/label (:sample/label sample)
                                             :sample/input (:sample/input sample)}})
                        (:step/checked ctx))))}}))

(deftest schema-samples-are-reproducible-and-feed-the-real-plan
  (let [seed 20261129
        raw (schemas/seeded-cases form-schema seed 8)
        samples (testing/sampled-cases seed raw)
        generate-args (schemas/command-gen form-schema {:seed seed :n 8 :as :coll})
        args (generate-args {})]
    (testing "labels, seed and exact generated values remain visible"
      (is (= raw (schemas/seeded-cases form-schema seed 8)))
      (is (= 8 (count samples)))
      (is (every? #(= :sampled (:sample/coverage %)) samples))
      (is (every? #(m/validate form-schema (:sample/input %)) samples))
      (is (every? #(= seed (:sample/seed %)) samples)))
    (testing "generated update forms compile into data-only plans"
      (is (= 8 (count args)))
      (doseq [[i form] (map-indexed vector args)]
        (let [sample {:sample/label (keyword (str "case-" i))
                      :sample/seed seed :sample/input form :sample/coverage :sampled}
              compiled (testing/compile-sampled generated-workflow sample)]
          (is (answer/ok? compiled) (str "plan refused: " (pr-str (:error compiled))))
          (is (= sample (get-in compiled [:ok :plan/generation])))
          (is (= form (get-in compiled [:ok :plan/cases 0 :case/steps 1 :op/args]))))))))

(deftest invalid-route-identity-refuses-before-a-runtime-adapter
  (let [invalid {:id "" :name "bad route" :description "empty path segment"}
        sample {:sample/label :invalid-id :sample/seed 17
                :sample/input invalid :sample/coverage :sampled}
        compiled (testing/compile-sampled generated-workflow sample)]
    (is (false? (m/validate form-schema invalid)))
    (is (= :route-not-served (answer/outcome compiled)))
    (is (= "/api/reference/groups/"
           (get-in compiled [:error :data :want :path])))))

(deftest generated-plan-runs-and-replays-through-the-existing-receipt-path
  (let [seed 20261129
        form (first ((schemas/command-gen form-schema {:seed seed :n 1 :as :coll}) {}))
        sample {:sample/label :case-0 :sample/seed seed
                :sample/input form :sample/coverage :sampled}
        compiled (testing/compile-sampled generated-workflow sample)
        p (:ok compiled)
        svc (service-adapter sample)
        request {:plan p :run/id (str "sample-" seed "-" (name (:sample/label sample)))
                 :run/case :case/escritorio-write}
        run (receipt/run {:diagnosis diagnosis :adapters [(:adapter svc)] :sensors []}
                         request)
        r (:ok run)
        call-count @(:calls svc)
        store-after-run @(:store svc)
        replayed (when r (receipt/replay {:diagnosis diagnosis} r {}))]
    (is (answer/ok? compiled) (pr-str (:error compiled)))
    (is (answer/ok? run) (pr-str (:error run)))
    (testing "the independent expected result is the runner's verdict"
      (is (= :passed (:receipt/verdict r)))
      (is (= :passed (get-in r [:receipt/report :report/status])))
      (is (= 3 call-count))
      (is (= {} store-after-run)))
    (testing "receipt evidence carries the seed and generated input"
      (is (= 3 (count (:receipt/observations r))))
      (is (every? #(= seed (get-in % [:evidence/detail :sample/seed]))
                  (:receipt/observations r)))
      (is (some #(= form (get-in % [:evidence/detail :sample/input]))
                (:receipt/observations r))))
    (testing "replay uses stored evidence with no second effect"
      (is (answer/ok? replayed) (pr-str (:error replayed)))
      (is (true? (get-in replayed [:ok :replay/agrees?])))
      (is (= :passed (get-in replayed [:ok :replay/verdict])))
      (is (= call-count @(:calls svc)))
      (is (= store-after-run @(:store svc))))))

(deftest finite-model-verdict-preserves-counterexamples-and-bounds
  (let [safe (stateful/check (settlement-machine true))
        unsafe (stateful/check (settlement-machine false))
        violation (first (:invariant-violations unsafe))
        safe-verdict (testing/model-verdict safe)
        unsafe-verdict (testing/model-verdict unsafe)
        truncated (testing/model-verdict {:ok? false :truncated? true
                                          :states 17 :dead-ends [:possible]})
        truncated-witness (testing/model-verdict
                           {:ok? false :truncated? true
                            :invariant-violations [violation]})
        vacuous (testing/model-verdict {:ok? true :truncated? false
                                        :vacuity {:reason :no-commands}})]
    (testing "the safe model completes with a valid initial state"
      (is (:ok? safe) (stateful/report-str safe))
      (is (false? (:truncated? safe)))
      (is (m/validate state-schema ((:init (settlement-machine true)))))
      (is (= :passed (:model/status safe-verdict))))
    (testing "a concrete violation remains a failure"
      (is (false? (:ok? unsafe)))
      (is (= [[:submit nil] [:commit nil] [:lose-reply nil] [:retry nil]]
             (:path violation)))
      (is (= :failed (:model/status unsafe-verdict)))
      (is (= :failed (:model/status truncated-witness))))
    (testing "truncation cannot turn possible dead-ends into a conclusion"
      (is (= :incomplete (:model/status truncated)))
      (is (= 17 (:model/states truncated)))
      (is (nil? (:model/dead-ends truncated))))
    (testing "vacuity remains visible and incomplete"
      (is (= :incomplete (:model/status vacuous)))
      (is (= {:reason :no-commands} (:model/vacuity vacuous))))))

(deftest model-counterexample-can-be-compiled-by-an-explicit-app-builder
  (let [unsafe (stateful/check (settlement-machine false))
        violation (first (:invariant-violations unsafe))
        compiled (testing/compile-counterexample (fn [_] fixture/writer-workflow)
                                                 violation)]
    (is (seq (:path violation)))
    (is (answer/ok? compiled) (pr-str (:error compiled)))
    (is (= violation (get-in compiled [:ok :plan/model-counterexample])))
    (is (= (:path violation)
           (get-in compiled [:ok :plan/model-counterexample :path])))))
