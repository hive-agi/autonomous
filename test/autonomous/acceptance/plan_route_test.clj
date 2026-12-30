(ns autonomous.acceptance.plan-route-test
  "The REAL OpenAPI document, read as data, as the compiler's route authority.

   `autonomous.acceptance.plan-artifact-test` closes the DomainSpec half of the
   intake: which domain OPERATION exists. This namespace closes the HTTP half:
   which ROUTE serves it, over which method, answering which statuses. They are
   different documents that can disagree, and that disagreement is exactly what
   the previous slice could not see.

   JVM-only, like the artifact intake, because reading a file needs java.io.
   Everything else rides the bridge's own loader — `autonomous.openapi.load`
   and `autonomous.openapi.derive` are the SAME code that turns a spec into
   agent tools in production, so this test cannot pass against a YAML reader
   the bridge does not use.

   Two pins, both independently measured, both asserted:

     the document   sisf-reference.yaml (+ ./common.yaml), named by the
                    environment. SHA-256 checked before every test, so another
                    copy is a named refusal rather than a silent re-baseline.
     the served app sisf-reference cd5eb304 — cmd/server/main.go mounts
                    POST /groups inside the WRITE_REFERENCE gate, and
                    internal/presentation/catalog_groups_test.go proves the
                    201 and the body. The route DESCRIPTOR below records that
                    measurement; it is not a claim made here.

   Nothing in this file asserts that a handler agrees with the document's
   request or response BODY. No request was sent and no handler was run: body
   parity is a separate proof."
  (:require [autonomous.acceptance.artifact :as artifact]
            [autonomous.acceptance.binding :as binding]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.plan-artifact-test :as pinned]
            [autonomous.acceptance.planos-fixture :as fx]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.acceptance.route :as route]
            [autonomous.acceptance.wire :as wire]
            [autonomous.domain.answer :as answer]
            [autonomous.openapi.derive :as derive]
            [autonomous.openapi.doc :as doc]
            [autonomous.openapi.load :as load]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.java.io :as io]))

;; -----------------------------------------------------------------------------
;; Inputs: a path, never a baked-in production location

(def openapi-path
  "The OpenAPI document PLANOS_SISF_REFERENCE_YAML names, or nil. There is no
   default: the caller supplies the pinned copy."
  (System/getenv "PLANOS_SISF_REFERENCE_YAML"))

