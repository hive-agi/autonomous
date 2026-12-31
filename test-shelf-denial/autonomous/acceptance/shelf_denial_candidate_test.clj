(ns autonomous.acceptance.shelf-denial-candidate-test
  (:require [autonomous.acceptance.artifact :as artifact]
            [autonomous.acceptance.denial-fixture :as db]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.plan-artifact-test :as authz]
            [autonomous.acceptance.plan-route-test :as routes]
            [autonomous.acceptance.shelf-fixture :as fixture]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [autonomous.openapi.doc :as doc]
            [autonomous.openapi.load :as load]
            [clojure.test :refer [deftest is]]
            [hive-test.evidence :as evidence]))

(def backend-pin
  {:artifact/name "catalog-denial.yaml"
   :artifact/sha256 "0175197a32c1a737bd91b3739d8566147f0b5c9494becc1ebb3b9e8706e9af52"})

(def ^:private record-id "0b5e11f0-0000-4000-8000-000000000001")
(def ^:private case-id :case/volunteer-denied-update)
(def ^:private path (str "/api/catalog/shelves/" record-id))

(defn candidate-bundle []
  (let [path "test/fixtures/acceptance/catalog-denial.yaml"
        digest (artifact/sha256 path)]
    (when-not (= (:artifact/sha256 backend-pin) digest)
      (throw (ex-info "catalog-denial.yaml is not the pinned document"
                      {:want (:artifact/sha256 backend-pin) :got digest})))
    (let [result (load/load-bundle path)]
      (or (:ok result) (throw (ex-info "Could not load the pinned document" result))))))

(defn candidate-workflow [bundle origin]
  (answer/bind
   (authz/read-authz)
   (fn [authority]
     (answer/ok
      (-> (fixture/native-direct-denial-workflow
           origin {:id record-id :name "Forbidden change"})
          (assoc-in [:workflow/contract :contract/http] backend-pin)
          (update :workflow/context assoc
                  :authority authority
                  :route (routes/route-inventory bundle)))))))

(defn compile-candidate [bundle origin]
  (let [result (answer/bind (candidate-workflow bundle origin) plan/generate)]
    (or (:ok result) (throw (ex-info "Could not compile the denial declaration" result)))))

(deftest the-denial-document-declares-an-authenticated-capability-denial
  (let [bundle (candidate-bundle)
        root (doc/root-doc bundle)
        response (doc/resolve-node bundle (:root bundle)
                                   (get-in root ["paths" "/shelves/{id}" "put" "responses" "403"]))
        schema (get-in response ["content" "application/json" "schema"])
        origin "http://127.0.0.1:18493"
        plan (compile-candidate bundle origin)
        [op] (get-in plan [:plan/cases 0 :case/steps])
        checked (receipt/checks-of plan case-id)
        [route db] (:ok checked)]
    (is (= #{"error" "reason"} (set (get schema "required"))))
    (is (= #{"capability-denied" "scope-denied" "scope-claim-missing"}
           (set (get-in schema ["properties" "reason" "enum"]))))
    (is (= backend-pin (get-in plan [:workflow/contract :contract/http])))
    (is (= :cap/service (:op/capability op)))
    (is (= {:authority/persona :volunteer :authority/capability :perm/WRITE_CATALOG
            :authority/expect :denied}
           (:op/authority op)))
    (is (= "application/json" (get-in op [:op/route-authority :route/statuses 403 :status/media])))
    (is (answer/ok? checked) (pr-str checked))
    (is (= #{:api} (:check/sources route)))
    (is (= {:expect/status 403 :expect/refusal "capability-denied"} (:check/declared route)))
    (is (= #{:db} (:check/sources db)))
    (is (= {:readback/request {:request/method :put :request/origin origin :request/path path}
            :readback/record-id record-id :readback/record-source :before-action}
           (:check/readback db)))))

(deftest a-compiled-case-joins-the-http-refusal-to-postgresql
  (let [bundle (candidate-bundle)]
    (db/with-postgres
      (fn [container]
        (db/prepare-protected-record! container record-id)
        (doseq [[run-id refusal emit-effect? expected]
                [["denial-unchanged" "capability-denied" false :passed]
                 ["denial-with-effect" "capability-denied" true :failed]
                 ["denial-wrong-reason" "scope-denied" false :failed]]]
          (let [{:keys [result plan writes timeline]}
                (db/run-direct-denial!
                 container {:path path :record-id record-id :case-id case-id :run-id run-id
                            :actor "volunteer" :refusal refusal :emit-effect? emit-effect?
                            :plan-for-origin #(compile-candidate bundle %)})
                saved (:ok result)
                [api db] (:receipt/observations saved)
                raw (get-in api [:evidence/value :api/request])
                readback (:evidence/value db)
                replay (receipt/replay {:diagnosis evidence/diagnose} saved
                                       {:run/id run-id :pin (receipt/pin plan)})
                matching-reason? (= "capability-denied" refusal)]
            (is (= expected (:receipt/verdict saved)) (pr-str result))
            (is (= ["PUT"] writes))
            (is (= [:put path 403 refusal run-id]
                   ((juxt :request/method :request/path :request/status
                          :response/refusal :request/correlation) raw)))
            (is (= record-id (get-in readback [:readback/before :readback/record :record/id])))
            (is (= (if matching-reason? [:before :dispatch :after] [:before :dispatch])
                   timeline))
            (when matching-reason?
              (is (= record-id (get-in readback [:readback/record :record/id])))
              (is (= (if emit-effect? 1 0)
                     (get-in readback [:readback/record :record/value :effect-count]))))
            (is (= expected (get-in replay [:ok :replay/verdict])))))))))
