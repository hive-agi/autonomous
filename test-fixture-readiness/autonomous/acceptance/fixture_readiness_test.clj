(ns autonomous.acceptance.fixture-readiness-test
  (:require [autonomous.acceptance.denial-fixture :as db]
            [autonomous.acceptance.denial-readback-test :as denial]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.wire :as wire]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hive.acceptance-replay-preview.addon :as preview]
            [hive.acceptance-replay-preview.fixture :as host-fixture]
            [hive-addon.mount.port :as mount]
            [hive-addon.protocol :as addon]
            [hive-compose.promote.fixture-evidence :as fixture]
            [hive-compose.promote.trace :as compose-trace]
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

(def ^:private span-service "larkfield-catalog-fixture")
(def ^:private trace-check-id :check/trace)

(defn- traced-case-plan [origin]
  (update-in (case-plan origin) [:plan/cases 0 :case/checks] conj
             {:check/id trace-check-id :check/step :step/update
              :check/obligation :trace-observed :check/expect {:expect/trace true}
              :check/trace {:trace/service span-service
                            :trace/request {:request/method :put :request/origin origin
                                            :request/path "/api/groups/group-1"}}}))

(defn- raw-attributes [m]
  (mapv (fn [[k v]] {"key" k "value" {"stringValue" v}}) m))

(defn- server-span [received]
  {"spanId" "0000000000000001"
   "name" "PUT /api/groups/group-1"
   "status" {"code" "STATUS_CODE_OK"}
   "attributes" (raw-attributes {"hive.run.id" (:run/id received)
                                 "test.id" ":case/denial"
                                 "hive.operation" "catalog/update"
                                 "hive.artifact.revision" "catalog-1"
                                 "hive.request.id" (:request/id received)})})

