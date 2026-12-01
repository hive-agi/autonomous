(ns autonomous.acceptance.planos-fixture
  "The pinned Planos slice, as DECLARED data.

   Three anchors are deliberately kept apart here, because conflating them is
   exactly how a generated suite comes to assert a contract that does not
   exist:

     1. the APP declaration  - controls, dispatches and served routes. This is
                               the application's own vocabulary and is declared
                               here, because nothing else owns it.
     2. the WIRE artifact    - the released DomainSpec. It is NOT transcribed:
                               `wire-pin` names its identity and digest, and
                               the test reads the real file through
                               autonomous.acceptance.artifact. An operation
                               this fixture lists that the artifact does not
                               export is a wire gap, and the compiler refuses
                               it rather than planning it.
     3. the AUTHORITY        - the authz-contract projection. Also not
                               transcribed: `authz-pin` names its revision and
                               digest, and the capability of a persona is
                               DERIVED from the projection's own composites.
                               A fixture that listed WRITE_REFERENCE holders by
                               hand would re-introduce the duplicate this slice
                               exists to remove.

   A fourth thing is declared and never derived: the EXPECTATION (201 on
   create, 200 on update, 204 on delete, 404 after delete). A generated case
   must not read its expected outcome off the run it is judging.

   The unqualified helper is `action-binding`, not `binding`: a local named
   `binding` shadows `clojure.core/binding` and a ClojureWasm host that loads
   this file treats the call site as the core special form. It is a plain data
   constructor, so it has no business carrying a core name.")

;; =============================================================================
;; The two artifacts, by identity only
;; =============================================================================

(def wire-pin
  "Identity of the released DomainSpec this slice is written against.

   funeraria-domain-spec v0.9.0, commit 2cf9540c14cc26520042a9ea1bf3c8b556d3486b,
   modules/reference/src-generated/funeraria/domain/generated/reference.cljc.

   The digest is what makes a checkout difference a named refusal: the wrong
   artifact is a different contract, never a new normal."
  {:artifact/sha256       "e083babd8f3490bd20a7c2bf8dcf1e8b57cbc65a3cbb755888476ae95d2ef8dd"
   :artifact/wire-id      :reference/v1
   :artifact/wire-version "0.1.0"
   :artifact/format       :domain-spec/edn
   :artifact/revision     "funeraria-domain-spec@v0.9.0"
   :artifact/commit       "2cf9540c14cc26520042a9ea1bf3c8b556d3486b"})

(def authz-pin
  "Identity of the authz-contract projection this slice is written against.

   registry 1.27.0, schema 1.0, as projected at auth-contract commit
   b37504f (feat(contract): projecao do registry 1.27.0 com o alias
   /NotasFalecimento). The checkout has since moved to 1.28.0; both numbers are
   recorded so the drift is visible instead of silently re-baselined."
  {:artifact/sha256            "89e2b47f454cfb6a08f29fdc659ca498601fd6ba6e5201eba405da96b993d4ad"
   :artifact/registry-version  "1.27.0"
   :artifact/schema-version    "1.0"
   :artifact/revision          "auth-contract@b37504f"
   :artifact/commit            "b37504f"
   :artifact/current-version   "1.28.0"})

;; =============================================================================
;; The app declaration
;; =============================================================================

(def controls
  "The four controls planos-action-graph.edn records on :page/catalogos."
  {:planos/selecionar {:control/label "Planos"    :control/dispatch [:catalogos/catalogo]}
   :planos/cadastrar  {:control/label "Cadastrar" :control/dispatch [:catalogos/enviar]}
   :planos/salvar     {:control/label "Salvar"    :control/dispatch [:catalogos/enviar]}
   :planos/excluir    {:control/label "Excluir"   :control/dispatch [:reference/delete-groups]}})

(def transitions
  "Where each dispatch ends, from the graph's :events + :routes."
  {:catalogos/catalogo      {:transition/http [{:method :get :path "/api/reference/groups"}]}
   :catalogos/enviar        {:transition/http [{:method :post :path "/api/reference/groups"}
                                               {:method :put  :path "/api/reference/groups/{id}"}]}
   :reference/delete-groups {:transition/http [{:method :delete :path "/api/reference/groups/{id}"}]}})

(def routes
  "The routes sisf-reference serves, with their handler QNs.

   These are the APP's served routes, which is a different document from the
   wire artifact: a route says where a request lands, the DomainSpec says which
   domain operation exists. The office-writer receipt recorded POST
   /api/reference/groups answering 201 at sisf-reference
   cd5eb3047030fca32eef5f7d8d1e81f60270161f; the primary checkout mounts the
   GET routes and its OpenAPI advertises createGroup. That difference is pin
   drift on the route document and is recorded, not resolved here."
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

(def reliance
  "The AUTHORITY revision this slice is pinned to, and nothing else.

   No grants table: who holds what is DERIVED from the projection the compile
   reads (autonomous.acceptance.authority), so this file cannot disagree with
   it. Only the revision anchor lives here."
  {:contract/version         "1.27.0"
   :contract/known-revisions ["1.27.0"]})

(def ^:private handler
  {:create 'sisf-reference.internal.presentation/Handlers.CreateGroup
   :update 'sisf-reference.internal.presentation/Handlers.UpdateGroup
   :delete 'sisf-reference.internal.presentation/Handlers.DeleteGroup
   ;; a read of the collection addresses the collection: ListGroups, not
   ;; GetGroup, which takes an id the collection path does not carry
   :read   'sisf-reference.internal.presentation/Handlers.ListGroups})

(def ^:private expected
  {:create {:expect/method :post :expect/status 201}
   :update {:expect/method :put :expect/status 200}
   :delete {:expect/method :delete :expect/status 204}
   :read   {:expect/method :get :expect/status 200}})

(def ^:private obls
  {:create [:route-answered :effect-written :readback-independent]
   :update [:route-answered :effect-written :readback-independent]
   :delete [:route-answered :effect-deleted :readback-absent]
   :read   [:route-answered :readback-independent]})

(def ^:private wire-ops
  "The wire operation each effect is declared against.

   These are CLAIMS about the released artifact, and the compiler checks them
   against it. Two of the three mutation claims are false for reference/v1
   v0.1.0 - it exports GetGroup and ListGroups and no mutation at all - which
   is the gap this slice measures rather than papers over."
  {:create :reference.v1/create-group
   :update :reference.v1/update-group
   :delete :reference.v1/delete-group
   :read   :reference.v1/get-group})

(defn action-binding
  "One declared write against the Planos collection.

   The repetition the declarations carry is real: the base path, the authority
   revision, the handler the route is served by, the declared status and the
   obligations an effect must discharge are the same for every write and differ
   only by effect, control, dispatch and form. Spelling them once here is what
   lets the workflows below read as intent.

   `:operation` overrides the declared wire operation and `:authority` (a map
   of :authority/persona + :authority/capability) DECLARES the capability the
   step needs. Both are opt-in: a binding that names neither is gated on
   neither, which is the legacy shape a plain declaration keeps."
  [{:keys [id effect form control dispatch authority operation]}]
  {:binding/id             id
   :binding/control        (or control
                               (case effect
                                 :create :planos/cadastrar
                                 :update :planos/salvar
                                 :delete :planos/excluir
                                 :read   :planos/selecionar))
   :binding/dispatch       (or dispatch
                               (case effect
                                 :delete [:reference/delete-groups]
                                 [:catalogos/catalogo]))
   :binding/base-path      "/api/reference/groups"
   :binding/form           form
   :binding/effect         effect
   :binding/expect         (get expected effect)
   :binding/expect-handler (get handler effect)
   :binding/obligations    (get obls effect)
   :binding/contract       {:contract/operation (or operation (get wire-ops effect))
                            :contract/revision  (:contract/version reliance)}
   :binding/authority      authority})

(defn check
  "A check on `step` for `obligation`. The step goes into the identity."
  [step obligation]
  {:check/step step :check/obligation obligation})

(defn step
  "A declared step: its name, its binding, and the checks it must discharge."
  [name action & checks]
  {:step/name name :step/binding action :checks (vec checks)})

(def writer-workflow
  "The writer case: create, then edit, then delete - the three writes the
   office-writer receipt exercised end to end.

   Compiled WITHOUT a wire anchor this plans as declared, which is the legacy
   behaviour a caller that supplies no artifact keeps. Compiled WITH the
   reference/v1 v0.1.0 anchor it is refused at the first step, because that
   artifact declares no create-group: the case cannot be planned against a
   contract the wire does not export."
  {:workflow/id      :wf/planos-write
   :workflow/version "1"
   :workflow/contract {:contract/version "1.27.0"}
   :workflow/context {:contract reliance}
   :workflow/app {:app/controls controls :app/routes routes :app/transitions transitions}
   :workflow/cases
   [{:case/id      :case/escritorio-write
     :case/persona :escritorio
     :case/intent  :intent/write
     :case/expects {:route-answered    {:expect/status 201}
                    :effect-written    {:expect/status 200}
                    :effect-deleted    {:expect/status 204}
                    :readback-absent   {:expect/status 404}}
     :case/steps
     [(step :create
            (action-binding {:id :op/create :effect :create :form nil})
            (check :create :route-answered))
      (step :update
            (action-binding {:id :op/update :effect :update
                             :form {:id "34ad904f-50f0-4380-af42-05e32115246a"
                                    :name "PGS-combined-20261128212756-Plano"
                                    :description "Descri\u00e7\u00e3o revisada em homologa\u00e7\u00e3o"}})
            (check :update :effect-written))
      (step :delete
            (action-binding {:id :op/delete :effect :delete
                             :form {:id "34ad904f-50f0-4380-af42-05e32115246a"}})
            (check :delete :effect-deleted))]}]})

(defn- http-action-binding [action operation]
  (-> (action-binding (assoc action :dispatch [:catalogos/enviar]))
      (update :binding/contract dissoc :contract/operation)
      (assoc-in [:binding/contract :contract/openapi-operation] operation)))

(defn- http-request [action origin]
  (let [base (:binding/base-path action)
        id (get-in action [:binding/form :id])]
    {:request/method (get-in action [:binding/expect :expect/method])
     :request/origin origin
     :request/path (if id (str base "/" id) base)}))

(defn- browser-write-step
  [step-name operation origin form value]
  (let [action (http-action-binding {:id (keyword "op" (name step-name))
                                     :effect step-name :form form
                                     :authority {:authority/persona :escritorio
                                                 :authority/capability :perm/WRITE_REFERENCE}}
                                    operation)
        id (:id form)
        status (get-in action [:binding/expect :expect/status])
        target (cond-> {:readback/request (http-request action origin)
                        :readback/record-source :browser-response
                        :readback/version-precision :microseconds}
                 id (assoc :readback/record-id id))
        expect {:expect/present true :expect/value value}
        view-target (dissoc target :readback/version-precision)]
    (assoc (step step-name action
                 (assoc (check step-name :route-answered) :check/expect {:expect/status status})
                 (assoc (check step-name :readback-independent)
                        :check/expect expect :check/readback target)
                 (assoc (check step-name :app-state)
                        :check/expect expect :check/readback view-target)
                 (assoc (check step-name :rendered)
                        :check/expect expect :check/readback view-target))
           :step/capability :cap/browser)))

(defn native-browser-writer-workflow
  "Declare the HTTP writer flow. Create uses the new response identity.
   Edit addresses a separately seeded UUID and requires that UUID in its response."
  [origin create-value update-form]
  (assoc writer-workflow
         :workflow/id :wf/planos-native-write
         :workflow/cases
         [{:case/id :case/escritorio-write
           :case/persona :escritorio
           :case/intent :intent/write
           :case/steps [(browser-write-step :create "createGroup" origin nil create-value)
                        (browser-write-step :update "updateGroup" origin update-form
                                            (dissoc update-form :id))]}]))

(defn native-direct-denial-workflow
  "Declare an authenticated direct edit by a persona missing WRITE_REFERENCE."
  [origin update-form]
  (let [expect {:expect/status 403 :expect/refusal "capability-denied"}
        action (-> (http-action-binding {:id :op/denied-update :effect :update :form update-form
                                         :authority {:authority/persona :agentes
                                                     :authority/capability :perm/WRITE_REFERENCE
                                                     :authority/expect :denied}}
                                        "updateGroup")
                   (assoc :binding/expect (assoc expect :expect/method :put)))]
    (assoc writer-workflow
           :workflow/id :wf/planos-native-denial
           :workflow/cases
           [{:case/id :case/agentes-denied-update
             :case/persona :agentes
             :case/intent :intent/denial
             :case/steps
             [(assoc (step :update action
                           (assoc (check :update :route-answered) :check/expect expect)
                           (assoc (check :update :readback-independent)
                                  :check/expect {:expect/present true :expect/unchanged true}
                                  :check/readback {:readback/request (http-request action origin)
                                                   :readback/record-id (:id update-form)
                                                   :readback/record-source :before-action}))
                     :step/capability :cap/service)]}])))

(def read-workflow
  "A case whose only step names an operation the released wire DOES export.

   :reference.v1/get-group is in reference/v1 v0.1.0, so this plans with the
   anchor supplied. It is the positive half of the same check: the compiler is
   not refusing mutations out of hand, it is reading the artifact."
  {:workflow/id      :wf/planos-read
   :workflow/version "1"
   :workflow/contract {:contract/version "1.27.0"}
   :workflow/context {:contract reliance}
   :workflow/app {:app/controls controls :app/routes routes :app/transitions transitions}
   :workflow/cases
   [{:case/id      :case/escritorio-read
     :case/persona :escritorio
     :case/intent  :intent/read
     :case/expects {:route-answered {:expect/status 200}}
     :case/steps
     [(step :select
            (action-binding {:id :op/read :effect :read
                             :form {:id "34ad904f-50f0-4380-af42-05e32115246a"}
                             :operation :reference.v1/get-group
                             :authority {:authority/persona :escritorio
                                         :authority/capability :perm/READ_REFERENCE}})
            (check :select :route-answered))]}]})

(def denial-workflow
  "The denial case: the agentes persona reaches no catalog at all.

   The app still DECLARES all four controls - the point is that the authority
   withholds the persona, not that the UI is absent. The receipt records seven
   refused actions, zero reference mutation requests, HTTP unchanged and
   Postgres unchanged.

   `:perm/READ_REFERENCE` is the capability the step needs, and in registry
   1.27.0 the agentes composite does not carry it while the escritorio one
   does. That is a fact projected from the artifact, not a table kept here."
  {:workflow/id      :wf/planos-denial
   :workflow/version "1"
   :workflow/contract {:contract/version "1.27.0"}
   :workflow/context {:contract reliance}
   :workflow/app {:app/controls controls :app/routes routes :app/transitions transitions}
   :workflow/cases
   [{:case/id      :case/agentes-denied
     :case/persona :agentes
     :case/intent  :intent/denial
     :case/expects {:route-answered {:expect/refusal "not-available"}}
     :case/steps
     [(step :select
            (-> (action-binding {:id :op/denied-select :effect :read
                                 :form {:id "34ad904f-50f0-4380-af42-05e32115246a"}
                                 :operation :reference.v1/get-group})
                ;; This step declares NO :authority requirement, and that is the
                ;; point: the denial is the declared OUTCOME (the persona is
                ;; refused at run time), not a capability the step needs to
                ;; compile. Declaring the capability here would make the
                ;; compiler refuse the very case whose job is to record the
                ;; refusal. That agentes holds no READ_REFERENCE is proven
                ;; separately, from the projection itself.
                (assoc :binding/expect {:expect/refusal "not-available"}))
            (check :select :route-answered))]}]})
