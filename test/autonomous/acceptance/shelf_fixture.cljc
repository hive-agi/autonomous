(ns autonomous.acceptance.shelf-fixture
  "The shelves of an invented library catalog, as DECLARED data.

   Three anchors are deliberately kept apart here, because conflating them is
   exactly how a generated suite comes to assert a contract that does not
   exist:

     1. the APP declaration  - controls, dispatches and served routes. This is
                               the application's own vocabulary and is declared
                               here, because nothing else owns it.
     2. the WIRE artifact    - the DomainSpec file. It is NOT transcribed:
                               `wire-pin` names its identity and digest, and
                               the test reads the file through
                               autonomous.acceptance.artifact. An operation
                               this fixture lists that the artifact does not
                               export is a wire gap, and the compiler refuses
                               it rather than planning it.
     3. the AUTHORITY        - the authority projection. Also not
                               transcribed: `authz-pin` names its revision and
                               digest, and the capability of a persona is
                               DERIVED from the projection's own composites.
                               A fixture that listed WRITE_CATALOG holders by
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
  "Identity of the DomainSpec this slice is written against,
   test/fixtures/acceptance/catalog_spec.edn.

   The digest is what makes a checkout difference a named refusal: the wrong
   artifact is a different contract, never a new normal."
  {:artifact/sha256       "7d0354f7160a9d502237743720f7a514fce2dc1e39b6bfadf93f1ed241d1abd7"
   :artifact/wire-id      :catalog/v1
   :artifact/wire-version "0.1.0"
   :artifact/format       :domain-spec/edn})

(def authz-pin
  "Identity of the authority projection this slice is written against,
   test/fixtures/acceptance/authority.edn: registry 2.4.0, schema 1.0. A later
   edition, 2.5.0, lies beside it; both numbers are recorded so the drift is
   visible instead of silently re-baselined."
  {:artifact/sha256            "c209f2927e28a139efcc39d59b887c0842d2e815825d14e24a67a06f82b23be7"
   :artifact/registry-version  "2.4.0"
   :artifact/schema-version    "1.0"
   :artifact/current-version   "2.5.0"})

;; =============================================================================
;; The app declaration
;; =============================================================================

(def controls
  "The four controls of the shelf page."
  {:shelf/open   {:control/label "Shelves"   :control/dispatch [:catalog/open]}
   :shelf/add    {:control/label "Add"       :control/dispatch [:catalog/submit]}
   :shelf/save   {:control/label "Save"      :control/dispatch [:catalog/submit]}
   :shelf/remove {:control/label "Take down" :control/dispatch [:catalog/take-down]}})

(def transitions
  "Where each dispatch ends."
  {:catalog/open      {:transition/http [{:method :get :path "/api/catalog/shelves"}]}
   :catalog/submit    {:transition/http [{:method :post :path "/api/catalog/shelves"}
                                         {:method :put  :path "/api/catalog/shelves/{id}"}]}
   :catalog/take-down {:transition/http [{:method :delete :path "/api/catalog/shelves/{id}"}]}})

(def routes
  "The routes the invented catalog service serves, with their handler QNs.

   These are the APP's served routes, which is a different document from the
   wire artifact: a route says where a request lands, the DomainSpec says which
   domain operation exists."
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

(def reliance
  "The AUTHORITY revision this slice is pinned to, and nothing else.

   No grants table: who holds what is DERIVED from the projection the compile
   reads (autonomous.acceptance.authority), so this file cannot disagree with
   it. Only the revision anchor lives here."
  {:contract/version         "2.4.0"
   :contract/known-revisions ["2.4.0"]})

(def ^:private handler
  {:create 'larkfield-catalog.http/Handlers.CreateShelf
   :update 'larkfield-catalog.http/Handlers.UpdateShelf
   :delete 'larkfield-catalog.http/Handlers.DeleteShelf
   ;; a read of the collection addresses the collection: ListShelves, not
   ;; GetShelf, which takes an id the collection path does not carry
   :read   'larkfield-catalog.http/Handlers.ListShelves})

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
   against it. Two of the three mutation claims are false for catalog/v1
   v0.1.0 - it exports GetShelf and ListShelves and no mutation at all - which
   is the gap this slice measures rather than papers over."
  {:create :catalog.v1/create-shelf
   :update :catalog.v1/update-shelf
   :delete :catalog.v1/delete-shelf
   :read   :catalog.v1/get-shelf})

(defn action-binding
  "One declared write against the shelf collection.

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
                                 :create :shelf/add
                                 :update :shelf/save
                                 :delete :shelf/remove
                                 :read   :shelf/open))
   :binding/dispatch       (or dispatch
                               (case effect
                                 :delete [:catalog/take-down]
                                 [:catalog/open]))
   :binding/base-path      "/api/catalog/shelves"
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
  "The writer case: create, then edit, then delete - three writes.

   Compiled WITHOUT a wire anchor this plans as declared, which is the legacy
   behaviour a caller that supplies no artifact keeps. Compiled WITH the
   catalog/v1 v0.1.0 anchor it is refused at the first step, because that
   artifact declares no create-shelf: the case cannot be planned against a
   contract the wire does not export."
  {:workflow/id      :wf/shelf-write
   :workflow/version "1"
   :workflow/contract {:contract/version "2.4.0"}
   :workflow/context {:contract reliance}
   :workflow/app {:app/controls controls :app/routes routes :app/transitions transitions}
   :workflow/cases
   [{:case/id      :case/librarian-write
     :case/persona :librarian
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
                             :form {:id "0b5e11f0-0000-4000-8000-000000000003"
                                    :name "Atlases, east wall"
                                    :description "Maps \u2014 \u00e9dition fa\u00e7ade"}})
            (check :update :effect-written))
      (step :delete
            (action-binding {:id :op/delete :effect :delete
                             :form {:id "0b5e11f0-0000-4000-8000-000000000003"}})
            (check :delete :effect-deleted))]}]})

