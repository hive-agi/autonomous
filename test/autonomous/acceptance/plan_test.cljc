(ns autonomous.acceptance.plan-test
  "The generator, held to the pinned Planos receipts.

   These are the counterexamples the card names, plus the positive cases: a
   removed control, an unserved route, a changed evidence obligation, an
   unknown contract version, and a form state that would address the wrong
   record. Each must produce its OWN refusal, not a generic failure."
  (:require [autonomous.acceptance.binding :as binding]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.planos-fixture :as fx]
            [autonomous.acceptance.witness :as witness]
            [autonomous.domain.answer :as answer]
            [clojure.test :refer [deftest is testing]]))

(def ^:private ctx
  {:controls fx/controls :routes fx/routes :transitions fx/transitions
   :contract fx/reliance})

;; -----------------------------------------------------------------------------
;; Positive: the writer case plans, deterministically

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
  ;; strip the middle step's check so only create and delete answer a route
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
    (is (= "1.28.0" (get-in a [:error :data :pinned])))))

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
      (let [a (binding/resolve-binding ctx (fx/binding {:id :op/x :effect :create :form form}))]
        (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
        (is (= :post (get-in a [:ok :op/route :route/method])))
        (is (= 'sisf-reference.internal.presentation/Handlers.CreateGroup
               (get-in a [:ok :op/route :route/handler]))))))
  (testing "a form carrying :id updates, at that record's path"
    (let [a (binding/resolve-binding
             ctx (fx/binding {:id :op/x :effect :update
                              :form {:id "abc" :description "x"}}))]
      (is (answer/ok? a))
      (is (= :put (get-in a [:ok :op/route :route/method])))
      (is (= "/api/reference/groups/abc" (get-in a [:ok :op/route :route/path]))))))

(deftest a-save-that-declares-put-with-no-record-is-a-contradiction
  (let [a (binding/resolve-binding ctx (fx/binding {:id :op/x :effect :update :form nil}))]
    (is (= :contradictory-binding (answer/outcome a)))
    (is (= :create (get-in a [:error :data :from-form :effect])))
    (is (= :update (get-in a [:error :data :declared :effect])))))

(deftest delete-and-read-are-not-put-through-the-save-split
  (testing "a delete needs an addressed record, and is not a 'create'"
    (let [a (binding/resolve-binding ctx (fx/binding {:id :op/x :effect :delete
                                                      :form {:id "abc"}}))]
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
      (is (= :delete (get-in a [:ok :op/route :route/method])))))
  (testing "a delete with no id is refused for want of an address"
    (let [a (binding/resolve-binding ctx (fx/binding {:id :op/x :effect :delete :form nil}))]
      (is (= :contradictory-binding (answer/outcome a))))))

(deftest the-wrong-handler-behind-a-real-route-is-refused
  (let [a (binding/resolve-binding
           ctx (assoc (fx/binding {:id :op/x :effect :create :form nil})
                      :binding/expect-handler
                      'sisf-reference.internal.presentation/Handlers.UpdateGroup))]
    (is (= :wrong-handler (answer/outcome a)))
    (is (= 'sisf-reference.internal.presentation/Handlers.UpdateGroup (get-in a [:error :data :want])))
    (is (= 'sisf-reference.internal.presentation/Handlers.CreateGroup (get-in a [:error :data :served])))))

;; -----------------------------------------------------------------------------
;; The Proto-derived DomainSpec seam, at its OWN revision

(deftest the-same-compiler-surface-accepts-the-proto-derived-domain-spec
  (testing "the generated reference.cljc operation is the contract's operation"
    (is (contains? (:operations fx/wire) :create-group))
    (is (= :reference.v1/create-group
           (keyword "reference.v1" (name (first (filter #(contains? (:operations fx/wire) %)
                                                        [:create-group])))))))
  (testing "the wire revision is 0.1.0 and is NOT the auth registry revision"
    (is (= "0.1.0" (:domain/version fx/wire)))
    (is (= "1.28.0" (:contract/version fx/reliance)))
    (is (not= (:domain/version fx/wire) (:contract/version fx/reliance))))
  (testing "a binding pinned to the wire revision compiles through the same seam"
    (let [a (binding/resolve-binding
             (assoc ctx :contract {:contract/version "0.1.0"
                                   :contract/known-revisions ["0.1.0"]})
             (assoc (fx/binding {:id :op/x :effect :create :form nil})
                    :binding/contract {:contract/operation :reference.v1/create-group
                                       :contract/revision  "0.1.0"}))]
      (is (answer/ok? a) (str "refused: " (pr-str (:error a)))))
    (testing "and the auth registry revision is still refused by that anchor"
      (let [a (binding/resolve-binding
               (assoc ctx :contract {:contract/version "0.1.0"
                                     :contract/known-revisions ["0.1.0"]})
               (assoc (fx/binding {:id :op/x :effect :create :form nil})
                      :binding/contract {:contract/operation :reference.v1/create-group
                                         :contract/revision  "1.28.0"}))]
        (is (= :unknown-contract-version (answer/outcome a)))))))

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

(deftest one-step-cannot-discharge-two-obligations
  (let [a (witness/verify planned [(w :route-answered :step/create)
                                   (w :effect-written :step/create)])]
    (is (= :shared-step (answer/outcome a)))))

(deftest a-witness-for-a-step-the-plan-does-not-run-is-fabricated
  (let [a (witness/verify planned [(w :route-answered :step/settle)])]
    (is (= :fabricated-witness (answer/outcome a)))
    (is (= [:step/settle] (get-in a [:error :data :steps])))))

(deftest an-unwitnessed-obligation-is-not-a-pass
  (let [a (witness/verify planned good)]
    (is (= :unwitnessed (answer/outcome a)))
    (is (= [:effect-written :readback-independent] (get-in a [:error :data :missing])))))

(deftest a-silent-sensor-leaves-the-run-unmeasured
  (let [a (witness/measure planned [{:sensor/id :sensor/route :sensor/status :ok}
                                    {:sensor/id :sensor/persisted :sensor/status :missing}])]
    (is (= :unmeasured (answer/outcome a)))
    (is (= [:sensor/persisted] (get-in a [:error :data :missing])))))
