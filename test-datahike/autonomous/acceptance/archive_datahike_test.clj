(ns autonomous.acceptance.archive-datahike-test
  (:require [autonomous.acceptance.archive :as archive]
            [autonomous.acceptance.denial-fixture :as db]
            [autonomous.acceptance.denial-readback-test :as denial]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [hive.acceptance-replay-preview.addon :as preview]
            [hive-addon.mount.port :as mount]
            [hive-addon.protocol :as addon]
            [hive-datahike.evidence.store :as datahike]
            [hive-test.evidence :as evidence]
            [hive-test.evidence.port :as port])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- with-store [options use!]
  (let [store (datahike/create-store options)]
    (try
      (use! store)
      (finally
        (datahike/close! store)))))

(defn- archive-port [store]
  {:lock store
   :query (partial port/-query store)
   :store-facts! (partial port/-store-facts! store)})

(def ^:private payload-query
  '{:find [?payload]
    :in [?run ?check]
    :where [[?row :fact/run ?run]
            [?row :fact/kind :evidence]
            [?row :evidence/check-id ?check]
            [?row :evidence/source :db]
            [?row :evidence/value ?payload]]})

(defn- sealed-run [run-id after]
  (denial/denial-example
   (cond-> {:diagnosis evidence/diagnose :run-id run-id}
     after (assoc :state-after after))))

(defn- verify-preview-replay [plan archive run-id expected]
  (let [host (mount/atom-mount-host)
        reads (atom [])
        instance (preview/make-addon
                  {:diagnosis evidence/diagnose
                   :read-receipt (fn [id]
                                   (swap! reads conj id)
                                   (archive/fetch archive id))})
        id (addon/addon-id instance)]
    (mount/register! host instance)
    (try
      (is (true? (:success? (mount/init! host id {}))))
      (let [handler (:handler (first (addon/tools (mount/registered host id))))
            request {"command" "replay" "plan" plan "run_id" run-id}
            invoke (fn [params]
                     (-> (handler params) :content first :text wire/read-edn))
            replay (invoke request)]
        (is (= expected (get-in replay [:ok :replay/verdict])) (pr-str replay))
        (is (= [run-id] @reads))
        (is (= :pin-mismatch
               (answer/outcome
                (invoke (assoc-in request ["plan" :workflow/version] "foreign")))))
        (is (= :archive/missing
               (answer/outcome (invoke (assoc request "run_id" "foreign-run")))))
        (is (zero? @(-> instance :state deref :calls))))
      (finally
        (mount/shutdown! host id)
        (mount/unregister! host id)))))

