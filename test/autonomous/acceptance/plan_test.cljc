(ns autonomous.acceptance.plan-test
  "The generator, held to the invented shelf declarations.

   Portable: nothing here touches the filesystem. The two anchors a compile can
   carry are pure VALUES at this level \u2014 a wire inventory
   (autonomous.acceptance.wire) and an authority projection
   (autonomous.acceptance.authority) \u2014 so the gate logic is proven on this
   side of the boundary. The artifact on disk is read in
   autonomous.acceptance.plan-artifact-test, which is JVM-only because reading a
   file needs java.io.

   Splitting that way is what lets a ClojureWasm host run this namespace and
   still see a nonzero test count: the compiler and its refusals are portable,
   and only the intake of the released file is not."
  (:require [autonomous.acceptance.authority :as authority]
            [autonomous.acceptance.binding :as binding]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.shelf-fixture :as fx]
            [autonomous.acceptance.wire :as wire]
            [autonomous.acceptance.witness :as witness]
            [autonomous.domain.answer :as answer]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private ctx
  {:controls fx/controls :routes fx/routes :transitions fx/transitions
   :contract fx/reliance})

;; A wire inventory as a pure value: the shape the artifact projects into.
;; catalog/v1 v0.1.0 exports get-shelf and list-shelves and no mutation.
(def ^:private catalog-wire
  {:wire/id         :catalog/v1
   :wire/version    "0.1.0"
   :wire/format     :domain-spec/edn
   :wire/source     :protobuf
   :wire/files      ["catalog/v1/catalog.proto"
                     "catalog/v1/catalog_service.proto"]
   :wire/operations #{:catalog.v1/get-shelf
                      :catalog.v1/list-shelves
                      :catalog.v1/get-author
                      :catalog.v1/list-authors}})