(defn- http-action-binding [action operation]
  (-> (action-binding (assoc action :dispatch [:catalog/submit]))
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
                                     :authority {:authority/persona :librarian
                                                 :authority/capability :perm/WRITE_CATALOG}}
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
         :workflow/id :wf/shelf-native-write
         :workflow/cases
         [{:case/id :case/librarian-write
           :case/persona :librarian
           :case/intent :intent/write
           :case/steps [(browser-write-step :create "createShelf" origin nil create-value)
                        (browser-write-step :update "updateShelf" origin update-form
                                            (dissoc update-form :id))]}]))

(defn native-direct-denial-workflow
  "Declare an authenticated direct edit by a persona missing WRITE_CATALOG."
  [origin update-form]
  (let [expect {:expect/status 403 :expect/refusal "capability-denied"}
        action (-> (http-action-binding {:id :op/denied-update :effect :update :form update-form
                                         :authority {:authority/persona :volunteer
                                                     :authority/capability :perm/WRITE_CATALOG
                                                     :authority/expect :denied}}
                                        "updateShelf")
                   (assoc :binding/expect (assoc expect :expect/method :put)))]
    (assoc writer-workflow
           :workflow/id :wf/shelf-native-denial
           :workflow/cases
           [{:case/id :case/volunteer-denied-update
             :case/persona :volunteer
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

   :catalog.v1/get-shelf is in catalog/v1 v0.1.0, so this plans with the
   anchor supplied. It is the positive half of the same check: the compiler is
   not refusing mutations out of hand, it is reading the artifact."
  {:workflow/id      :wf/shelf-read
   :workflow/version "1"
   :workflow/contract {:contract/version "2.4.0"}
   :workflow/context {:contract reliance}
   :workflow/app {:app/controls controls :app/routes routes :app/transitions transitions}
   :workflow/cases
   [{:case/id      :case/librarian-read
     :case/persona :librarian
     :case/intent  :intent/read
     :case/expects {:route-answered {:expect/status 200}}
     :case/steps
     [(step :select
            (action-binding {:id :op/read :effect :read
                             :form {:id "0b5e11f0-0000-4000-8000-000000000003"}
                             :operation :catalog.v1/get-shelf
                             :authority {:authority/persona :librarian
                                         :authority/capability :perm/READ_CATALOG}})
            (check :select :route-answered))]}]})

(def denial-workflow
  "The denial case: the volunteer persona reaches no catalog at all.

   The app still DECLARES all four controls - the point is that the authority
   withholds the persona, not that the UI is absent.

   `:perm/READ_CATALOG` is the capability the step needs, and in registry
   2.4.0 the volunteer composite does not carry it while the librarian one
   does. That is a fact projected from the artifact, not a table kept here."
  {:workflow/id      :wf/shelf-denial
   :workflow/version "1"
   :workflow/contract {:contract/version "2.4.0"}
   :workflow/context {:contract reliance}
   :workflow/app {:app/controls controls :app/routes routes :app/transitions transitions}
   :workflow/cases
   [{:case/id      :case/volunteer-denied
     :case/persona :volunteer
     :case/intent  :intent/denial
     :case/expects {:route-answered {:expect/refusal "not-available"}}
     :case/steps
     [(step :select
            (-> (action-binding {:id :op/denied-select :effect :read
                                 :form {:id "0b5e11f0-0000-4000-8000-000000000003"}
                                 :operation :catalog.v1/get-shelf})
                ;; This step declares NO :authority requirement, and that is the
                ;; point: the denial is the declared OUTCOME (the persona is
                ;; refused at run time), not a capability the step needs to
                ;; compile. Declaring the capability here would make the
                ;; compiler refuse the very case whose job is to record the
                ;; refusal. That volunteer holds no READ_CATALOG is proven
                ;; separately, from the projection itself.
                (assoc :binding/expect {:expect/refusal "not-available"}))
            (check :select :route-answered))]}]})