(deftest a-reopened-native-receipt-retains-its-indexed-witnesses
  (let [root (doto (io/file "target/datahike-archive-test") .mkdirs)
        dir (.toFile (Files/createTempDirectory (.toPath root) "archive-"
                                                (make-array FileAttribute 0)))
        opts {:backend :file
              :db-path (.getAbsolutePath (io/file dir "db"))
              :store-name (str (random-uuid))}
        passed (sealed-run "archive-pass" nil)
        failed (sealed-run "archive-fail" {:record/id "group-1" :record/version 5
                                           :record/value {:name "modified" :effects [:written]}})
        runs (mapv (comp :ok :result) [passed failed])]
    (try
      (is (= [:passed :failed] (mapv :receipt/verdict runs)))
      (with-store
        opts
        (fn [store]
          (let [archive (archive-port store)]
            (doseq [saved runs]
              (is (= saved (:ok (archive/save! archive saved))))
              (is (= saved (:ok (archive/save! archive saved)))))
            (is (= :archive/run-conflict
                   (answer/outcome (archive/save! archive
                                                  (assoc (first runs) :receipt/verdict :failed)))))
            (is (= :archive/missing (answer/outcome (archive/fetch archive "foreign-run")))))))
      (with-store
        opts
        (fn [store]
          (let [archive (archive-port store)]
            (doseq [[{plan :plan timelines :timeline} saved] (map vector [passed failed] runs)]
              (let [run-id (:receipt/run saved)
                    restored (:ok (archive/fetch archive run-id))
                    db (some #(when (= :db (:evidence/source %)) %) (:receipt/observations saved))
                    value (:evidence/value db)
                    replay (receipt/replay {:diagnosis evidence/diagnose} restored
                                           {:run/id run-id :pin (receipt/pin plan)})]
                (is (= saved restored))
                (is (= 5 (count (port/-facts-of store run-id))))
                (is (= #{[value]} (port/-query store payload-query [run-id :check/unchanged])))
                (is (= :before (get-in value [:readback/before :readback/identity :readback/phase])))
                (is (= :after (get-in value [:readback/identity :readback/phase])))
                (is (= 4 (get-in value [:readback/before :readback/record :record/version])))
                (is (= (if (= "archive-pass" run-id) 4 5)
                       (get-in value [:readback/record :record/version])))
                (is (= (:receipt/verdict saved) (get-in replay [:ok :replay/verdict])))
                (is (true? (get-in replay [:ok :replay/agrees?])))
                (verify-preview-replay plan archive run-id (:receipt/verdict saved))
                (is (= [:before :dispatch :after] @timelines))))
            (is (empty? (port/-query store payload-query ["foreign-run" :check/unchanged]))))))
      (finally
        (doseq [f (reverse (file-seq dir))]
          (io/delete-file f true))))))

(deftest archive-refuses-a-write-the-store-did-not-commit
  (let [saved (:ok (:result (sealed-run "uncommitted" nil)))
        archive {:lock (Object.)
                 :query (constantly #{})
                 :store-facts! (constantly nil)}]
    (is (= :archive/write-failed (answer/outcome (archive/save! archive saved))))))

(defn- with-preview-tool [options use!]
  (let [host (mount/atom-mount-host)
        instance (preview/make-addon (assoc options :diagnosis evidence/diagnose))
        id (addon/addon-id instance)]
    (mount/register! host instance)
    (try
      (is (true? (:success? (mount/init! host id {}))))
      (let [handler (:handler (first (addon/tools (mount/registered host id))))]
        (use! (fn [params]
                (-> (handler params) :content first :text wire/read-edn))))
      (finally
        (mount/shutdown! host id)
        (mount/unregister! host id)))))

(defn- target-denial [container archive run-id emit-effect?]
  (db/run-direct-denial!
   container
   {:path "/api/groups/group-1"
    :record-id "group-1"
    :case-id :case/denial
    :run-id run-id
    :refusal "capability-denied"
    :emit-effect? emit-effect?
    :plan-for-origin denial/fixture-plan
    :execute
    (fn [port request]
      (with-preview-tool
        {:receipt-archive archive
         :targets {"durable-denial" {:plan (:plan request)
                                    :case (:run/case request)
                                    :port port}}}
        (fn [invoke]
          (invoke {"command" "receipt" "target" "durable-denial" "run_id" run-id}))))}))

(deftest a-file-backed-log-receipt-replays-by-run-id
  (let [root (doto (io/file "target/datahike-archive-test") .mkdirs)
        dir (.toFile (Files/createTempDirectory (.toPath root) "log-"
                                                (make-array FileAttribute 0)))
        opts {:backend :file :db-path (.getAbsolutePath (io/file dir "db"))
              :store-name (str (random-uuid))}
        run-id "archived-log"
        request-id "archived-log-request"
        observed (atom nil)
        log-check :check/log
        plan-for (fn [origin]
                   (update-in (denial/fixture-plan origin) [:plan/cases 0 :case/checks] conj
                              {:check/id log-check :check/step :step/update
                               :check/obligation :log-observed :check/expect {:expect/log true}
                               :check/log {:log/service "catalog"
                                           :log/request {:request/method :put :request/origin origin
                                                         :request/path "/api/groups/group-1"}}}))
        log-probe (fn [_]
                    [{:log/run (:run/id @observed) :log/request (:request/id @observed)
                      :log/case ":case/denial" :log/check log-check
                      :log/operation :catalog/update :log/revision "catalog-1"
                      :log/service "catalog"}])]
    (try
      (let [{:keys [result plan writes timeline]}
            (db/with-postgres
              (fn [container]
                (db/prepare-protected-record! container "group-1")
                (with-store
                  opts
                  (fn [store]
                    (db/run-direct-denial!
                     container
                     {:path "/api/groups/group-1" :record-id "group-1" :case-id :case/denial
                      :run-id run-id :request-id request-id :refusal "capability-denied"
                      :plan-for-origin plan-for :record-http! #(reset! observed %)
                      :execute (fn [port request]
                                 (with-preview-tool
                                   {:receipt-archive (archive-port store)
                                    :targets {"durable-log" {:plan (:plan request) :case (:run/case request)
                                                             :port (assoc port :log log-probe)}}}
                                   (fn [invoke]
                                     (invoke {"command" "receipt" "target" "durable-log" "run_id" run-id}))))})))))
            saved (get-in result [:ok :preview/receipt])]
        (is (= ["PUT"] writes))
        (is (= [:before :dispatch :after] timeline))
        (is (= :passed (:receipt/verdict saved)))
        (is (= {:status :saved} (get-in result [:ok :preview/archive])))
        (with-store
          opts
          (fn [store]
            (let [archive (archive-port store)
                  fact (some #(when (= log-check (:evidence/check-id %)) %)
                             (filter :evidence/source (port/-facts-of store run-id)))]
              (is (= saved (:ok (archive/fetch archive run-id))))
              (is (= :log (:evidence/source fact)))
              (is (= request-id (get-in fact [:evidence/value 0 :log/request])))
              (verify-preview-replay plan archive run-id :passed)))))
      (finally
        (doseq [f (reverse (file-seq dir))]
          (io/delete-file f true))))))

(defn- archive-fault [{:keys [query store-facts!] :as archive} fault]
  (let [miss-read? (atom false)]
    (assoc archive
           :query
           (fn [query-form inputs]
             (if (compare-and-set! miss-read? true false)
               (throw (ex-info "fixture could not confirm the published row" {}))
               (query query-form inputs)))
           :store-facts!
           (fn [run-id facts]
             (if (some :receipt/body facts)
               (case fault
                 :before-commit (throw (ex-info "fixture lost write before commit" {}))
                 :ack-lost (do (store-facts! run-id facts)
                               (throw (ex-info "fixture lost write acknowledgment" {})))
                 :read-lost (do (store-facts! run-id facts)
                                (reset! miss-read? true)))
               (store-facts! run-id facts))))))

(defn- db-witness [saved]
  (some #(when (= :db (:evidence/source %)) (:evidence/value %))
        (:receipt/observations saved)))

(deftest mounted-target-claims-survive-a-store-reopen
  (let [root (doto (io/file "target/datahike-archive-test") .mkdirs)
        dir (.toFile (Files/createTempDirectory (.toPath root) "target-"
                                                (make-array FileAttribute 0)))
        opts {:backend :file
              :db-path (.getAbsolutePath (io/file dir "db"))
              :store-name (str (random-uuid))}]
    (try
      (db/with-postgres
        (fn [container]
          (db/prepare-protected-record! container "group-1")
          (let [[passed failed unconfirmed]
                (with-store
                  opts
                  (fn [store]
                    (let [archive (archive-port store)
                          passed (target-denial container (archive-fault archive :ack-lost)
                                                "durable-pass" false)
                          failed (target-denial container (archive-fault archive :before-commit)
                                                "durable-fail" true)
                          unconfirmed (target-denial container (archive-fault archive :read-lost)
                                                     "durable-unconfirmed" false)
                          missing (target-denial container
                                                 (assoc archive :store-facts! (constantly nil))
                                                 "unconfirmed-claim" false)]
                      (is (= :archive/write-failed (answer/outcome (:result missing))))
                      (is (= [] (:writes missing) (:timeline missing)))
                      (is (= :archive/missing
                             (answer/outcome (archive/fetch archive "unconfirmed-claim"))))
                      [passed failed unconfirmed])))
                passed-receipt (get-in passed [:result :ok :preview/receipt])
                failed-receipt (get-in failed [:result :ok :preview/receipt])
                unconfirmed-receipt (get-in unconfirmed [:result :ok :preview/receipt])]
            (is (= {:status :saved} (get-in passed [:result :ok :preview/archive])))
            (is (= :passed (:receipt/verdict passed-receipt)))
            (is (= {:status :incomplete :outcome :archive/write-failed}
                   (get-in failed [:result :ok :preview/archive])))
            (is (= :failed (:receipt/verdict failed-receipt)))
            (is (= {:status :incomplete :outcome :archive/write-failed}
                   (get-in unconfirmed [:result :ok :preview/archive])))
            (is (= :passed (:receipt/verdict unconfirmed-receipt)))
            (let [witness (db-witness failed-receipt)]
              (is (= 0 (get-in witness [:readback/before :readback/record
                                        :record/value :effect-count])))
              (is (= 1 (get-in witness [:readback/record :record/value :effect-count]))))
            (doseq [result [passed failed unconfirmed]]
              (is (= ["PUT"] (:writes result)))
              (is (= [:before :dispatch :after] (:timeline result))))
            (with-store
              opts
              (fn [store]
                (let [archive (archive-port store)]
                  (is (= passed-receipt (:ok (archive/fetch archive "durable-pass"))))
                  (is (= unconfirmed-receipt
                         (:ok (archive/fetch archive "durable-unconfirmed"))))
                  (is (= :archive/run-incomplete
                         (answer/outcome (archive/fetch archive "durable-fail"))))
                  (let [db-value (db-witness passed-receipt)]
                    (is (some? db-value))
                    (is (= #{[db-value]}
                           (port/-query store payload-query ["durable-pass" :check/unchanged])))
                    (is (empty? (port/-query store payload-query ["durable-fail" :check/unchanged]))))
                  (with-preview-tool
                    {:receipt-archive archive}
                    (fn [invoke]
                      (doseq [[run-id result] [["durable-pass" passed]
                                               ["durable-unconfirmed" unconfirmed]]]
                        (let [replay (invoke {"command" "replay" "plan" (:plan result)
                                              "run_id" run-id})]
                          (is (= :passed (get-in replay [:ok :replay/verdict])))
                          (is (true? (get-in replay [:ok :replay/agrees?])))))
                      (is (= :archive/run-incomplete
                             (answer/outcome
                              (invoke {"command" "replay" "plan" (:plan failed)
                                       "run_id" "durable-fail"}))))))
                  (doseq [run-id ["durable-pass" "durable-fail" "durable-unconfirmed"]]
                    (let [retry (target-denial container archive run-id true)]
                      (is (= :archive/run-id-used (answer/outcome (:result retry))))
                      (is (= [] (:writes retry) (:timeline retry)))))))))))
      (finally
        (doseq [f (reverse (file-seq dir))]
          (io/delete-file f true))))))

(deftest a-shared-archive-port-reserves-one-owner
  (with-store
    {:backend :mem :store-name (str (random-uuid))}
    (fn [store]
      (let [archive (archive-port store)
            run-id "claim-race"
            {:keys [plan result]} (sealed-run run-id nil)
            request {:plan plan :run/id run-id :run/case :case/denial}
            saved (:ok result)
            go (promise)
            contenders (mapv (fn [_] (future @go (archive/reserve! archive request))) (range 2))
            _ (deliver go true)
            answers (mapv deref contenders)
            winner (some :ok answers)]
        (is (= 1 (count (filter :ok answers))))
        (is (= [:archive/run-id-used] (keep answer/outcome (remove :ok answers))))
        (is (= :archive/claim-mismatch (answer/outcome (archive/save! archive saved))))
        (is (= :archive/claim-mismatch
               (answer/outcome (archive/save! archive (assoc winner :receipt/claim (str (random-uuid)))
                                               saved))))
        (is (= saved (:ok (archive/save! archive winner saved))))
        (is (= saved (:ok (archive/save! archive winner saved))))))))
