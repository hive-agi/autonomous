(ns autonomous.acceptance.fixture-readiness-test
  (:require [autonomous.acceptance.denial-fixture :as db]
            [autonomous.acceptance.denial-readback-test :as denial]
            [autonomous.domain.wire :as wire]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hive.acceptance-replay-preview.addon :as preview]
            [hive.acceptance-replay-preview.fixture :as host-fixture]
            [hive-addon.mount.port :as mount]
            [hive-addon.protocol :as addon]
            [hive-compose.promote.fixture-evidence :as fixture]
            [hive-test.evidence :as evidence]))

(def ^:private fixture-plan
  {:fixture/version "1"
   :fixture/id "isolated-denial"
   :fixture/pins {"postgres" "16-alpine" "fixture" "denial-v1"}
   :fixture/endpoint "http://127.0.0.1"
   :fixture/services ["postgres"]
   :fixture/required-sensors []})

(def ^:private gate-id :check/fixture-ready)

(defn- case-plan [origin]
  (update-in (denial/fixture-plan origin) [:plan/cases 0 :case/checks] conj
             {:check/id gate-id :check/step :step/update
              :check/obligation :fixture-ready :check/expect {:expect/ready true}
              :check/fixture {:fixture/id (:fixture/id fixture-plan)
                              :fixture/fingerprint (fixture/fingerprint fixture-plan)
                              :fixture/services (:fixture/services fixture-plan)}}))

(defn- engine-health [filter]
  (let [{:keys [exit out]} (shell/sh "docker" "ps" "--all" "--filter" filter
                                     "--format" "{{.State}}")
        states (if (str/blank? out) [] (str/split-lines (str/trim out)))]
    (when (zero? exit)
      (case (count states)
        0 {}
        1 {"postgres" {:state (first states) :health :none}}
        nil))))

(defn- tool-invoke [instance params]
  (-> ((:handler (first (addon/tools instance))) params)
      :content first :text wire/read-edn))

(defn- execute-target [readiness run-id port request]
  (let [host (mount/atom-mount-host)
        plan (:plan request)
        instance (preview/make-addon
                  {:diagnosis evidence/diagnose
                   :targets {"denial-fixture" {:plan plan :case (:run/case request)
                                               :port (assoc port :readiness readiness)}}})
        id (addon/addon-id instance)
        replay (fn [mounted saved]
                 (get-in (tool-invoke mounted {"command" "replay" "plan" plan
                                               "run_id" run-id "receipt" saved}) [:ok]))]
    (mount/register! host instance)
    (try
      (is (true? (:success? (mount/init! host id {}))))
      (let [mounted (mount/registered host id)
            result (get-in (tool-invoke mounted {"command" "receipt" "target" "denial-fixture"
                                                  "run_id" run-id}) [:ok])
            saved (:preview/receipt result)
            alter-gate (fn [update!]
                         (update saved :receipt/observations
                                 (fn [rows]
                                   (mapv #(if (= gate-id (:evidence/check-id %)) (update! %) %) rows))))]
        {:saved saved :replay (replay mounted saved)
         :foreign-replay (when (= :passed (:receipt/verdict saved))
                           (replay mounted (alter-gate #(assoc-in % [:evidence/value :fixture/run]
                                                                  "foreign-run"))))
         :failed-replay (when (= :passed (:receipt/verdict saved))
                          (replay mounted
                                  (alter-gate #(assoc-in % [:evidence/value :fixture/readiness]
                                                         {:readiness/required ["postgres"]
                                                          :readiness/ready? false
                                                          :readiness/not-ready {"postgres" {:state "missing"}}}))))})
      (finally
        (mount/shutdown! host id)
        (mount/unregister! host id)))))

(defn- run-case [container run-id probe]
  (db/run-direct-denial!
   container
   {:path "/api/groups/group-1" :record-id "group-1" :case-id :case/denial
    :run-id run-id :refusal "capability-denied" :plan-for-origin case-plan
    :execute (partial execute-target probe run-id)}))

(deftest compose-readiness-gates-a-mounted-http-and-postgres-case
  (db/with-postgres
    (fn [container]
      (db/prepare-protected-record! container "group-1")
      (let [present (str "id=" container)
            absent (str "name=^/autonomous-readiness-absent-" (random-uuid) "$")
            calls (atom [])
            probe (fn [observe-plan filter]
                    (host-fixture/readiness-port
                     observe-plan fixture/observation
                     (fn [request]
                       (swap! calls conj request)
                       (when filter (engine-health filter)))))
            healthy (probe fixture-plan present)
            foreign-plan (assoc-in fixture-plan [:fixture/pins "fixture"] "wrong-build")
            variants [["ready" healthy :passed ["PUT"] [:before :dispatch :after] nil]
                      ["down" (probe fixture-plan absent) :failed [] [] :dependency-unavailable]
                      ["absent" (probe fixture-plan nil) :incomplete [] [] :sensor-absent]
                      ["wrong-pin" (probe foreign-plan present) :incomplete [] [] :sensor-absent]
                      ["wrong-run" #(assoc (healthy %) :fixture/run "foreign")
                       :incomplete [] [] :sensor-absent]
                      ["no-time" #(dissoc (healthy %) :fixture/observed-at)
                       :incomplete [] [] :sensor-absent]
                      ["refused" #(assoc (healthy %) :fixture/refusals [{:section "other"}])
                       :incomplete [] [] :sensor-absent]]]
        (is (= {"postgres" {:state "running" :health :none}} (engine-health present)))
        (is (= {} (engine-health absent)))
        (doseq [[run-id readiness status writes timeline cause] variants]
          (testing run-id
            (let [{:keys [result] :as run} (run-case container run-id readiness)
                  {:keys [saved replay failed-replay foreign-replay]} result
                  gate (some #(when (= gate-id (:evidence/check-id %)) %)
                             (:receipt/observations saved))
                  report (:receipt/report saved)]
              (is (= writes (:writes run)))
              (is (= timeline (:timeline run)))
              (is (= status (:receipt/verdict saved) (:replay/verdict replay)))
              (is (true? (:replay/agrees? replay)))
              (is (= cause (get-in report [:report/causes :check/refused])))
              (is (= (:report/causes report) (get-in replay [:replay/report :report/causes])))
              (case status
                :passed (do
                          (is (= :harness (:evidence/source gate)))
                          (is (= :ok (:evidence/observed gate)))
                          (is (= :failed (:replay/verdict failed-replay)))
                          (is (= :incomplete (:replay/verdict foreign-replay))))
                :failed (do
                          (is (= :fail (:evidence/observed gate)))
                          (is (= {"postgres" {:state "missing" :health :none}}
                                 (get-in gate [:evidence/value :fixture/readiness
                                               :readiness/not-ready])))
                          (is (= :infrastructure (get-in report [:report/failures 0 :check/layer])))
                          (is (= "postgres" (get-in report [:report/sensors 0 :dependency]))))
                :incomplete (is (nil? gate))))))
        (is (= (mapv (fn [[run-id]] {:run/id run-id :run/case :case/denial}) variants)
               @calls))))))
