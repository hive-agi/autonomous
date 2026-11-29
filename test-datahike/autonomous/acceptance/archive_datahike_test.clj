(ns autonomous.acceptance.archive-datahike-test
  (:require [autonomous.acceptance.archive :as archive]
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

(defn- verify-preview-replay [plan restored expected]
  (let [host (mount/atom-mount-host)
        instance (preview/make-addon {:diagnosis evidence/diagnose})
        id (addon/addon-id instance)]
    (mount/register! host instance)
    (try
      (is (true? (:success? (mount/init! host id {}))))
      (let [handler (:handler (first (addon/tools (mount/registered host id))))
            result (handler {"command" "replay" "plan" plan
                             "run_id" (:receipt/run restored) "receipt" restored})
            replay (-> result :content first :text wire/read-edn)]
        (is (not (:isError result)) (pr-str result))
        (is (= expected (get-in replay [:ok :replay/verdict])))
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
                (verify-preview-replay plan restored (:receipt/verdict saved))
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