(def pins
  "Identity of the two files this test reads, measured with sha256sum.

   sisf-reference.yaml is the root document; common.yaml is the fragment its
   $refs reach (Forbidden -> ProblemDetail, GroupCreate's UUID primitive). Both
   move independently, so both are pinned."
  {:reference {:artifact/sha256 "5b2028e6fd2ebe0ab68df226088ae1a5d16a0f6001ea210444fbe7b2e7d72a75"
               :artifact/name   "sisf-reference.yaml"}
   :common    {:artifact/sha256 "0b16c29246551c9fbfc24c18a74a4a109408e826816ac8493a2200b2a2ab42ad"
               :artifact/name   "common.yaml"}})

(defn pinned-document
  "Ok of `path` when it and the fragment beside it digest to `pins`, else a
   refusal: :artifact/missing when no path was given, :artifact/drift when a
   file is absent or is another copy."
  [path]
  (if (str/blank? path)
    (answer/refusal :artifact/missing
                    "set PLANOS_SISF_REFERENCE_YAML to the pinned OpenAPI document")
    (let [sibling (str (io/file (.getParentFile (io/file path))
                                (:artifact/name (:common pins))))
          check   (fn [file pin] (artifact/verify file pin file (constantly nil)))]
      (answer/let-answer [_ (check path (:reference pins))
                          _ (check sibling (:common pins))]
        (answer/ok path)))))

(defn- with-pinned-document
  "Run test `f` on the pinned document only; without it the test fails with
   the refusal and `f` does not run."
  [f]
  (let [a (pinned-document openapi-path)]
    (if (answer/ok? a)
      (f)
      (is (answer/ok? a) (pr-str (:error a))))))

(use-fixtures :each with-pinned-document)

(def served-app-pin
  "Where the route descriptor below was measured. Recorded so a reader can tell
   a document change from a backend change — the previous slice recorded the
   same commit for the same reason."
  {:app/name    "sisf-reference"
   :app/commit  "cd5eb3047030fca32eef5f7d8d1e81f60270161f"
   :app/evidence ["cmd/server/main.go mounts r.Post(\"/groups\", handlers.CreateGroup())"
                  "  inside authzmw.RequireCapability(\"sisf-reference\",\"WRITE_REFERENCE\")"
                  "internal/presentation/catalog_groups_test.go asserts 201 + body"
                  "cmd/server/groups_routes_test.go asserts 401/403, not 405"]})

(def served-routes
  "The routes the service serves, as measured at `served-app-pin`. The paths are
   full templates because the app mounts them under /api/reference; the document
   declares them relative to its own server prefix, which `route/inventory`
   composes in."
  [{:route/method :get    :route/template "/api/reference/groups"
    :route/handler 'sisf-reference.internal.presentation/Handlers.ListGroups}
   {:route/method :get    :route/template "/api/reference/groups/{id}"
    :route/handler 'sisf-reference.internal.presentation/Handlers.GetGroup}
   {:route/method :post   :route/template "/api/reference/groups"
    :route/handler 'sisf-reference.internal.presentation/Handlers.CreateGroup}
   {:route/method :put    :route/template "/api/reference/groups/{id}"
    :route/handler 'sisf-reference.internal.presentation/Handlers.UpdateGroup}
   {:route/method :delete :route/template "/api/reference/groups/{id}"
    :route/handler 'sisf-reference.internal.presentation/Handlers.DeleteGroup}])

;; -----------------------------------------------------------------------------
;; Reading the document through the bridge

(def ^:private operations-by-id
  "The bridge's own operationId index. It is PRIVATE in
   autonomous.openapi.derive, so it is taken through its var rather than
   re-implemented here: a second index that could drift is the very thing this
   slice refuses to add."
  @#'derive/operations-by-id)

(defn- bundle
  "The loaded bundle, or a refusal. The loader follows ./common.yaml itself."
  []
  (load/load-bundle openapi-path))

(defn- resolved-ops
  "operationId -> operation entry with :op $ref-resolved against the ROOT
   document, so a status or a body reached through ./common.yaml is present
   rather than left as a $ref map."
  [b]
  (let [root (:root b)]
    (into {}
          (map (fn [[id e]] [id (update e :op #(doc/resolve-node b root %))]))
          (operations-by-id b))))

(defn route-inventory
  "Project the route authority from a loaded OpenAPI bundle."
  [b]
  (route/inventory (doc/root-doc b) (vals (resolved-ops b))))

(defn- inventory []
  (route-inventory (:ok (bundle))))

;; -----------------------------------------------------------------------------
;; Intake: the real files are the pinned ones

(deftest the-real-openapi-document-is-the-pinned-one
  (testing "the root document and the fragment its $refs reach digest to the pins"
    (is (= {:ok openapi-path} (pinned-document openapi-path))))
  (testing "no document, and another copy, are refusals by name"
    (is (= :artifact/missing (answer/outcome (pinned-document nil))))
    (let [other (java.io.File/createTempFile "openapi" ".yaml")]
      (try
        (spit other "openapi: 3.1.0\n")
        (let [a (pinned-document (str other))]
          (is (= :artifact/drift (answer/outcome a)))
          (is (= (:artifact/sha256 (:reference pins))
                 (get-in a [:error :data :artifact/sha256 :want]))))
        (finally (.delete other))))))

(deftest the-real-document-loads-and-declares-the-group-routes
  (let [a (bundle)]
    (is (answer/ok? a) (str "intake refused: " (pr-str (:error a))))
    (when (answer/ok? a)
      (let [b (:ok a)]
        (testing "the loader followed ./common.yaml from the root document"
          (is (= #{"sisf-reference.yaml" "common.yaml"} (set (keys (:docs b))))))
        (testing "the operationIds this slice cares about are declared"
          (let [ids (set (keys (resolved-ops b)))]
            (is (contains? ids "createGroup"))
            (is (contains? ids "listGroups"))
            (is (contains? ids "getGroup"))))))))

;; -----------------------------------------------------------------------------
;; The authority, projected: createGroup is POST /api/reference/groups, 201 + 403

(deftest create-group-is-post-groups-with-201-and-403
  (let [inv (inventory)]
    (testing "the authority records the document's own identity"
      (is (= "SISF Reference Service API" (:route/title inv)))
      (is (= "1.0.0" (:route/version inv)))
      (is (= :openapi/v3.1 (:route/format inv))))
    (testing "the server base path is composed in, not assumed"
      (is (= "/api/reference" (:route/base-path inv))))
    (let [op (route/operation inv "createGroup")]
      (is (some? op) "createGroup must be declared by the real document")
      (testing "method and served path are READ from the document"
        (is (= :post (:route/method op)))
        (is (= "/groups" (:route/path op)))
        (is (= "/api/reference/groups" (:route/served-path op))))
      (testing "201 and 403 are declared outcomes, with their media types"
        (is (route/declared-status? op 201))
        (is (route/declared-status? op 403))
        (is (= "application/json" (get-in op [:route/statuses 201 :status/media])))
        (is (= "application/problem+json"
               (get-in op [:route/statuses 403 :status/media]))
            "the 403 reaches ./common.yaml and resolves to a problem+json body"))
      (testing "the request body is the document's GroupCreate, JSON and required"
        (is (= "application/json" (get-in op [:route/request-body :body/media])))
        (is (true? (get-in op [:route/request-body :body/required?]))))
      (testing "statuses the document does NOT declare are absent"
        (is (not (route/declared-status? op 200)))
        (is (not (route/declared-status? op 204)))))))

(deftest the-route-authority-and-the-wire-authority-stay-separate
  (testing "the HTTP document offers the group writes the Proto artifact refuses"
    (let [inv (inventory)]
      (is (route/declared? inv "createGroup"))
      (is (route/declared? inv "updateGroup"))
      (is (route/declared? inv "deleteGroup"))
      (is (route/declared? inv "listGroups"))))
  (testing "the Proto input still refuses them: no fake Proto authority was added"
    (let [w (:ok (artifact/read-spec pinned/wire-path))
          inv (wire/inventory w)]
      (is (not (wire/declared? inv :reference.v1/create-group)))
      (is (wire/declared? inv :reference.v1/get-group)))))

;; -----------------------------------------------------------------------------
;; The gate: positive, from the real route authority

(defn- readonly-ctx
  "The app declaration with the route authority attached, and NO wire anchor —
   the HTTP route is its own anchor and must not borrow the Proto one."
  []
  {:controls fx/controls :routes fx/routes :transitions fx/transitions
   :contract fx/reliance
   :route (inventory)})

(defn- create-binding
  "A create against the Planos collection, naming the document's operationId."
  [op-id]
  (-> (fx/action-binding {:id :op/create :effect :create :form nil})
      (assoc-in [:binding/contract :contract/openapi-operation] op-id)))

(deftest a-create-declared-against-the-real-route-authority-compiles
  (let [a (binding/resolve-binding (readonly-ctx) (create-binding "createGroup"))]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (when (answer/ok? a)
      (let [op (:ok a)]
        (testing "the resolved route is the app's own POST on the collection"
          (is (= :post (get-in op [:op/route :route/method])))
          (is (= "/api/reference/groups" (get-in op [:op/route :route/path])))
          (is (= 'sisf-reference.internal.presentation/Handlers.CreateGroup
                 (get-in op [:op/route :route/handler]))))
        (testing "the plan carries the document's record, read not transcribed"
          (is (= "createGroup" (get-in op [:op/route-authority :route/operation])))
          (is (= "/api/reference/groups"
                 (get-in op [:op/route-authority :route/served-path])))
          (is (= [201 400 401 403 500]
                 (get-in op [:op/route-authority :route/status-codes]))))))))

(deftest the-plan-records-the-route-anchor-by-identity
  (let [operation-ids ["createGroup" "updateGroup" "deleteGroup"]
        workflow (-> fx/writer-workflow
                     (assoc-in [:workflow/app :app/routes] served-routes)
                     (update :workflow/context assoc
                             :route (inventory)
                             :authority (:ok (pinned/read-authz)))
                     (update-in [:workflow/cases 0 :case/steps]
                                (fn [steps]
                                  (mapv (fn [step operation-id]
                                          (assoc-in step [:step/binding :binding/contract
                                                          :contract/openapi-operation]
                                                    operation-id))
                                        steps operation-ids))))
        a (plan/generate workflow)]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (when (answer/ok? a)
      (let [p (:ok a)]
        (is (= operation-ids
               (mapv (comp :route/operation :op/route-authority)
                     (get-in p [:plan/cases 0 :case/steps]))))
        (testing "the three anchors are distinguishable, and the route one is real"
          (is (nil? (get-in p [:plan/anchors :wire]))
              "no wire anchor was supplied, so the Proto refusal is not in play")
          (is (= "SISF Reference Service API"
                 (get-in p [:plan/anchors :route :route/title])))
          (is (= "/api/reference" (get-in p [:plan/anchors :route :route/base-path])))
          (is (= "1.27.0" (get-in p [:plan/anchors :authority :authority/version]))))))))

(deftest the-native-writer-compiles-against-the-pinned-http-and-role-contracts
  (let [id "197ccb26-8598-480e-956d-2eac004db994"
        origin "http://127.0.0.1:18493"
        create-value {:name "Plano novo" :description "Criado"}
        update-value {:name "Plano existente" :description "Alterado"}
        workflow (-> (fx/native-browser-writer-workflow origin create-value
                                                        (assoc update-value :id id))
                     (assoc-in [:workflow/app :app/routes] served-routes)
                     (update :workflow/context assoc :route (inventory)
                             :authority (:ok (pinned/read-authz))))
        result (plan/generate workflow)
        compiled (:ok result)
        steps (get-in compiled [:plan/cases 0 :case/steps])
        checked (receipt/checks-of compiled :case/escritorio-write)
        [create-route create-db create-state create-view
         update-route update-db update-state update-view] (:ok checked)
        [create-target update-target] (mapv :check/readback [create-db update-db])]
    (is (answer/ok? result) (pr-str result))
    (is (= [:cap/browser :cap/browser] (mapv :op/capability steps)))
    (is (= ["createGroup" "updateGroup"]
           (mapv #(get-in % [:op/route-authority :route/operation]) steps)))
    (is (answer/ok? checked) (pr-str checked))
    (is (= [201 200] (mapv #(get-in % [:check/declared :expect/status])
                           [create-route update-route])))
    (is (= [create-value update-value]
           (mapv #(get-in % [:check/declared :expect/value]) [create-db update-db])))
    (is (= [{:request/method :post :request/origin origin
             :request/path "/api/reference/groups"}
            {:request/method :put :request/origin origin
             :request/path (str "/api/reference/groups/" id)}]
           (mapv :readback/request [create-target update-target])))
    (is (= [nil id] (mapv :readback/record-id [create-target update-target])))
    (is (= [:microseconds :microseconds]
           (mapv :readback/version-precision [create-target update-target])))
    (is (= [:read-model :render :read-model :render]
           (mapv :check/layer [create-state create-view update-state update-view])))
    (is (every? #(= #{:browser} (:check/sources %))
                [create-state create-view update-state update-view]))
    (is (= (receipt/pin compiled) (receipt/pin (:ok (plan/generate workflow)))))))

(deftest the-historical-pinned-contract-refuses-the-native-denial-declaration
  (let [workflow (-> (fx/native-direct-denial-workflow
                      "http://127.0.0.1:18493"
                      {:id "197ccb26-8598-480e-956d-2eac004db994"})
                     (update :workflow/context assoc :route (inventory)
                             :authority (:ok (pinned/read-authz))))
        result (plan/generate workflow)]
    (is (= :wire-status-undeclared (answer/outcome result)) (pr-str result))
    (is (= {:reason :status-undeclared :want [200 400 404 500] :got 403}
           (get-in result [:error :data])))))

;; -----------------------------------------------------------------------------
;; The gate: negatives, each a distinct refusal

(deftest an-unknown-operation-id-is-refused
  (testing "an operationId the document does not declare"
    (let [a (binding/resolve-binding (readonly-ctx) (create-binding "createGropu"))]
      (is (= :openapi/unknown-operation (answer/outcome a))
          (str "expected the route authority's own refusal, got: "
               (pr-str (or (:ok a) (:error a)))))
      (testing "the refusal names what IS declared, so the gap is readable"
        (is (= "createGropu" (get-in a [:error :data :want])))
        (is (some #{"createGroup"} (get-in a [:error :data :known]))))))
  (testing "a binding that names no operationId at all is a different refusal"
    (let [a (binding/resolve-binding (readonly-ctx)
                                     (assoc (create-binding nil)
                                            :binding/contract {:contract/operation nil
                                                               :contract/revision "1.27.0"}))]
      (is (= :unsupplied-route-operation (answer/outcome a))))))

(deftest a-wrong-method-is-refused
  (let [d (route/fit-defect (inventory) "createGroup"
                            {:method :put :path "/api/reference/groups"})]
    (is (= :method-mismatch (:reason d)))
    (is (= :post (:want d)))
    (is (= :put (:got d)))
    (is (= :wire-route-method-mismatch (answer/outcome (route/refuse d))))))

(deftest a-wrong-path-is-refused
  (let [d (route/fit-defect (inventory) "createGroup"
                            {:method :post :path "/api/reference/group"})]
    (is (= :path-mismatch (:reason d)))
    (is (= "/api/reference/groups" (:want d)))
    (is (= "/api/reference/group" (:got d)))
    (is (= :wire-route-path-mismatch (answer/outcome (route/refuse d))))))

(deftest a-status-the-document-never-promised-is-refused
  (let [d (route/fit-defect (inventory) "createGroup"
                            {:method :post :path "/api/reference/groups"
                             :expect-status 200})]
    (is (= :status-undeclared (:reason d)))
    (is (= 200 (:got d)))
    (is (= [201 400 401 403 500] (:want d)))
    (is (= :wire-status-undeclared (answer/outcome (route/refuse d)))))
  (testing "and the statuses the document DOES promise are accepted"
    (doseq [s [201 403]]
      (is (nil? (route/fit-defect (inventory) "createGroup"
                                  {:method :post :path "/api/reference/groups"
                                   :expect-status s}))))))

(deftest a-template-that-drifted-from-the-document-is-named
  (let [d (route/fit-defect (inventory) "createGroup"
                            {:method :post :path "/api/reference/groups"
                             :route {:route/method :post
                                     :route/template "/api/reference/grupos"}})]
    (is (= :template-drift (:reason d)))
    (is (= "/api/reference/groups" (:want d)))
    (is (= "/api/reference/grupos" (:got d)))
    (is (= :wire-route-template-drift (answer/outcome (route/refuse d))))))

(deftest an-absent-route-authority-applies-no-rule
  (testing "a caller that supplies no route anchor keeps its old behaviour"
    (let [ctx (dissoc (readonly-ctx) :route)
          a   (binding/resolve-binding ctx (create-binding nil))]
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
      (is (nil? (:op/route-authority (:ok a)))
          "no authority was read, so no record is claimed"))))
