(ns autonomous.acceptance.plan-route-test
  "An OpenAPI document, read from disk as data, as the compiler's route authority.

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

   Two pins, both asserted:

     test/fixtures/acceptance/catalog.yaml, the root document
     common.yaml beside it, the fragment its $refs reach

   Their SHA-256 is checked before every test, so another copy is a named
   refusal rather than a silent re-baseline.

   Nothing in this file asserts that a handler agrees with the document's
   request or response BODY. No request was sent and no handler was run: body
   parity is a separate proof."
  (:require [autonomous.acceptance.artifact :as artifact]
            [autonomous.acceptance.binding :as binding]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.plan-artifact-test :as pinned]
            [autonomous.acceptance.shelf-fixture :as fx]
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
;; Inputs: the document and its pins

(def openapi-path "test/fixtures/acceptance/catalog.yaml")

(def pins
  "Identity of the two files this test reads, measured with sha256sum.

   catalog.yaml is the root document; common.yaml is the fragment its $refs
   reach (NotYours -> Problem, the ShelfId parameter). Both move
   independently, so both are pinned."
  {:catalog {:artifact/sha256 "3e5fbce7e380ebdc8b705f39655cfafdbf7693eecc25b9f46c00e751474e2870"
             :artifact/name   "catalog.yaml"}
   :common  {:artifact/sha256 "1a62dc3ee9264e257881e72f445984ff8c7be1a9314f6bc4a10de08a0ae38aed"
             :artifact/name   "common.yaml"}})

(defn pinned-document
  "Ok of `path` when it and the fragment beside it digest to `pins`, else a
   refusal: :artifact/missing when no path was given, :artifact/drift when a
   file is absent or is another copy."
  [path]
  (if (str/blank? path)
    (answer/refusal :artifact/missing
                    "name the pinned OpenAPI document")
    (let [sibling (str (io/file (.getParentFile (io/file path))
                                (:artifact/name (:common pins))))
          check   (fn [file pin] (artifact/verify file pin file (constantly nil)))]
      (answer/let-answer [_ (check path (:catalog pins))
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

(def served-routes
  "The routes the invented service serves. The paths are full templates because
   the app mounts them under /api/catalog; the document declares them
   relative to its own server prefix, which `route/inventory` composes in."
  [{:route/method :get    :route/template "/api/catalog/shelves"
    :route/handler 'larkfield-catalog.http/Handlers.ListShelves}
   {:route/method :get    :route/template "/api/catalog/shelves/{id}"
    :route/handler 'larkfield-catalog.http/Handlers.GetShelf}
   {:route/method :post   :route/template "/api/catalog/shelves"
    :route/handler 'larkfield-catalog.http/Handlers.CreateShelf}
   {:route/method :put    :route/template "/api/catalog/shelves/{id}"
    :route/handler 'larkfield-catalog.http/Handlers.UpdateShelf}
   {:route/method :delete :route/template "/api/catalog/shelves/{id}"
    :route/handler 'larkfield-catalog.http/Handlers.DeleteShelf}])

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
;; Intake: the files are the pinned ones

(deftest the-openapi-document-is-the-pinned-one
  (testing "the root document and the fragment its $refs reach digest to the pins"
    (is (= {:ok openapi-path} (pinned-document openapi-path))))
  (testing "no document, and another copy, are refusals by name"
    (is (= :artifact/missing (answer/outcome (pinned-document nil))))
    (let [other (java.io.File/createTempFile "openapi" ".yaml")]
      (try
        (spit other "openapi: 3.1.0\n")
        (let [a (pinned-document (str other))]
          (is (= :artifact/drift (answer/outcome a)))
          (is (= (:artifact/sha256 (:catalog pins))
                 (get-in a [:error :data :artifact/sha256 :want]))))
        (finally (.delete other))))))

(deftest the-document-loads-and-declares-the-shelf-routes
  (let [a (bundle)]
    (is (answer/ok? a) (str "intake refused: " (pr-str (:error a))))
    (when (answer/ok? a)
      (let [b (:ok a)]
        (testing "the loader followed ./common.yaml from the root document"
          (is (= #{"catalog.yaml" "common.yaml"} (set (keys (:docs b))))))
        (testing "the operationIds this slice cares about are declared"
          (let [ids (set (keys (resolved-ops b)))]
            (is (contains? ids "createShelf"))
            (is (contains? ids "listShelves"))
            (is (contains? ids "getShelf"))))))))

;; -----------------------------------------------------------------------------
;; The authority, projected: createShelf is POST /api/catalog/shelves, 201 + 403

(deftest create-shelf-is-post-shelves-with-201-and-403
  (let [inv (inventory)]
    (testing "the authority records the document's own identity"
      (is (= "Larkfield Catalog API" (:route/title inv)))
      (is (= "1.0.0" (:route/version inv)))
      (is (= :openapi/v3.1 (:route/format inv))))
    (testing "the server base path is composed in, not assumed"
      (is (= "/api/catalog" (:route/base-path inv))))
    (let [op (route/operation inv "createShelf")]
      (is (some? op) "createShelf must be declared by the document")
      (testing "method and served path are READ from the document"
        (is (= :post (:route/method op)))
        (is (= "/shelves" (:route/path op)))
        (is (= "/api/catalog/shelves" (:route/served-path op))))
      (testing "201 and 403 are declared outcomes, with their media types"
        (is (route/declared-status? op 201))
        (is (route/declared-status? op 403))
        (is (= "application/json" (get-in op [:route/statuses 201 :status/media])))
        (is (= "application/problem+json"
               (get-in op [:route/statuses 403 :status/media]))
            "the 403 reaches ./common.yaml and resolves to a problem+json body"))
      (testing "the request body is the document's ShelfText, JSON and required"
        (is (= "application/json" (get-in op [:route/request-body :body/media])))
        (is (true? (get-in op [:route/request-body :body/required?]))))
      (testing "statuses the document does NOT declare are absent"
        (is (not (route/declared-status? op 200)))
        (is (not (route/declared-status? op 204)))))))

(deftest the-route-authority-and-the-wire-authority-stay-separate
  (testing "the HTTP document offers the shelf writes the Proto artifact refuses"
    (let [inv (inventory)]
      (is (route/declared? inv "createShelf"))
      (is (route/declared? inv "updateShelf"))
      (is (route/declared? inv "deleteShelf"))
      (is (route/declared? inv "listShelves"))))
  (testing "the Proto input still refuses them: no fake Proto authority was added"
    (let [w (:ok (artifact/read-spec pinned/wire-path))
          inv (wire/inventory w)]
      (is (not (wire/declared? inv :catalog.v1/create-shelf)))
      (is (wire/declared? inv :catalog.v1/get-shelf)))))

;; -----------------------------------------------------------------------------
;; The gate: positive, from the route authority

(defn- readonly-ctx
  "The app declaration with the route authority attached, and NO wire anchor —
   the HTTP route is its own anchor and must not borrow the Proto one."
  []
  {:controls fx/controls :routes fx/routes :transitions fx/transitions
   :contract fx/reliance
   :route (inventory)})

(defn- create-binding
  "A create against the shelf collection, naming the document's operationId."
  [op-id]
  (-> (fx/action-binding {:id :op/create :effect :create :form nil})
      (assoc-in [:binding/contract :contract/openapi-operation] op-id)))

(deftest a-create-declared-against-the-route-authority-compiles
  (let [a (binding/resolve-binding (readonly-ctx) (create-binding "createShelf"))]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (when (answer/ok? a)
      (let [op (:ok a)]
        (testing "the resolved route is the app's own POST on the collection"
          (is (= :post (get-in op [:op/route :route/method])))
          (is (= "/api/catalog/shelves" (get-in op [:op/route :route/path])))
          (is (= 'larkfield-catalog.http/Handlers.CreateShelf
                 (get-in op [:op/route :route/handler]))))
        (testing "the plan carries the document's record, read not transcribed"
          (is (= "createShelf" (get-in op [:op/route-authority :route/operation])))
          (is (= "/api/catalog/shelves"
                 (get-in op [:op/route-authority :route/served-path])))
          (is (= [201 400 401 403 500]
                 (get-in op [:op/route-authority :route/status-codes]))))))))

(deftest the-plan-records-the-route-anchor-by-identity
  (let [operation-ids ["createShelf" "updateShelf" "deleteShelf"]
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
        (testing "the three anchors are distinguishable, and the route one was read"
          (is (nil? (get-in p [:plan/anchors :wire]))
              "no wire anchor was supplied, so the Proto refusal is not in play")
          (is (= "Larkfield Catalog API"
                 (get-in p [:plan/anchors :route :route/title])))
          (is (= "/api/catalog" (get-in p [:plan/anchors :route :route/base-path])))
          (is (= "2.4.0" (get-in p [:plan/anchors :authority :authority/version]))))))))

(deftest the-native-writer-compiles-against-the-pinned-http-and-role-contracts
  (let [id "0b5e11f0-0000-4000-8000-000000000001"
        origin "http://127.0.0.1:18493"
        create-value {:name "New shelf" :description "Put up"}
        update-value {:name "Old shelf" :description "Relabelled"}
        workflow (-> (fx/native-browser-writer-workflow origin create-value
                                                        (assoc update-value :id id))
                     (assoc-in [:workflow/app :app/routes] served-routes)
                     (update :workflow/context assoc :route (inventory)
                             :authority (:ok (pinned/read-authz))))
        result (plan/generate workflow)
        compiled (:ok result)
        steps (get-in compiled [:plan/cases 0 :case/steps])
        checked (receipt/checks-of compiled :case/librarian-write)
        [create-route create-db create-state create-view
         update-route update-db update-state update-view] (:ok checked)
        [create-target update-target] (mapv :check/readback [create-db update-db])]
    (is (answer/ok? result) (pr-str result))
    (is (= [:cap/browser :cap/browser] (mapv :op/capability steps)))
    (is (= ["createShelf" "updateShelf"]
           (mapv #(get-in % [:op/route-authority :route/operation]) steps)))
    (is (answer/ok? checked) (pr-str checked))
    (is (= [201 200] (mapv #(get-in % [:check/declared :expect/status])
                           [create-route update-route])))
    (is (= [create-value update-value]
           (mapv #(get-in % [:check/declared :expect/value]) [create-db update-db])))
    (is (= [{:request/method :post :request/origin origin
             :request/path "/api/catalog/shelves"}
            {:request/method :put :request/origin origin
             :request/path (str "/api/catalog/shelves/" id)}]
           (mapv :readback/request [create-target update-target])))
    (is (= [nil id] (mapv :readback/record-id [create-target update-target])))
    (is (= [:microseconds :microseconds]
           (mapv :readback/version-precision [create-target update-target])))
    (is (= [:read-model :render :read-model :render]
           (mapv :check/layer [create-state create-view update-state update-view])))
    (is (every? #(= #{:browser} (:check/sources %))
                [create-state create-view update-state update-view]))
    (is (= (receipt/pin compiled) (receipt/pin (:ok (plan/generate workflow)))))))

(deftest the-pinned-contract-refuses-the-native-denial-declaration
  (let [workflow (-> (fx/native-direct-denial-workflow
                      "http://127.0.0.1:18493"
                      {:id "0b5e11f0-0000-4000-8000-000000000001"})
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
    (let [a (binding/resolve-binding (readonly-ctx) (create-binding "createShefl"))]
      (is (= :openapi/unknown-operation (answer/outcome a))
          (str "expected the route authority's own refusal, got: "
               (pr-str (or (:ok a) (:error a)))))
      (testing "the refusal names what IS declared, so the gap is readable"
        (is (= "createShefl" (get-in a [:error :data :want])))
        (is (some #{"createShelf"} (get-in a [:error :data :known]))))))
  (testing "a binding that names no operationId at all is a different refusal"
    (let [a (binding/resolve-binding (readonly-ctx)
                                     (assoc (create-binding nil)
                                            :binding/contract {:contract/operation nil
                                                               :contract/revision "2.4.0"}))]
      (is (= :unsupplied-route-operation (answer/outcome a))))))

(deftest a-wrong-method-is-refused
  (let [d (route/fit-defect (inventory) "createShelf"
                            {:method :put :path "/api/catalog/shelves"})]
    (is (= :method-mismatch (:reason d)))
    (is (= :post (:want d)))
    (is (= :put (:got d)))
    (is (= :wire-route-method-mismatch (answer/outcome (route/refuse d))))))

(deftest a-wrong-path-is-refused
  (let [d (route/fit-defect (inventory) "createShelf"
                            {:method :post :path "/api/catalog/shelf"})]
    (is (= :path-mismatch (:reason d)))
    (is (= "/api/catalog/shelves" (:want d)))
    (is (= "/api/catalog/shelf" (:got d)))
    (is (= :wire-route-path-mismatch (answer/outcome (route/refuse d))))))

(deftest a-status-the-document-never-promised-is-refused
  (let [d (route/fit-defect (inventory) "createShelf"
                            {:method :post :path "/api/catalog/shelves"
                             :expect-status 200})]
    (is (= :status-undeclared (:reason d)))
    (is (= 200 (:got d)))
    (is (= [201 400 401 403 500] (:want d)))
    (is (= :wire-status-undeclared (answer/outcome (route/refuse d)))))
  (testing "and the statuses the document DOES promise are accepted"
    (doseq [s [201 403]]
      (is (nil? (route/fit-defect (inventory) "createShelf"
                                  {:method :post :path "/api/catalog/shelves"
                                   :expect-status s}))))))

(deftest a-template-that-drifted-from-the-document-is-named
  (let [d (route/fit-defect (inventory) "createShelf"
                            {:method :post :path "/api/catalog/shelves"
                             :route {:route/method :post
                                     :route/template "/api/catalog/shelfs"}})]
    (is (= :template-drift (:reason d)))
    (is (= "/api/catalog/shelves" (:want d)))
    (is (= "/api/catalog/shelfs" (:got d)))
    (is (= :wire-route-template-drift (answer/outcome (route/refuse d))))))

(deftest an-absent-route-authority-applies-no-rule
  (testing "a caller that supplies no route anchor keeps its old behaviour"
    (let [ctx (dissoc (readonly-ctx) :route)
          a   (binding/resolve-binding ctx (create-binding nil))]
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
      (is (nil? (:op/route-authority (:ok a)))
          "no authority was read, so no record is claimed"))))