;; An authority projection as a pure value: registry 2.4.0 as projected.
(def ^:private authz
  {:schema-version      "1.0"
   :registry-version    "2.4.0"
   :atomic-capabilities #{"READ_CATALOG" "WRITE_CATALOG" "READ_LOANS"}
   :composites          {"librarian" #{"READ_CATALOG" "WRITE_CATALOG" "staff"}
                         "volunteer" #{"READ_LOANS" "staff"}}})

(defn- with-anchors [workflow w a]
  (update workflow :workflow/context assoc :wire w :authority a))

;; -----------------------------------------------------------------------------
;; Positive: the declared case plans when no anchor is supplied (legacy caller)

(deftest the-writer-case-plans-its-three-writes
  (let [a (plan/generate fx/writer-workflow)]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (let [p (:ok a)
          c (first (:plan/cases p))
          [create update delete] (:case/steps c)]
      (testing "every step carries a stable identity"
        (is (= [:case/librarian-write.create
                :case/librarian-write.update
                :case/librarian-write.delete]
               (mapv :step/id (:case/steps c))))
        (is (= [:op/create :op/update :op/delete] (mapv :op/id (:case/steps c)))))
      (testing "the routes are the ones the catalog serves"
        (is (= [:post :put :delete]
               (mapv (comp :route/method :op/route) [create update delete])))
        (is (= "/api/catalog/shelves" (:route/path (:op/route create))))
        (is (= "/api/catalog/shelves/0b5e11f0-0000-4000-8000-000000000003"
               (:route/path (:op/route update)))
            "the concrete record the form names, not the {id} template"))
      (testing "expectations are the declared statuses, not observed ones"
        (is (= 201 (get-in create [:op/expect :expect/status])))
        (is (= 200 (get-in update [:op/expect :expect/status])))
        (is (= 204 (get-in delete [:op/expect :expect/status]))))
      (testing "a plan with no anchor reports no anchor, rather than a guess"
        (is (nil? (get-in p [:plan/anchors :wire])))
        (is (nil? (get-in p [:plan/anchors :authority]))))
      (testing "the summary counts every step and check"
        (is (= {:cases 1 :steps 3 :checks 3} (:plan/summary p)))))))

(deftest the-same-declaration-always-yields-the-same-bytes
  (let [a (plan/generate fx/writer-workflow)
        b (plan/generate fx/writer-workflow)]
    (is (= (pr-str (:ok a)) (pr-str (:ok b))))))

(deftest the-denial-case-plans-against-declared-controls
  (let [a (plan/generate fx/denial-workflow)
        [select] (:case/steps (first (:plan/cases (:ok a))))]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (is (= :read (:op/effect select)))
    (is (= :get (get-in select [:op/route :route/method])))
    (is (= "not-available" (get-in select [:op/expect :expect/refusal]))
        "the denial expectation is declared, not inferred from a refusal count")))

;; -----------------------------------------------------------------------------
;; Check identity: two operations may share an obligation and must NOT collide

(deftest two-operations-sharing-an-obligation-get-distinct-check-ids
  (let [both (-> fx/writer-workflow
                 (assoc-in [:workflow/cases 0 :case/steps 0 :checks]
                           [(fx/check :create :route-answered)])
                 (update-in [:workflow/cases 0 :case/steps 1] dissoc :checks)
                 (assoc-in [:workflow/cases 0 :case/steps 2 :checks]
                           [(fx/check :delete :route-answered)]))
        a    (plan/generate both)]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (let [ids (mapv :check/id (:case/checks (first (:plan/cases (:ok a)))))]
      (testing "create and delete each answer a route, at different checks"
        (is (= [:case/librarian-write.create.route-answered
                :case/librarian-write.delete.route-answered]
               ids))
        (is (= (count ids) (count (distinct ids)))
            "a map keyed by :check/id would otherwise lose one verdict")))))

(deftest checks-can-declare-different-statuses-in-one-case
  (let [update-check (assoc (fx/check :update :route-answered)
                            :check/expect {:expect/status 200})
        workflow (assoc-in fx/writer-workflow
                           [:workflow/cases 0 :case/steps 1 :checks]
                           [update-check])
        result (plan/generate workflow)
        checks (get-in result [:ok :plan/cases 0 :case/checks])]
    (is (answer/ok? result))
    (is (= [[:case/librarian-write.create.route-answered {:expect/status 201}]
            [:case/librarian-write.update.route-answered {:expect/status 200}]]
           (mapv (juxt :check/id :check/expect) (take 2 checks))))))

;; -----------------------------------------------------------------------------
;; THE WIRE GATE: a declared operation must exist in the inventory

(deftest a-declared-mutation-the-wire-does-not-export-is-refused
  (testing "create-shelf is absent from catalog/v1 v0.1.0"
    (is (not (wire/declared? catalog-wire :catalog.v1/create-shelf))))
  (let [a (plan/generate (with-anchors fx/writer-workflow catalog-wire authz))]
    (is (= :wire-operation-undeclared (answer/outcome a))
        (str "expected a wire refusal, got: " (pr-str (:ok a))))
    (is (= :catalog.v1/create-shelf (get-in a [:error :data :want])))
    (is (= :catalog/v1 (get-in a [:error :data :wire :wire/id])))
    (is (= "0.1.0" (get-in a [:error :data :wire :wire/version])))
    (testing "the refusal names what IS declared, so the gap is readable"
      (is (some #{"catalog.v1/get-shelf"} (get-in a [:error :data :declared])))
      (is (not-any? #{"catalog.v1/create-shelf"} (get-in a [:error :data :declared]))))))

(deftest a-declared-read-the-wire-does-export-plans
  (let [a (plan/generate (with-anchors fx/read-workflow catalog-wire authz))]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (let [p (:ok a)
          [select] (:case/steps (first (:plan/cases p)))]
      (is (= :get (get-in select [:op/route :route/method])))
      (is (= :catalog.v1/get-shelf (get-in select [:op/contract :contract/operation])))
      (testing "the plan records the wire it was compiled against"
        (is (= :catalog/v1 (get-in p [:plan/anchors :wire :wire/id])))
        (is (= "0.1.0" (get-in p [:plan/anchors :wire :wire/version])))))))

(deftest a-semantic-gap-is-not-a-malformed-binding
  (testing "the same declaration without the anchor still plans"
    (is (answer/ok? (plan/generate fx/writer-workflow))))
  (testing "supplying the anchor is what turns the gap into a refusal"
    (is (= :wire-operation-undeclared
           (answer/outcome (plan/generate (with-anchors fx/writer-workflow catalog-wire authz)))))))

(deftest an-empty-inventory-declares-nothing-and-is-not-the-same-as-no-anchor
  (is (not (wire/anchored? nil)))
  (is (wire/anchored? {:wire/operations #{}}))
  (let [empty-wire {:wire/id :catalog/v1 :wire/version "0.1.0"
                    :wire/operations #{}}
        a (plan/generate (with-anchors fx/read-workflow empty-wire authz))]
    (is (= :wire-operation-undeclared (answer/outcome a)))))

;; -----------------------------------------------------------------------------
;; THE AUTHORITY GATE: the capability is derived from the projection

(deftest authority-capabilities-come-from-the-projection-not-a-table
  (testing "the composite's atomic intersection is the persona's capability set"
    (is (= #{"READ_CATALOG" "WRITE_CATALOG"}
           (authority/capabilities-of authz :librarian)))
    (is (= #{"READ_LOANS"} (authority/capabilities-of authz :volunteer))))
  (testing "a system role riding inside a composite never reads as a capability"
    (is (not (contains? (authority/capabilities-of authz :librarian) "staff"))))
  (testing "both spellings of a capability denote the same authority"
    (is (authority/granted? authz :librarian :perm/WRITE_CATALOG))
    (is (authority/granted? authz :librarian "WRITE_CATALOG"))))

(deftest the-librarian-holds-the-write-and-the-volunteer-does-not
  (is (authority/granted? authz :librarian :perm/WRITE_CATALOG))
  (is (not (authority/granted? authz :volunteer :perm/WRITE_CATALOG)))
  (is (not (authority/granted? authz :volunteer :perm/READ_CATALOG))))

(deftest a-persona-without-the-capability-is-refused-specifically
  (let [wf (-> fx/read-workflow
               (assoc-in [:workflow/cases 0 :case/steps 0 :step/binding :binding/authority]
                         {:authority/persona :volunteer
                          :authority/capability :perm/READ_CATALOG})
               (with-anchors {:wire/id :catalog/v1 :wire/version "0.1.0"
                              :wire/operations #{:catalog.v1/get-shelf}} authz))
        a  (plan/generate wf)]
    (is (= :authority-refused (answer/outcome a)))
    (is (= :not-granted (get-in a [:error :data :reason])))
    (is (= :volunteer (get-in a [:error :data :want :persona])))
    (testing "the refusal lists what that persona DOES hold"
      (is (= ["READ_LOANS"] (get-in a [:error :data :held]))))))

(deftest an-unknown-persona-and-a-missing-projection-are-different-refusals
  (let [base {:wire/id :catalog/v1 :wire/version "0.1.0"
              :wire/operations #{:catalog.v1/get-shelf}}
        req  {:authority/persona :nobody :authority/capability :perm/READ_CATALOG}]
    (testing "a persona the projection does not carry"
      (let [a (plan/generate (assoc-in (with-anchors fx/read-workflow base authz)
                                       [:workflow/cases 0 :case/steps 0 :step/binding
                                        :binding/authority] req))]
        (is (= :unknown-persona (answer/outcome a)))))
    (testing "no authority anchor at all is a wiring mistake, named as one"
      (let [a (plan/generate (-> fx/read-workflow
                                 (update :workflow/context assoc :wire base)
                                 (assoc-in [:workflow/cases 0 :case/steps 0 :step/binding
                                            :binding/authority] req)))]
        (is (= :no-authority-anchor (answer/outcome a)))))
    (testing "an anchor with no composites cannot answer a capability question"
      (let [a (plan/generate (assoc-in (with-anchors fx/read-workflow base {:registry-version "2.4.0"})
                                       [:workflow/cases 0 :case/steps 0 :step/binding
                                        :binding/authority] req))]
        (is (= :no-authority-projection (answer/outcome a)))))))

(deftest an-explicit-denial-needs-a-known-missing-capability-for-the-case-persona
  (let [req {:authority/persona :volunteer
             :authority/capability :perm/WRITE_CATALOG
             :authority/expect :denied}
        make-case (fn [persona requirement projection]
                    (-> (with-anchors fx/read-workflow catalog-wire projection)
                        (assoc-in [:workflow/cases 0 :case/persona] persona)
                        (assoc-in [:workflow/cases 0 :case/steps 0 :step/binding
                                   :binding/authority] requirement)))
        accepted (plan/generate (make-case :volunteer req authz))]
    (is (answer/ok? accepted) (pr-str accepted))
    (is (= req (get-in accepted [:ok :plan/cases 0 :case/steps 0 :op/authority])))
    (doseq [[persona requirement projection outcome]
            [[:librarian (assoc req :authority/persona :librarian) authz :authority-unexpected-grant]
             [:unknown (assoc req :authority/persona :unknown) authz :unknown-persona]
             [:volunteer (assoc req :authority/capability :perm/WRITE_CATALGO) authz :unknown-capability]
             [:volunteer (dissoc req :authority/capability) authz :unknown-capability]
             [:librarian req authz :authority-persona-mismatch]
             [:volunteer (assoc req :authority/expect :maybe) authz :invalid-authority-expectation]
             [:volunteer req nil :no-authority-anchor]]]
      (is (= outcome (answer/outcome (plan/generate (make-case persona requirement projection))))))))

;; -----------------------------------------------------------------------------
;; Negative: each declared defect is its own refusal

(deftest a-removed-control-is-not-planned
  (let [wf (update-in fx/writer-workflow [:workflow/app :app/controls]
                      dissoc :shelf/add)
        a  (plan/generate wf)]
    (is (= :missing-control (answer/outcome a)))
    (is (= :shelf/add (get-in a [:error :data :want])))))

(deftest an-unserved-route-is-not-planned
  (testing "the service no longer serves DELETE on the record"
    (let [wf (update-in fx/writer-workflow [:workflow/app :app/routes]
                        (fn [rs] (remove #(= :delete (:route/method %)) rs)))
          a  (plan/generate wf)]
      (is (= :route-not-served (answer/outcome a)))
      (is (= :delete (get-in a [:error :data :want :method]))))))

(deftest a-changed-evidence-obligation-is-refused
  (testing "a write that drops its independent readback is measuring the click"
    (let [wf (update-in fx/writer-workflow
                        [:workflow/cases 0 :case/steps 0 :step/binding :binding/obligations]
                        (fn [os] (vec (remove #{:readback-independent} os))))
          a  (plan/generate wf)]
      (is (= :unwitnessed (answer/outcome a)))
      (is (= [:readback-independent] (get-in a [:error :data :missing]))))))

(deftest an-unknown-contract-version-is-refused
  (let [wf (update-in fx/writer-workflow
                      [:workflow/cases 0 :case/steps 0 :step/binding
                       :binding/contract :contract/revision]
                      (constantly "9.9.9"))
        a  (plan/generate wf)]
    (is (= :unknown-contract-version (answer/outcome a)))
    (is (= "2.4.0" (get-in a [:error :data :pinned])))))

(deftest an-unsupplied-expectation-is-refused
  (let [wf (update-in fx/writer-workflow
                      [:workflow/cases 0 :case/steps 0 :step/binding :binding/expect]
                      (constantly nil))
        a  (plan/generate wf)]
    (is (= :unsupplied-expectation (answer/outcome a)))))

;; -----------------------------------------------------------------------------
;; The form-state split: one dispatch, two routes

(deftest one-dispatch-reaches-create-from-a-new-form-and-update-from-a-record
  (testing "nil and the app's \"new\" form both create"
    (doseq [form [nil "new"]]
      (let [a (binding/resolve-binding ctx (fx/action-binding {:id :op/x :effect :create :form form}))]
        (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
        (is (= :post (get-in a [:ok :op/route :route/method])))
        (is (= 'larkfield-catalog.http/Handlers.CreateShelf
               (get-in a [:ok :op/route :route/handler]))))))
  (testing "a form carrying :id updates, at that record's path"
    (let [a (binding/resolve-binding
             ctx (fx/action-binding {:id :op/x :effect :update
                                     :form {:id "abc" :description "x"}}))]
      (is (answer/ok? a))
      (is (= :put (get-in a [:ok :op/route :route/method])))
      (is (= "/api/catalog/shelves/abc" (get-in a [:ok :op/route :route/path]))))))

(deftest a-missing-or-unknown-effect-is-refused-by-its-own-name
  (doseq [form [nil "blank" {:id 1}]
          [effect refusal] {nil :unsupplied-effect, :archive :unknown-effect}]
    (is (= refusal (answer/outcome (binding/resolve-binding
                                    ctx (assoc (fx/action-binding {:id :op/x :effect :create :form form})
                                               :binding/effect effect)))))))

(deftest an-app-names-its-own-new-form
  (let [resolved (fn [ctx effect form]
                   (binding/resolve-binding ctx (fx/action-binding {:id :op/x :effect effect :form form})))
        own      (assoc ctx :new-form-markers #{"blank" :blank})]
    (testing "a marker the caller declares creates, beside the default ones"
      (doseq [form ["blank" :blank "new" :new nil]]
        (let [a (resolved own :create form)]
          (is (answer/ok? a) (pr-str form (:error a)))
          (is (= :form/new (get-in a [:ok :op/form-state]))))))
    (testing "a marker nobody declared is refused by name, whatever the effect"
      (doseq [effect [:create :update :delete :read]
              form   ["blank" :blank]]
        (let [a (resolved ctx effect form)]
          (is (= :contradictory-binding (answer/outcome a)) (pr-str effect form))
          (is (= form (get-in a [:error :data :unknown-marker])))
          (is (str/includes? (str (get-in a [:error :message])) (pr-str form))))))
    (testing "a workflow's app declares them for the whole plan"
      (let [wf (assoc-in fx/writer-workflow
                         [:workflow/cases 0 :case/steps 0 :step/binding :binding/form] "blank")]
        (is (= :contradictory-binding (answer/outcome (plan/generate wf))))
        (is (answer/ok? (plan/generate (assoc-in wf [:workflow/app :app/new-form-markers] ["blank"]))))))))

(deftest a-save-that-declares-put-with-no-record-is-a-contradiction
  (let [a (binding/resolve-binding ctx (fx/action-binding {:id :op/x :effect :update :form nil}))]
    (is (= :contradictory-binding (answer/outcome a)))
    (is (= :create (get-in a [:error :data :from-form :effect])))
    (is (= :update (get-in a [:error :data :declared :effect])))))

(deftest delete-and-read-are-not-put-through-the-save-split
  (testing "a delete needs an addressed record, and is not a 'create'"
    (let [a (binding/resolve-binding ctx (fx/action-binding {:id :op/x :effect :delete
                                                             :form {:id "abc"}}))]
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
      (is (= :delete (get-in a [:ok :op/route :route/method])))))
  (testing "a delete with no id is refused for want of an address"
    (let [a (binding/resolve-binding ctx (fx/action-binding {:id :op/x :effect :delete :form nil}))]
      (is (= :contradictory-binding (answer/outcome a))))))

(deftest the-wrong-handler-behind-a-real-route-is-refused
  (let [a (binding/resolve-binding
           ctx (assoc (fx/action-binding {:id :op/x :effect :create :form nil})
                      :binding/expect-handler
                      'larkfield-catalog.http/Handlers.UpdateShelf))]
    (is (= :wrong-handler (answer/outcome a)))
    (is (= 'larkfield-catalog.http/Handlers.UpdateShelf (get-in a [:error :data :want])))
    (is (= 'larkfield-catalog.http/Handlers.CreateShelf (get-in a [:error :data :served])))))

;; -----------------------------------------------------------------------------
;; Two revisions, never conflated

(deftest the-wire-revision-and-the-authority-revision-stay-distinct
  (is (= "0.1.0" (:wire/version catalog-wire)))
  (is (= "2.4.0" (:registry-version authz)))
  (is (not= (:wire/version catalog-wire) (:registry-version authz)))
  (testing "a binding pinned to the wire revision compiles through the same seam"
    (let [a (binding/resolve-binding
             (assoc ctx :contract {:contract/version "0.1.0"
                                   :contract/known-revisions ["0.1.0"]})
             (assoc (fx/action-binding {:id :op/x :effect :create :form nil})
                    :binding/contract {:contract/operation :catalog.v1/create-shelf
                                       :contract/revision  "0.1.0"}))]
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))))
  (testing "and the authority revision is still refused by that anchor"
    (let [a (binding/resolve-binding
             (assoc ctx :contract {:contract/version "0.1.0"
                                   :contract/known-revisions ["0.1.0"]})
             (assoc (fx/action-binding {:id :op/x :effect :create :form nil})
                    :binding/contract {:contract/operation :catalog.v1/create-shelf
                                       :contract/revision  "2.4.0"}))]
      (is (= :unknown-contract-version (answer/outcome a))))))

;; -----------------------------------------------------------------------------
;; Witnesses: no success counted twice

(def ^:private planned
  {:op/id :op/create
   :op/steps [:step/create]
   :op/obligations [:route-answered :effect-written :readback-independent]
   :op/sensors [:sensor/route :sensor/persisted]})

(defn- w [obligation step] {:witness/obligation obligation :witness/step step :witness/evidence :seen})

(def ^:private good [(w :route-answered :step/create)])

(deftest a-duplicate-witness-is-refused
  (let [a (witness/verify planned (conj good (w :route-answered :step/create)))]
    (is (= :duplicate-witness (answer/outcome a)))
    (is (= [:route-answered] (get-in a [:error :data :duplicates])))))