(defn- replace-attribute [span attr value]
  (update span "attributes"
          (fn [attrs]
            (cond-> (filterv #(not= attr (get % "key")) attrs)
              value (conj {"key" attr "value" {"stringValue" value}})))))

(defn- observed-traces [span mode]
  (let [wrong-request (-> span
                          (assoc "spanId" "0000000000000002" "status" {"code" 2})
                          (replace-attribute "hive.request.id" "foreign-request"))
        foreign-run (-> span
                        (assoc "spanId" "0000000000000003" "status" {"code" 2})
                        (replace-attribute "hive.run.id" "foreign-run"))
        spans (case mode
                :ready [span wrong-request foreign-run]
                :error [(assoc span "status" {"code" 2})]
                :stale [(replace-attribute span "hive.artifact.revision" "older")]
                :foreign [foreign-run]
                :wrong-request [wrong-request]
                :split [(replace-attribute span "hive.request.id" nil)
                        (-> span
                            (assoc "spanId" "0000000000000004")
                            (replace-attribute "hive.artifact.revision" nil))]
                :missing []
                :wrong-service [span]
                :resource-request [(replace-attribute span "hive.request.id" nil)]
                :conflict [span (assoc span "status" {"code" 2})])
        service (if (= :wrong-service mode) "decoy-service" span-service)
        resource (cond-> (raw-attributes {"service.name" service})
                   (= :resource-request mode)
                   (into (filter #(= "hive.request.id" (get % "key")) (get span "attributes"))))]
    [(compose-trace/trace-result
      "00000000000000000000000000000001"
      {"resourceSpans" [{"resource" {"attributes" resource}
                         "scopeSpans" [{"spans" spans}]}]})]))

(defn- trace-run [container mode probes]
  (let [run-id (name mode)
        client-request (str run-id "-request")
        server-observation (atom nil)
        mode* (if (= :wrong-response mode) :ready mode)
        snapshot! (fn [scope]
                    (swap! probes conj scope)
                    (observed-traces @server-observation mode*))
        port (host-fixture/trace-port snapshot! fixture/trace-joins fixture/->evidence-run)
        ready (when (not= :blocked mode)
                (host-fixture/readiness-port fixture-plan fixture/observation
                                             (fn [_] (engine-health (str "id=" container)))))]
    (db/run-direct-denial!
     container
     {:path "/api/groups/group-1" :record-id "group-1" :case-id :case/denial
      :run-id run-id :request-id client-request
      :response-correlation (when (= :wrong-response mode) "wrong-echo")
      :refusal "capability-denied" :plan-for-origin traced-case-plan
      :record-http! #(reset! server-observation (server-span %))
      :execute (fn [application request]
                 (execute-target ready run-id (assoc application :trace port) request))})))

(defn- trace-check-status [report]
  (:check/status (some #(when (= trace-check-id (:check/id %)) %)
                       (:report/checks report))))

(deftest compose-spans-bind-to-the-dispatched-http-response
  (db/with-postgres
    (fn [container]
      (db/prepare-protected-record! container "group-1")
      (doseq [[mode expected trace-status] [[:ready :passed :passed]
                                            [:error :failed :failed]
                                            [:stale :incomplete :incomplete]
                                            [:foreign :incomplete :incomplete]
                                            [:wrong-request :incomplete :incomplete]
                                            [:split :incomplete :incomplete]
                                            [:missing :incomplete :incomplete]
                                            [:wrong-service :incomplete :incomplete]
                                            [:resource-request :incomplete :incomplete]
                                            [:conflict :incomplete :incomplete]
                                            [:wrong-response :incomplete :incomplete]
                                            [:blocked :incomplete :incomplete]]]
        (testing (name mode)
          (let [calls (atom [])
                {:keys [result plan writes timeline]} (trace-run container mode calls)
                {:keys [saved replay]} result
                trace-row (some #(when (= trace-check-id (:evidence/check-id %)) %)
                                (:receipt/observations saved))
                replay! #(-> (receipt/replay {:diagnosis evidence/diagnose} %
                                            {:run/id (name mode) :pin (receipt/pin plan)})
                             :ok :replay/report)]
            (is (= (if (= :blocked mode) [] ["PUT"]) writes))
            (is (= (case mode
                     :blocked []
                     :wrong-response [:before :dispatch]
                     [:before :dispatch :after])
                   timeline))
            (is (= expected (:receipt/verdict saved) (:replay/verdict replay)))
            (is (true? (:replay/agrees? replay)))
            (is (= trace-status
                   (trace-check-status (:receipt/report saved))
                   (trace-check-status (:replay/report replay))))
            (if (contains? #{:blocked :wrong-response} mode)
              (is (= [] @calls))
              (is (= [{:run/id (name mode) :run/case :case/denial :check/id trace-check-id
                       :step/id :step/update :op/id :catalog/update :contract/version "catalog-1"
                       :request/id (str (name mode) "-request")}] @calls)))
            (when (= :ready mode)
              (is (= :ok (:evidence/observed trace-row)))
              (is (= ["ready-request" "foreign-request"]
                     (mapv :span/request (:evidence/value trace-row))))
              (let [alter (fn [id f]
                            (update saved :receipt/observations
                                    (fn [rows]
                                      (mapv #(if (= id (:evidence/check-id %)) (f %) %) rows))))]
                (is (= :incomplete
                       (trace-check-status
                        (replay! (alter trace-check-id
                                        #(update % :evidence/value
                                                 (fn [spans]
                                                   (mapv (fn [span]
                                                           (assoc span :span/revision "replayed-old"))
                                                         spans))))))))
                (is (= :incomplete
                       (trace-check-status
                        (replay! (alter :check/refused
                                        #(-> %
                                             (assoc :evidence/request "swapped-response")
                                             (assoc-in [:evidence/value :api/request :request/correlation]
                                                       "swapped-response")))))))
                (is (= :passed
                       (trace-check-status
                        (replay! (alter trace-check-id #(assoc % :evidence/observed :fail)))))))
              (is (= 1 (count @calls))))))))))

(def ^:private log-check-id :check/log)
(def ^:private log-message "fixture diagnostic payload stays local")

(defn- logged-case-plan [origin]
  (update-in (traced-case-plan origin) [:plan/cases 0 :case/checks] conj
             {:check/id log-check-id :check/step :step/update
              :check/obligation :log-observed :check/expect {:expect/log true}
              :check/log {:log/service span-service
                          :log/request {:request/method :put :request/origin origin
                                        :request/path "/api/groups/group-1"}}}))

(defn- observed-logs [received mode]
  (let [line (fn [run case request]
               (str "hive.run.id=" run " test.id=" case
                    " hive.operation=catalog/update hive.artifact.revision=catalog-1"
                    " hive.request.id=" request " message=\"" log-message "\""))
        run (:run/id received)
        request (:request/id received)
        wanted (line run ":case/denial" request)
        foreign (line run ":case/denial" "unrelated-request")
        prefixed (line run ":case/denial-shadow" request)]
    (case mode
      :wrong-request {span-service foreign}
      :wrong-case {span-service prefixed}
      :wrong-service {"decoy-service" wanted}
      :conflict {span-service (str wanted " hive.request.id=unrelated-request")}
      :qualified-decoy {span-service (line run ":case/denial" (str ":" request))}
      :numeric-decoy {span-service (line run ":case/denial" "42")}
      {"unavailable-service" nil
       span-service (str/join "\n" [foreign prefixed
                                    (line "different-run" ":case/denial" request)
                                    wanted wanted])})))

(defn- request-for [mode]
  (case mode
    :numeric-request "0042"
    :numeric-decoy "0042"
    :qualified-request "req/observed"
    :qualified-decoy "req/target"
    (str (name mode) "-request")))

(defn- log-run [container mode probes]
  (let [run-id (name mode)
        recorded (atom nil)
        trace (host-fixture/trace-port
               (fn [_]
                 (if (= :missing-trace mode) [] (observed-traces (server-span @recorded) :ready)))
               fixture/trace-joins fixture/->evidence-run)
        log (host-fixture/log-port
             (fn [scope]
               (swap! probes conj scope)
               (observed-logs @recorded mode))
             fixture/log-joins fixture/->evidence-run)
        readiness (when (not= :blocked mode)
                    (host-fixture/readiness-port fixture-plan fixture/observation
                                                 (fn [_] (engine-health (str "id=" container)))))]
    (db/run-direct-denial!
     container
     {:path "/api/groups/group-1" :record-id "group-1" :case-id :case/denial
      :run-id run-id :request-id (request-for mode)
      :response-correlation (when (= :wrong-response mode) "wrong-echo")
      :refusal "capability-denied" :plan-for-origin logged-case-plan
      :record-http! #(reset! recorded %)
      :execute (fn [application request]
                 (execute-target readiness run-id (assoc application :trace trace :log log) request))})))

(defn- log-check-status [report]
  (:check/status (some #(when (= log-check-id (:check/id %)) %) (:report/checks report))))

(deftest hosted-log-evidence-replays-against-the-observed-http-response
  (db/with-postgres
    (fn [container]
      (db/prepare-protected-record! container "group-1")
      (doseq [[mode expected log-status]
              [[:ready :passed :passed]
               [:numeric-request :passed :passed]
               [:qualified-request :passed :passed]
               [:qualified-decoy :incomplete :incomplete]
               [:numeric-decoy :incomplete :incomplete]
               [:wrong-request :incomplete :incomplete]
               [:wrong-case :incomplete :incomplete]
               [:wrong-service :incomplete :incomplete]
               [:conflict :incomplete :incomplete]
               [:missing-trace :incomplete :passed]
               [:wrong-response :incomplete :incomplete]
               [:blocked :incomplete :incomplete]]]
        (testing (name mode)
          (let [calls (atom [])
                {:keys [result plan writes timeline]} (log-run container mode calls)
                {:keys [saved replay]} result
                trace-status (if (contains? #{:missing-trace :blocked :wrong-response} mode)
                               :incomplete :passed)
                rows (:receipt/observations saved)]
            (is (= (if (= :blocked mode) [] ["PUT"]) writes))
            (is (= (case mode :blocked [] :wrong-response [:before :dispatch]
                         [:before :dispatch :after]) timeline))
            (is (= expected (:receipt/verdict saved) (:replay/verdict replay)))
            (is (true? (:replay/agrees? replay)))
            (is (= trace-status (trace-check-status (:replay/report replay))))
            (is (= log-status (log-check-status (:receipt/report saved))
                   (log-check-status (:replay/report replay))))
            (is (= (if (contains? #{:blocked :wrong-response} mode) []
                       [{:run/id (name mode) :run/case :case/denial
                         :check/id log-check-id :step/id :step/update :op/id :catalog/update
                         :contract/version "catalog-1" :request/id (request-for mode)}])
                   @calls))
            (is (not (str/includes? (wire/print-edn saved) log-message)))
            (when (= :ready mode)
              (let [i (first (keep-indexed (fn [i row]
                                            (when (= log-check-id (:evidence/check-id row)) i))
                                          rows))
                    path [:receipt/observations i]
                    row (get rows i)
                    sample-path (into path [:evidence/value 0])
                    replay! (fn [candidate]
                              (-> (receipt/replay {:diagnosis evidence/diagnose} candidate
                                                  {:run/id "ready" :pin (receipt/pin plan)})
                                  :ok :replay/report log-check-status))]
                (is (= :log (:evidence/source row)))
                (is (= [{:log/service span-service :log/run "ready" :log/case ":case/denial"
                         :log/check log-check-id :log/operation :catalog/update
                         :log/revision "catalog-1" :log/request "ready-request"}]
                       (:evidence/value row)))
                (doseq [[field value] [[:log/request "foreign-request"]
                                       [:log/run "foreign-run"]
                                       [:log/revision "stale"]]]
                  (is (= :incomplete (replay! (assoc-in saved (conj sample-path field)
                                                         value)))))
                (is (= :incomplete (replay! (assoc-in saved (conj path :evidence/source) :harness))))
                (is (= :passed (replay! (assoc-in saved (conj path :evidence/observed) :fail))))
                (let [api-index (first (keep-indexed (fn [i ev]
                                                      (when (= :check/refused (:evidence/check-id ev)) i))
                                                    rows))
                      api [:receipt/observations api-index]]
                  (is (= :incomplete
                         (replay! (-> saved
                                      (assoc-in (conj api :evidence/request) "swapped")
                                      (assoc-in (into api [:evidence/value :api/request :request/correlation])
                                                "swapped"))))))
                (is (= 1 (count @calls)))))))))))
