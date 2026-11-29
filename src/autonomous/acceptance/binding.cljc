(ns autonomous.acceptance.binding
  "Compile an app-owned action declaration into a RESOLVED operation.

   The application owns the vocabulary: which human control a persona can
   reach (`:control/*`), which dispatch that control fires, which HTTP route
   the dispatch ends at, and which domain operation the route belongs to. An
   acceptance case is not hand-written from that; it is derived, and every
   derivation that cannot be completed is a named refusal rather than a
   quietly weakened plan.

   Two rules the compiler enforces, because both are ways a generated suite
   lies:

     1. An expectation is DECLARED, never observed. This namespace never sees
        a trace; `:binding/expect` is copied through verbatim.
     2. Form state selects the route. `:catalogos/enviar` is one dispatch
        behind two controls: from no form it CREATES (POST on the collection),
        from a filled form it UPDATES (PUT on the record). A binding that
        declares PUT while carrying no form state has no id to put to, and is
        a `:contradictory-binding`, not a plan.

   Pure. Data in, `autonomous.domain.answer` out."
  (:require [autonomous.acceptance.authority :as authority]
            [autonomous.acceptance.wire :as wire]
            [autonomous.domain.answer :as answer]
            [clojure.string :as str]))

;; =============================================================================
;; Effect, and the obligations it must discharge
;; =============================================================================

(def effects
  "The effects a catalog control expresses and the HTTP shape each reaches.
   `:suffix` names the form field whose value is the last path segment; nil
   addresses the collection."
  {:create {:effect/method :post   :effect/suffix nil}
   :update {:effect/method :put    :effect/suffix :id}
   :delete {:effect/method :delete :effect/suffix :id}
   :read   {:effect/method :get    :effect/suffix nil}})

(def obligations
  "What each effect must discharge. A case that claims a write without these
   is measuring the click, not the effect."
  {:create [:route-answered :effect-written :readback-independent]
   :update [:route-answered :effect-written :readback-independent]
   :delete [:route-answered :effect-deleted :readback-absent]
   :read   [:route-answered :readback-independent]})

