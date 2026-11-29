(ns autonomous.acceptance.readback-test
  (:require [autonomous.acceptance.plan :as compiler]
            [autonomous.acceptance.planos-fixture :as planos]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.acceptance.receipt-test :refer [reference-diagnosis]]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.test :refer [deftest is testing]]))

(def ^:private request
  {:request/method :put :request/origin "https://fixture.invalid"
   :request/path "/api/groups/group-1" :request/correlation 0 :request/status 200})
(def ^:private route (select-keys request [:request/method :request/origin :request/path]))
(def ^:private step-id :case/catalog.save)
(def ^:private db-check :case/catalog.save.readback-independent)

(def ^:private plan
  {:workflow/id :workflow/catalog :workflow/version "1"
   :workflow/contract {:contract/version "catalog-1"}
   :plan/cases
   [{:case/id :case/catalog
     :case/steps [{:step/id step-id :op/id :op/save :op/case :case/catalog
                   :op/route {:route/method :put :route/path "/api/groups/group-1"}
                   :op/capability :cap/browser}]
     :case/checks [{:check/id :case/catalog.save.route-answered :check/step step-id
                    :check/obligation :route-answered :check/expect {:expect/status 200}}
                   {:check/id db-check :check/step step-id
                    :check/obligation :readback-independent
                    :check/readback {:readback/request route
                                     :readback/record-id "group-1"
                                     :readback/version 2}
                    :check/expect {:expect/present true
                                   :expect/value {:name "after"}}}]}]})

(def ^:private record-after
  {:record/id "group-1" :record/version 2 :record/value {:name "after"}})

(defn- observe-route [request]
  {:observed/source :browser :observed/obligation :route-answered
   :observed/request (:request/correlation request)
   :observed/value (cond-> {:browser/request request
                            :browser/capture (or (:capture request) {:matching 1 :dropped 0})}
                     (:request/status request)
                     (assoc :expect/status (:request/status request)))})

(defn- execute
  [{:keys [requests result workflow]
    :or {requests [request] workflow plan
         result (fn [identity] {:readback/identity identity :readback/record record-after})}}]
  (let [calls (atom [])
        dispatched (atom [])
        adapter {:adapter/id :browser/test :adapter/capability :cap/browser
                 :adapter/observe (fn [_ ctx]
                                    (swap! dispatched conj (:step/checked ctx))
                                    (answer/ok (mapv observe-route requests)))}
        result (receipt/run {:diagnosis reference-diagnosis :adapters [adapter]
                             :readback (when result
                                         (fn [identity]
                                           (swap! calls conj identity)
                                           (result identity)))}
                            {:plan workflow :run/id "r-1" :run/case :case/catalog})]
    {:answer result :calls calls :dispatched dispatched}))

(defn- replay [saved]
  (receipt/replay {:diagnosis reference-diagnosis}
                  (wire/read-edn (wire/print-edn saved)) {}))

