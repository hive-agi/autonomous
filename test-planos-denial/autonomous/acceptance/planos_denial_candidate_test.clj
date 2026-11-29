(ns autonomous.acceptance.planos-denial-candidate-test
  (:require [autonomous.acceptance.artifact :as artifact]
            [autonomous.acceptance.denial-fixture :as db]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.plan-artifact-test :as authz]
            [autonomous.acceptance.plan-route-test :as routes]
            [autonomous.acceptance.planos-fixture :as fixture]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [autonomous.openapi.doc :as doc]
            [autonomous.openapi.load :as load]
            [clojure.test :refer [deftest is]]
            [hive-test.evidence :as evidence]))

(def ^:private backend-pin
  {:artifact/commit "cd5eb3047030fca32eef5f7d8d1e81f60270161f"
   :artifact/patch-sha256 "41b45c1e3cdca49618eeeca78d879a42939a5e36c26ed1fbec5fbc9d2f089afc"
   :artifact/sha256 "6fbf8b9f963aeda2aa7c69c02fe52b59cfceaa0aa85b45fb34c908fa4b6d2434"})

(def ^:private record-id "197ccb26-8598-480e-956d-2eac004db994")
(def ^:private case-id :case/agentes-denied-update)
(def ^:private path (str "/api/reference/groups/" record-id))

(defn candidate-bundle []
  (let [path (System/getenv "PLANOS_DENIAL_OPENAPI_YAML")
        digest (when path (artifact/sha256 path))]
    (when-not (= (:artifact/sha256 backend-pin) digest)
      (throw (ex-info "PLANOS_DENIAL_OPENAPI_YAML must name the pinned patched backend bundle"
                      {:want (:artifact/sha256 backend-pin) :got digest})))
    (let [result (load/load-bundle path)]
      (or (:ok result) (throw (ex-info "Could not load the patched backend bundle" result))))))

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

(deftest the-patched-contract-declares-an-authenticated-capability-denial
  (let [bundle (candidate-bundle)
        root (doc/root-doc bundle)
        response (doc/resolve-node bundle (:root bundle)
                                   (get-in root ["paths" "/groups/{id}" "put" "responses" "403"]))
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
    (is (= {:authority/persona :agentes :authority/capability :perm/WRITE_REFERENCE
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
                            :actor "agentes" :refusal refusal :emit-effect? emit-effect?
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