(def new-form-markers
  "What an application writes in a form slot to mean `a record that does not
   exist yet`. The Planos app names that form \"novo\"; nil is the same
   statement. Both are a NEW record, and both reach :create."
  #{nil "novo" :novo :form/new})

(defn new-form?
  "Is `form` the app's new-record form? See `new-form-markers`."
  [form]
  (contains? new-form-markers form))

(defn form-effect
  "The effect `form` reaches on its own.

   A new-record form has nothing yet to address, so a save CREATES. A form
   carrying `:id` addresses an existing record, so a save UPDATES. Anything
   else is unaddressable, and no effect covers it."
  [form]
  (cond
    (new-form? form)                     :create
    (and (map? form) (some? (:id form))) :update
    :else                                nil))

(defn form-state [form]
  (if (new-form? form) :form/new :form/existing))

(defn form-agrees?
  "Does `form` carry what `effect` needs to address its route?

   `form-effect` answers what a SAVE does — create or update — because one
   dispatch reaches both and only the form tells them apart. Delete and read
   are separate controls with their own dispatches, so they are not derived
   from a save's form state; they simply need an addressed record (:delete) or
   nothing at all (:read). Holding all four to the create/update split would
   refuse every delete, which is a plan the app really serves."
  [effect form]
  (case effect
    (:create :update) (= effect (form-effect form))
    :delete           (and (map? form) (some? (:id form)))
    :read             true
    false))

(defn form-defect
  "Why `form` cannot reach `effect`, or nil when it can."
  [effect form]
  (when-not (form-agrees? effect form)
    {:from-form {:effect (form-effect form) :state (form-state form)}
     :declared  {:effect effect}
     :needs     (case effect
                  :create :form/new
                  :update :form/existing
                  :delete :form/existing
                  :read   :form/any)}))

;; =============================================================================
;; Route templates
;; =============================================================================

(defn- segments [path]
  (into [] (remove str/blank?) (str/split (str path) #"/")))

(defn- param-segment? [s]
  (boolean (re-matches #"\{[^}/]+\}" s)))

(defn- param-name [s]
  (keyword (subs s 1 (dec (count s)))))

(defn template-path
  "The served template of a route: `:route/template`, else `:route/path`."
  [route]
  (or (:route/template route) (:route/path route)))

(defn match-template
  "The params concrete `path` supplies for `template`, or nil when it does not
   match. A `{name}` segment matches any single non-blank segment."
  [template path]
  (let [ts (segments template)
        ps (segments path)]
    (when (= (count ts) (count ps))
      (reduce (fn [acc [t p]]
                (cond
                  (nil? acc)         (reduced nil)
                  (param-segment? t) (if (str/blank? p) (reduced nil)
                                         (assoc acc (param-name t) p))
                  (= t p)            acc
                  :else              (reduced nil)))
              {} (map vector ts ps)))))

;; =============================================================================
;; Resolution
;; =============================================================================

(defn served-route
  "The served route answering `method` at `path`, carrying the concrete `path`
   it matched, or nil."
  [routes method path]
  (some (fn [r]
          (when (and (= method (:route/method r))
                     (match-template (template-path r) path))
            (assoc r :route/path path)))
        routes))

(defn- addressed-path
  "The concrete path an effect addresses: `base` plus the form field the effect
   names as its suffix. nil when the field is absent — a half-rendered path."
  [base effect form]
  (let [suffix (:effect/suffix (get effects effect))
        tail   (when suffix (get form suffix))]
    (cond
      (nil? suffix)             base
      (some? tail)              (str (str/replace base #"/+$" "") "/" tail)
      :else                     nil)))

(defn- transition-for [ctx dispatch]
  (get (:transitions ctx) (first dispatch)))

(defn- known-revisions [contract]
  (into [(:contract/version contract)] (:contract/known-revisions contract)))

(defn- contract-unknown? [ctx revision]
  (when-let [c (:contract ctx)]
    (not (contains? (set (known-revisions c)) revision))))

(defn- bad-obligations
  "Declared obligations that the effect cannot discharge, and required ones the
   declaration omits."
  [effect declared]
  (let [required (set (get obligations effect))
        got      (set declared)]
    {:unknown  (vec (sort (remove required got)))
     :missing  (vec (sort (remove got required)))}))

(defn- wire-defect
  "Why the operation `binding` names is absent from the wire inventory `ctx`
   carries, or nil.

   nil for a `ctx` with no inventory: that caller supplies no anchor, and a
   membership rule cannot be applied to a document it never saw. A binding that
   names no operation is likewise not gated - stating the wire is the
   application's choice, and this compiler will not invent one."
  [ctx binding]
  (when-let [inv (:wire ctx)]
    (let [op (get-in binding [:binding/contract :contract/operation])]
      (when (and op (not (wire/declared? inv op)))
        {:want     op
         :wire     (wire/format-line inv)
         :declared (wire/readable-set inv)}))))

(def ^:private authority-refusals
  "The refusal type each authority defect becomes. Kept distinct because the
   repairs differ: no anchor is a wiring mistake, no projection is a stale
   artifact, an unknown persona is a typo, and :authority-refused is the
   authority doing its job."
  {:no-authority-anchor     :no-authority-anchor
   :no-authority-projection :no-authority-projection
   :unknown-persona         :unknown-persona
   :not-granted             :authority-refused})

(defn- authority-defect
  "Why the authority `ctx` carries cannot discharge the capability `binding`
   declares, or nil.

   nil when the binding declares no `:binding/authority` requirement, which is
   what keeps a legacy caller working exactly as it did: this compiler checks a
   DECLARED requirement and never guesses which capability an effect needs.

   A binding that DOES declare one is a specific declaration that lacks the
   authority to back it, so an absent projection is refused as
   :no-authority-anchor rather than quietly passing."
  [ctx binding]
  (when-let [req (:binding/authority binding)]
    (authority/defect (:authority ctx) req)))

(defn resolve-binding
  "Resolve `binding` against the app declaration `ctx` into a plan operation,
   or a refusal naming exactly what is missing.

   `ctx` is {:controls {control-id decl} :routes [served route]
             :transitions {event transition} :contract anchor-or-nil}.

   The binding DECLARES, and this checks rather than infers:

     :binding/id          stable operation identity
     :binding/case        the case it belongs to
     :binding/step        the ordered step it occupies
     :binding/control     the human control a persona reaches
     :binding/dispatch    the event that control fires
     :binding/base-path   the collection path the effect addresses
     :binding/form        nil for a new record, {:id ...} for an existing one
     :binding/effect      :create :update :delete :read
     :binding/tool        the app-owned typed tool spec
     :binding/expect      the declared expectation (never observed)
     :binding/obligations what the effect must discharge
     :binding/contract    {:contract/operation op :contract/revision ver}"
  [ctx binding]
  (let [{:keys [controls routes transitions contract]} ctx
        ;; namespaced keys, spelled out: `binding/id` in a destructuring
        ;; position binds the UNQUALIFIED :id, silently reading nil
        id          (:binding/id binding)
        control     (:binding/control binding)
        dispatch    (:binding/dispatch binding)
        form        (:binding/form binding)
        effect      (:binding/effect binding)
        tool        (:binding/tool binding)
        declared    (:binding/expect binding)
        revision    (get-in binding [:binding/contract :contract/revision])
        want-method (get effects effect)
        form-effect* (form-effect form)]
    (cond
      (nil? id)
      (answer/refusal :unsupplied-identity
                      "a binding must carry :binding/id" {:binding binding})

      (not (contains? (or controls {}) control))
      (answer/refusal :missing-control
                      (str "control " (pr-str control) " is not declared by this"
                           " application; a case built on it would click nothing")
                      {:want     control
                       :declared (vec (sort (keys (or controls {}))))})

      (nil? effect)
      (answer/refusal :unsupplied-effect
                      "a binding must declare :binding/effect" {:binding/id id})

      (nil? want-method)
      (answer/refusal :unknown-effect
                      (str (pr-str effect) " is not an effect this compiler knows")
                      {:want effect :known (vec (sort (keys effects)))})

      (form-defect effect form)
      (answer/refusal :contradictory-binding
                      (str "the binding declares " (name effect)
                           " but its form state (" (name (form-state form))
                           ") cannot reach it")
                      (form-defect effect form))

      (nil? declared)
      (answer/refusal :unsupplied-expectation
                      (str "operation " (pr-str id) " declares no expectation; a"
                           " generated case must not read its expected outcome off"
                           " the run it is judging")
                      {:binding/id id :obligations (vec (:binding/obligations binding []))})

      (nil? revision)
      (answer/refusal :unsupplied-contract
                      "a binding must name the contract revision it is written against"
                      {:binding/id id})

      (contract-unknown? ctx revision)
      (answer/refusal :unknown-contract-version
                      (str "contract revision " (pr-str revision)
                           " is not the version this slice is pinned to")
                      {:want  revision
                       :pinned (:contract/version contract)
                       :known (known-revisions contract)})

      ;; the DECLARED operation must exist in the wire this compile was given.
      ;; A missing mutation is its own refusal: the artifact exports a narrower
      ;; surface than the case asserts, which is a contract gap and not a
      ;; malformed binding.
      (wire-defect ctx binding)
      (let [{:keys [want wire declared]} (wire-defect ctx binding)]
        (answer/refusal :wire-operation-undeclared
                        (str "the wire " (pr-str (:wire/id wire)) " v" (:wire/version wire)
                             " declares no operation " (pr-str want)
                             "; the case would assert a wire that does not exist")
                        {:want want :wire wire :declared declared}))

      ;; and the authority must actually hold the capability declared. Derived
      ;; from the projection's own composites, never from a table here.
      (authority-defect ctx binding)
      (let [d (authority-defect ctx binding)]
        (answer/refusal (get authority-refusals (:reason d) :authority-refused)
                        (str "the authority cannot discharge "
                             (pr-str (:authority/capability (:want d)))
                             " for persona " (pr-str (:authority/persona (:want d)))
                             " (" (name (:reason d)) ")")
                        (assoc d :binding/id id)))

      :else
      (let [declared-obs (:binding/obligations binding)
            bad          (bad-obligations effect declared-obs)
            path         (addressed-path (:binding/base-path binding) effect form)
            method       (:effect/method want-method)
            route        (when path (served-route routes method path))]
        (cond
          (seq (:unknown bad))
          (answer/refusal :undeclared-obligation
                          (str "effect " (name effect) " cannot discharge "
                               (pr-str (:unknown bad)))
                          {:effect effect :unknown (:unknown bad)})

          (seq (:missing bad))
          (answer/refusal :unwitnessed
                          (str "the declaration omits obligations " (pr-str (:missing bad))
                               " that a " (name effect) " must discharge")
                          {:effect effect :missing (:missing bad)
                           :declared declared-obs})

          (nil? path)
          (answer/refusal :unsupplied-identity
                          (str "effect " (name effect) " addresses the form field "
                               (pr-str (:effect/suffix want-method))
                               ", which the binding does not carry")
                          {:effect effect :form (or form {})})

          (nil? route)
          (answer/refusal :route-not-served
                          (str "the service serves no " (name method)
                               " at " (pr-str path))
                          {:want  {:method method :path path}
                           :served (mapv (juxt :route/method template-path) routes)
                           :transition (transition-for ctx dispatch)})

          (and (:binding/expect-handler binding)
               (not= (:route/handler route) (:binding/expect-handler binding)))
          (answer/refusal :wrong-handler
                          (str "the route " (pr-str path) " is served by "
                               (pr-str (:route/handler route)) ", not by the"
                               " handler the binding declares")
                          {:want  (:binding/expect-handler binding)
                           :served (:route/handler route)
                           :route {:method method :path path}})

          :else
          (answer/ok
           (cond-> {:op/id          id
                    :op/case        (:binding/case binding)
                    :op/step        (:binding/step binding)
                    :op/control     control
                    :op/dispatch    dispatch
                    :op/form-state  (form-state form)
                    ;; args come from a MAP form only: the new-record form is
                    ;; the string "novo", and taking it for a collection
                    ;; would walk its characters
                    :op/args        (if (map? form)
                                      (not-empty (into {} (remove (comp nil? val)) form))
                                      {})
                    :op/effect      effect
                    :op/route       route
                    :op/contract    (:binding/contract binding)
                    :op/obligations (vec declared-obs)
                    :op/expect      declared}
             tool (assoc :op/tool tool))))))))