(deftest workflow-compilation-preserves-browser-and-readback-declarations
  (let [target (-> (get-in plan [:plan/cases 0 :case/checks 1 :check/readback])
                   (assoc-in [:readback/request :request/method] :post)
                   (assoc-in [:readback/request :request/path] "/api/reference/groups"))
        declared {:expect/present true :expect/value {:name "after"}}
        workflow (-> planos/writer-workflow
                     (assoc-in [:workflow/cases 0 :case/steps 0 :step/capability] :cap/browser)
                     (assoc-in [:workflow/cases 0 :case/expects :readback-independent] declared)
                     (update-in [:workflow/cases 0 :case/steps 0 :checks]
                                conj (assoc (planos/check :create :readback-independent)
                                            :check/readback target)))
        result (compiler/generate workflow)
        compiled (:ok result)
        joined (-> (receipt/checks-of compiled :case/escritorio-write) :ok second)]
    (is (= :cap/browser (get-in compiled [:plan/cases 0 :case/steps 0 :op/capability]))
        (pr-str result))
    (is (= target (:check/readback joined)))
    (is (= #{:db} (:check/sources joined)))
    (is (= declared (:check/declared joined)))))

(deftest browser-response-and-database-join-in-run-and-replay
  (let [{:keys [answer calls dispatched]} (execute {})
        saved (:ok answer)
        [browser db] (:receipt/observations saved)]
    (is (= :passed (:receipt/verdict saved)) (pr-str answer))
    (is (= [#{:route-answered}] @dispatched))
    (is (= [{:run/id "r-1" :step/id step-id :op/id :op/save
             :contract/version "catalog-1" :request/id 0 :record/id "group-1"}] @calls))
    (is (= [:browser :db] (mapv :evidence/source [browser db])))
    (is (= [:readback 0 db-check]
           ((juxt :evidence/provenance :evidence/request :evidence/check-id) db)))
    (is (= :passed (get-in (replay saved) [:ok :replay/verdict])))
    (is (= 1 (count @calls)))
    (let [stale (assoc-in saved [:receipt/observations 1 :evidence/value
                                 :readback/record :record/version] 1)]
      (is (= :incomplete (get-in (replay stale) [:ok :replay/verdict]))))
    (is (= :malformed-receipt (answer/outcome (replay (update saved :receipt/checks pop)))))))

(deftest foreign-and-stale-observations-are-incomplete-and-content-mismatches-fail
  (doseq [[field value] [[:run/id "other"] [:step/id :case/catalog.other]
                         [:op/id :op/other] [:contract/version "old"]
                         [:request/id 8] [:record/id "group-2"]]]
    (testing (str "foreign " field)
      (let [result (fn [lookup] {:readback/identity (assoc lookup field value)
                                 :readback/record record-after})
            saved (get-in (execute {:result result}) [:answer :ok])]
        (is (= :incomplete (:receipt/verdict saved)))
        (is (= :incomplete (get-in (replay saved) [:ok :replay/verdict]))))))
  (doseq [[record expected] [[(assoc record-after :record/id "group-2") :incomplete]
                             [(assoc record-after :record/version 1) :incomplete]
                             [(dissoc record-after :record/version) :incomplete]
                             [(assoc record-after :record/value {:name "before"}) :failed]
                             [nil :failed]]]
    (let [result (fn [lookup] {:readback/identity lookup :readback/record record})
          saved (get-in (execute {:result result}) [:answer :ok])]
      (is (= expected (:receipt/verdict saved)) (pr-str record))
      (is (= expected (get-in (replay saved) [:ok :replay/verdict]))))))

(deftest the-creation-response-binds-the-generated-record-for-run-and-replay
  (let [workflow (assoc-in plan [:plan/cases 0 :case/checks 1 :check/readback]
                           {:readback/request route :readback/record-source :browser-response})
        record {:record/id "197ccb26-8598-480e-956d-2eac004db994"
                :record/version "2026-11-29T12:00:00.123456Z"}
        read! (fn [lookup] {:readback/identity lookup
                            :readback/record (assoc record :record/value {:name "after"})})
        observed (assoc request :response/record record)
        {:keys [answer calls]} (execute {:workflow workflow :requests [observed] :result read!})
        saved (:ok answer)]
    (is (= :passed (:receipt/verdict saved)) (pr-str answer))
    (is (= [(:record/id record)] (mapv :record/id @calls)))
    (is (not (contains? (first @calls) :record/version)))
    (is (= :passed (get-in (replay saved) [:ok :replay/verdict])))
    (testing "replay rejects a substituted response timestamp or missing record"
      (let [path [:receipt/observations 0 :evidence/value :browser/request :response/record]]
        (is (= :incomplete (get-in (replay (assoc-in saved path nil)) [:ok :replay/verdict])))
        (is (= :incomplete
               (get-in (replay (assoc-in saved (conj path :record/version)
                                         "2026-11-29T12:00:00.123457Z"))
                       [:ok :replay/verdict])))))
    (testing "a successful status without a valid resource identity cannot trigger a read"
      (doseq [data [nil (assoc record :record/id "arbitrary input")]]
        (let [{:keys [answer calls]}
              (execute {:workflow workflow :requests [(assoc request :response/record data)]
                        :result read!})]
          (is (= :incomplete (get-in answer [:ok :receipt/verdict])))
          (is (empty? @calls)))))))

(deftest an-update-response-must-name-the-declared-record
  (let [id "197ccb26-8598-480e-956d-2eac004db994"
        other-id "831452c3-3d30-4944-b23f-4333dd31c989"
        path (str "/api/groups/" id)
        addressed (assoc request :request/path path)
        workflow (-> plan
                     (assoc-in [:plan/cases 0 :case/steps 0 :op/route :route/path] path)
                     (assoc-in [:plan/cases 0 :case/checks 1 :check/readback]
                               {:readback/request (assoc route :request/path path)
                                :readback/record-source :browser-response
                                :readback/record-id id}))
        record {:record/id id :record/version "2026-11-29T12:00:00.123456Z"}
        read! (fn [lookup]
                {:readback/identity lookup
                 :readback/record (assoc record :record/id (:record/id lookup)
                                                :record/value {:name "after"})})
        run (fn [response-id]
              (execute {:workflow workflow
                        :requests [(assoc addressed :response/record
                                          (assoc record :record/id response-id))]
                        :result read!}))
        matching (run id)
        foreign (run other-id)
        saved (get-in matching [:answer :ok])]
    (is (= :passed (:receipt/verdict saved)))
    (is (= [id] (mapv :record/id @(:calls matching))))
    (is (= :passed (get-in (replay saved) [:ok :replay/verdict])))
    (is (= :incomplete (get-in foreign [:answer :ok :receipt/verdict])))
    (is (empty? @(:calls foreign)))
    (let [substituted (-> saved
                          (assoc-in [:receipt/observations 0 :evidence/value :browser/request
                                     :response/record :record/id] other-id)
                          (assoc-in [:receipt/observations 1 :evidence/value :readback/identity
                                     :record/id] other-id)
                          (assoc-in [:receipt/observations 1 :evidence/value :readback/record
                                     :record/id] other-id))]
      (is (= :incomplete (get-in (replay substituted) [:ok :replay/verdict]))))))

(deftest a-declared-postgresql-precision-joins-the-measured-microsecond
  (let [target {:readback/request route :readback/record-source :browser-response}
        record {:record/id "197ccb26-8598-480e-956d-2eac004db994"
                :record/version "2026-11-29T12:00:00.123456789Z"}
        observe (fn [precision version]
                  (let [workflow (assoc-in plan [:plan/cases 0 :case/checks 1 :check/readback]
                                          (cond-> target precision
                                            (assoc :readback/version-precision precision)))
                        result (fn [lookup]
                                 {:readback/identity lookup
                                  :readback/record (assoc record :record/version version
                                                                 :record/value {:name "after"})})]
                    (get-in (execute {:workflow workflow
                                      :requests [(assoc request :response/record record)]
                                      :result result})
                            [:answer :ok])))]
    (is (= :incomplete (:receipt/verdict (observe nil "2026-11-29T12:00:00.123456Z"))))
    (let [saved (observe :microseconds "2026-11-29T12:00:00.123456Z")]
      (is (= :passed (:receipt/verdict saved)))
      (is (= (:record/version record)
             (get-in saved [:receipt/observations 0 :evidence/value
                            :browser/request :response/record :record/version])))
      (is (= :passed (get-in (replay saved) [:ok :replay/verdict]))))
    (doseq [different ["2026-11-29T12:00:00.123457Z" "2026-11-29T12:00:00.123456789Z"]]
      (is (= :incomplete (:receipt/verdict (observe :microseconds different))) different))))

(deftest a-readback-target-that-disagrees-with-the-resolved-route-is-refused-before-dispatch
  (let [workflow (assoc-in plan [:plan/cases 0 :case/checks 1 :check/readback
                                 :readback/request :request/path] "/api/groups/other")
        {:keys [answer dispatched calls]} (execute {:workflow workflow})]
    (is (= :invalid-readback-check (answer/outcome answer)))
    (is (empty? @dispatched))
    (is (empty? @calls))))

(deftest the-database-is-queried-only-after-one-matching-browser-response
  (doseq [requests [[(dissoc request :request/status)]
                    [(dissoc request :request/correlation)]
                    [(assoc request :request/path "/api/groups/other")]
                    [(assoc request :request/origin "https://other.invalid")]
                    [(assoc request :capture {:matching 2 :dropped 0})]
                    [(assoc request :capture {:matching 1 :dropped 1})]
                    [request request] []]]
    (let [{:keys [answer calls]} (execute {:requests requests})]
      (is (= :incomplete (get-in answer [:ok :receipt/verdict])) (pr-str requests))
      (is (empty? @calls))))
  (is (= :incomplete (get-in (execute {:result nil}) [:answer :ok :receipt/verdict]))))
