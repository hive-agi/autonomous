(ns autonomous.acceptance.planos-fixture
  "The pinned Planos slice, as DECLARED data, transcribed from the verified
   receipts at funeraria .artifacts/fun-core-20261128/plans/
   {planos-action-graph.edn,combined/office-entry.edn,
    combined/office-writer.edn,combined/funeral-agent-denial.edn}.

   Nothing here is derived from a run's outcome: the expectations are what the
   receipts DECLARE (201 on create, 200 on update, 204 on delete, 404 after
   delete), and the test asserts the generator reproduces them, not that the
   generator agrees with whatever the run happened to print.

   Two cases, deliberately separate:
     - :case/escritorio-write  the writer persona, which the authority grants
                               WRITE_REFERENCE, exercises the real routes.
     - :case/agentes-denied    the agent persona, which the authority excludes,
                               reaches no catalog and mutates nothing. The app
                               still DECLARES the controls there — the persona
                               is refused by the authority, not by the app
                               withholding its own UI.

   Every key is namespaced here, which is the canonical spelling the compiler
   reads. It is what makes `update-in` against a declared path in a test edit
   the data the compiler actually sees.")

;; =============================================================================
;; Two independent revisions, never conflated
;; =============================================================================

(def wire
  "The Proto-derived DomainSpec anchor for the reference domain.

   This is a SECOND compile anchor with its own revision: the generated
   funeraria/domain/generated/reference.cljc declares :domain/version \"0.1.0\"
   for :reference/v1, and its :operations map is keyed by the RPC name. That
   wire revision is NOT the auth registry revision — a group can be created
   against wire v0.1.0 while the authority contract sits at 1.28.0. Keeping
   them apart is the point: a change in who may write must not look like a
   change in what a write is."
  {:domain/id      :reference/v1
   :domain/version "0.1.0"
   :operations    {:list-groups {:output :reference.v1/list-groups-response
                                 :signature [:reference.v1/list-groups-request]}
                   :create-group {:output :reference.v1/group}
                   :get-group   {:output :reference.v1/get-group-response
                                 :signature [:reference.v1/get-group-request]}}
   :types         {:reference.v1/group
                   {:closed? true
                    :fields  [:id :code :name :description :active
                              :created-at :updated-at]}}})

(def reliance
  "The AUTHORITY contract this slice is pinned to.

   The identifiers are PROJECTED from the existing authority —
   libs/auth-contract/resources/authz_contract/contract.edn, whose registry is
   at 1.28.0 and which grants WRITE_REFERENCE to escritorio and withholds it
   from agentes. The generator consumes these role/permission IDs as INPUT; it
   keeps no permission table of its own and invents no constants."
  {:contract/version         "1.28.0"
   :contract/known-revisions ["1.28.0"]
   :contract/operation       :reference.v1/create-group
   :contract/grants          {:escritorio #{:perm/WRITE_REFERENCE}
                              :agentes    #{}}})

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
  "The four routes sisf-reference actually serves, with their handler QNs."
  [{:route/method :get    :route/template "/api/reference/groups"
    :route/handler 'sisf-reference.internal.presentation/Handlers.ListGroups}
   {:route/method :post   :route/template "/api/reference/groups"
    :route/handler 'sisf-reference.internal.presentation/Handlers.CreateGroup}
   {:route/method :put    :route/template "/api/reference/groups/{id}"
    :route/handler 'sisf-reference.internal.presentation/Handlers.UpdateGroup}
   {:route/method :delete :route/template "/api/reference/groups/{id}"
    :route/handler 'sisf-reference.internal.presentation/Handlers.DeleteGroup}])

(def ^:private handler
  {:create 'sisf-reference.internal.presentation/Handlers.CreateGroup
   :update 'sisf-reference.internal.presentation/Handlers.UpdateGroup
   :delete 'sisf-reference.internal.presentation/Handlers.DeleteGroup
   :read   'sisf-reference.internal.presentation/Handlers.ListGroups})

(def ^:private status
  {:create {:expect/method :post :expect/status 201}
   :update {:expect/method :put :expect/status 200}
   :delete {:expect/method :delete :expect/status 204}
   :read   {:expect/method :get :expect/status 200}})

(def ^:private obls
  {:create [:route-answered :effect-written :readback-independent]
   :update [:route-answered :effect-written :readback-independent]
   :delete [:route-answered :effect-deleted :readback-absent]
   :read   [:route-answered :readback-independent]})

(defn binding
  "One declared write against the Planos collection.

   This is the repetition the declarations actually carry: the base path, the
   contract pair, the handler the route is served by, the declared status and
   the obligations an effect must discharge are the same for every write and
   differ only by effect, control, dispatch and form. Spelling them once here
   is what lets the two workflows below read as intent."
  [{:keys [id effect form control dispatch]}]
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
                                 :read   [:catalogos/catalogo]
                                 [:catalogos/enviar]))
   :binding/base-path      "/api/reference/groups"
   :binding/form           form
   :binding/effect         effect
   :binding/expect         (get status effect)
   :binding/expect-handler (get handler effect)
   :binding/obligations    (get obls effect)
   :binding/contract       {:contract/operation (:contract/operation reliance)
                            :contract/revision  (:contract/version reliance)}})

(defn check
  "A check on `step` for `obligation`. The step goes into the identity."
  [step obligation]
  {:check/step step :check/obligation obligation})

(defn step
  "A declared step: its name, its binding, and the checks it must discharge."
  [name binding & checks]
  {:step/name name :step/binding binding :checks (vec checks)})

(def writer-workflow
  "The writer case: create, then edit, then delete — the three writes the
   office-writer receipt exercised end to end."
  {:workflow/id      :wf/planos-write
   :workflow/version "1"
   :workflow/contract {:contract/version "1.28.0"}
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
            (binding {:id :op/create :effect :create :form nil})
            (check :create :route-answered))
      (step :update
            (binding {:id :op/update :effect :update
                      :form {:id "34ad904f-50f0-4380-af42-05e32115246a"
                             :name "PGS-combined-20261128212756-Plano"
                             :description "Descrição revisada em homologação"}})
            (check :update :effect-written))
      (step :delete
            (binding {:id :op/delete :effect :delete
                      :form {:id "34ad904f-50f0-4380-af42-05e32115246a"}})
            (check :delete :effect-deleted))]}]})

(def denial-workflow
  "The denial case: the agentes persona reaches no catalog at all.

   The app still DECLARES all four controls — the point is that the authority
   withholds the persona, not that the UI is absent. The receipt records seven
   refused actions, zero reference mutation requests, HTTP unchanged and
   Postgres unchanged."
  {:workflow/id      :wf/planos-denial
   :workflow/version "1"
   :workflow/contract {:contract/version "1.28.0"}
   :workflow/context {:contract reliance}
   :workflow/app {:app/controls controls :app/routes routes :app/transitions transitions}
   :workflow/cases
   [{:case/id      :case/agentes-denied
     :case/persona :agentes
     :case/intent  :intent/denial
     :case/expects {:route-answered {:expect/refusal "not-available"}}
     :case/steps
     [(step :select
            (-> (binding {:id :op/denied-select :effect :read :form nil})
                ;; the authority refuses this persona, so the DECLARED outcome
                ;; is a refusal, not a status — never inferred from a count
                (assoc :binding/expect {:expect/refusal "not-available"}))
            (check :select :route-answered))]}]})
