(ns autonomous.acceptance.plan-test
  "The generator, held to the pinned Planos declarations.

   Portable: nothing here touches the filesystem. The two anchors a compile can
   carry are pure VALUES at this level \u2014 a wire inventory
   (autonomous.acceptance.wire) and an authority projection
   (autonomous.acceptance.authority) \u2014 so the gate logic is proven on this
   side of the boundary. The real emitted artifact is read in
   autonomous.acceptance.plan-artifact-test, which is JVM-only because reading a
   file needs java.io.

   Splitting that way is what lets a ClojureWasm host run this namespace and
   still see a nonzero test count: the compiler and its refusals are portable,
   and only the intake of the released file is not."
  (:require [autonomous.acceptance.authority :as authority]
            [autonomous.acceptance.binding :as binding]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.planos-fixture :as fx]
            [autonomous.acceptance.wire :as wire]
            [autonomous.acceptance.witness :as witness]
            [autonomous.domain.answer :as answer]
            [clojure.test :refer [deftest is testing]]))

(def ^:private ctx
  {:controls fx/controls :routes fx/routes :transitions fx/transitions
   :contract fx/reliance})

;; A wire inventory as a pure value: the shape the artifact projects into.
;; reference/v1 v0.1.0 exports get-group and list-groups and no mutation.
(def ^:private reference-wire
  {:wire/id         :reference/v1
   :wire/version    "0.1.0"
   :wire/format     :domain-spec/edn
   :wire/source     :protobuf
   :wire/files      ["reference/v1/reference.proto"
                     "reference/v1/reference_service.proto"]
   :wire/operations #{:reference.v1/get-group
                      :reference.v1/list-groups
                      :reference.v1/get-religion
                      :reference.v1/list-religions}})

;; An authority projection as a pure value: registry 1.27.0 as projected.
(def ^:private authz
  {:schema-version      "1.0"
   :registry-version    "1.27.0"
   :atomic-capabilities #{"READ_REFERENCE" "WRITE_REFERENCE" "READ_SALES"}
   :composites          {"escritorio" #{"READ_REFERENCE" "WRITE_REFERENCE" "funcionario"}
                         "agentes"    #{"READ_SALES" "funcionario"}}})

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
        (is (= [:case/escritorio-write.create
                :case/escritorio-write.update
                :case/escritorio-write.delete]
               (mapv :step/id (:case/steps c))))
        (is (= [:op/create :op/update :op/delete] (mapv :op/id (:case/steps c)))))
      (testing "the routes are the ones sisf-reference serves"
        (is (= [:post :put :delete]
               (mapv (comp :route/method :op/route) [create update delete])))
        (is (= "/api/reference/groups" (:route/path (:op/route create))))
        (is (= "/api/reference/groups/34ad904f-50f0-4380-af42-05e32115246a"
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
        (is (= [:case/escritorio-write.create.route-answered
                :case/escritorio-write.delete.route-answered]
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
    (is (= [[:case/escritorio-write.create.route-answered {:expect/status 201}]
            [:case/escritorio-write.update.route-answered {:expect/status 200}]]
           (mapv (juxt :check/id :check/expect) (take 2 checks))))))

;; -----------------------------------------------------------------------------
;; THE WIRE GATE: a declared operation must exist in the inventory

(deftest a-declared-mutation-the-wire-does-not-export-is-refused
  (testing "create-group is absent from reference/v1 v0.1.0"
    (is (not (wire/declared? reference-wire :reference.v1/create-group))))
  (let [a (plan/generate (with-anchors fx/writer-workflow reference-wire authz))]
    (is (= :wire-operation-undeclared (answer/outcome a))
        (str "expected a wire refusal, got: " (pr-str (:ok a))))
    (is (= :reference.v1/create-group (get-in a [:error :data :want])))
    (is (= :reference/v1 (get-in a [:error :data :wire :wire/id])))
    (is (= "0.1.0" (get-in a [:error :data :wire :wire/version])))
    (testing "the refusal names what IS declared, so the gap is readable"
      (is (some #{"reference.v1/get-group"} (get-in a [:error :data :declared])))
      (is (not-any? #{"reference.v1/create-group"} (get-in a [:error :data :declared]))))))

(deftest a-declared-read-the-wire-does-export-plans
  (let [a (plan/generate (with-anchors fx/read-workflow reference-wire authz))]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (let [p (:ok a)
          [select] (:case/steps (first (:plan/cases p)))]
      (is (= :get (get-in select [:op/route :route/method])))
      (is (= :reference.v1/get-group (get-in select [:op/contract :contract/operation])))
      (testing "the plan records the wire it was compiled against"
        (is (= :reference/v1 (get-in p [:plan/anchors :wire :wire/id])))
        (is (= "0.1.0" (get-in p [:plan/anchors :wire :wire/version])))))))

(deftest a-semantic-gap-is-not-a-malformed-binding
  (testing "the same declaration without the anchor still plans"
    (is (answer/ok? (plan/generate fx/writer-workflow))))
  (testing "supplying the anchor is what turns the gap into a refusal"
    (is (= :wire-operation-undeclared
           (answer/outcome (plan/generate (with-anchors fx/writer-workflow reference-wire authz)))))))

(deftest an-empty-inventory-declares-nothing-and-is-not-the-same-as-no-anchor
  (is (not (wire/anchored? nil)))
  (is (wire/anchored? {:wire/operations #{}}))
  (let [empty-wire {:wire/id :reference/v1 :wire/version "0.1.0"
                    :wire/operations #{}}
        a (plan/generate (with-anchors fx/read-workflow empty-wire authz))]
    (is (= :wire-operation-undeclared (answer/outcome a)))))

;; -----------------------------------------------------------------------------
;; THE AUTHORITY GATE: the capability is derived from the projection

(deftest authority-capabilities-come-from-the-projection-not-a-table
  (testing "the composite's atomic intersection is the persona's capability set"
    (is (= #{"READ_REFERENCE" "WRITE_REFERENCE"}
           (authority/capabilities-of authz :escritorio)))
    (is (= #{"READ_SALES"} (authority/capabilities-of authz :agentes))))
  (testing "a system role riding inside a composite never reads as a capability"
    (is (not (contains? (authority/capabilities-of authz :escritorio) "funcionario"))))
  (testing "both spellings of a capability denote the same authority"
    (is (authority/granted? authz :escritorio :perm/WRITE_REFERENCE))
    (is (authority/granted? authz :escritorio "WRITE_REFERENCE"))))

(deftest the-office-persona-holds-the-write-and-the-agent-does-not
  (is (authority/granted? authz :escritorio :perm/WRITE_REFERENCE))
  (is (not (authority/granted? authz :agentes :perm/WRITE_REFERENCE)))
  (is (not (authority/granted? authz :agentes :perm/READ_REFERENCE))))

(deftest a-persona-without-the-capability-is-refused-specifically
  (let [wf (-> fx/read-workflow
               (assoc-in [:workflow/cases 0 :case/steps 0 :step/binding :binding/authority]
                         {:authority/persona :agentes
                          :authority/capability :perm/READ_REFERENCE})
               (with-anchors {:wire/id :reference/v1 :wire/version "0.1.0"
                              :wire/operations #{:reference.v1/get-group}} authz))
        a  (plan/generate wf)]
    (is (= :authority-refused (answer/outcome a)))
    (is (= :not-granted (get-in a [:error :data :reason])))
    (is (= :agentes (get-in a [:error :data :want :persona])))
    (testing "the refusal lists what that persona DOES hold"
      (is (= ["READ_SALES"] (get-in a [:error :data :held]))))))

(deftest an-unknown-persona-and-a-missing-projection-are-different-refusals
  (let [base {:wire/id :reference/v1 :wire/version "0.1.0"
              :wire/operations #{:reference.v1/get-group}}
        req  {:authority/persona :ninguem :authority/capability :perm/READ_REFERENCE}]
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
      (let [a (plan/generate (assoc-in (with-anchors fx/read-workflow base {:registry-version "1.27.0"})
                                       [:workflow/cases 0 :case/steps 0 :step/binding
                                        :binding/authority] req))]
        (is (= :no-authority-projection (answer/outcome a)))))))

(deftest an-explicit-denial-needs-a-known-missing-capability-for-the-case-persona
  (let [req {:authority/persona :agentes
             :authority/capability :perm/WRITE_REFERENCE
             :authority/expect :denied}
        make-case (fn [persona requirement projection]
                    (-> (with-anchors fx/read-workflow reference-wire projection)
                        (assoc-in [:workflow/cases 0 :case/persona] persona)
                        (assoc-in [:workflow/cases 0 :case/steps 0 :step/binding
                                   :binding/authority] requirement)))
        accepted (plan/generate (make-case :agentes req authz))]
    (is (answer/ok? accepted) (pr-str accepted))
    (is (= req (get-in accepted [:ok :plan/cases 0 :case/steps 0 :op/authority])))
    (doseq [[persona requirement projection outcome]
            [[:escritorio (assoc req :authority/persona :escritorio) authz :authority-unexpected-grant]
             [:unknown (assoc req :authority/persona :unknown) authz :unknown-persona]
             [:agentes (assoc req :authority/capability :perm/WRITE_REFERNCE) authz :unknown-capability]
             [:agentes (dissoc req :authority/capability) authz :unknown-capability]
             [:escritorio req authz :authority-persona-mismatch]
             [:agentes (assoc req :authority/expect :maybe) authz :invalid-authority-expectation]
             [:agentes req nil :no-authority-anchor]]]
      (is (= outcome (answer/outcome (plan/generate (make-case persona requirement projection))))))))

;; -----------------------------------------------------------------------------
;; Negative: each declared defect is its own refusal

(deftest a-removed-control-is-not-planned
  (let [wf (update-in fx/writer-workflow [:workflow/app :app/controls]
                      dissoc :planos/cadastrar)
        a  (plan/generate wf)]
    (is (= :missing-control (answer/outcome a)))
    (is (= :planos/cadastrar (get-in a [:error :data :want])))))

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
    (is (= "1.27.0" (get-in a [:error :data :pinned])))))

(deftest an-unsupplied-expectation-is-refused
  (let [wf (update-in fx/writer-workflow
                      [:workflow/cases 0 :case/steps 0 :step/binding :binding/expect]
                      (constantly nil))
        a  (plan/generate wf)]
    (is (= :unsupplied-expectation (answer/outcome a)))))

;; -----------------------------------------------------------------------------
;; The form-state split: one dispatch, two routes

(deftest one-dispatch-reaches-create-from-a-new-form-and-update-from-a-record
  (testing "nil and the app's \"novo\" form both create"
    (doseq [form [nil "novo"]]
      (let [a (binding/resolve-binding ctx (fx/action-binding {:id :op/x :effect :create :form form}))]
        (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
        (is (= :post (get-in a [:ok :op/route :route/method])))
        (is (= 'sisf-reference.internal.presentation/Handlers.CreateGroup
               (get-in a [:ok :op/route :route/handler]))))))
  (testing "a form carrying :id updates, at that record's path"
    (let [a (binding/resolve-binding
             ctx (fx/action-binding {:id :op/x :effect :update
                                     :form {:id "abc" :description "x"}}))]
      (is (answer/ok? a))
      (is (= :put (get-in a [:ok :op/route :route/method])))
      (is (= "/api/reference/groups/abc" (get-in a [:ok :op/route :route/path]))))))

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
                      'sisf-reference.internal.presentation/Handlers.UpdateGroup))]
    (is (= :wrong-handler (answer/outcome a)))
    (is (= 'sisf-reference.internal.presentation/Handlers.UpdateGroup (get-in a [:error :data :want])))
    (is (= 'sisf-reference.internal.presentation/Handlers.CreateGroup (get-in a [:error :data :served])))))

;; -----------------------------------------------------------------------------
;; Two revisions, never conflated

(deftest the-wire-revision-and-the-authority-revision-stay-distinct
  (is (= "0.1.0" (:wire/version reference-wire)))
  (is (= "1.27.0" (:registry-version authz)))
  (is (not= (:wire/version reference-wire) (:registry-version authz)))
  (testing "a binding pinned to the wire revision compiles through the same seam"
    (let [a (binding/resolve-binding
             (assoc ctx :contract {:contract/version "0.1.0"
                                   :contract/known-revisions ["0.1.0"]})
             (assoc (fx/action-binding {:id :op/x :effect :create :form nil})
                    :binding/contract {:contract/operation :reference.v1/create-group
                                       :contract/revision  "0.1.0"}))]
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))))
  (testing "and the authority revision is still refused by that anchor"
    (let [a (binding/resolve-binding
             (assoc ctx :contract {:contract/version "0.1.0"
                                   :contract/known-revisions ["0.1.0"]})
             (assoc (fx/action-binding {:id :op/x :effect :create :form nil})
                    :binding/contract {:contract/operation :reference.v1/create-group
                                       :contract/revision  "1.27.0"}))]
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
