(ns autonomous.re-frame.kernel
  "What the re-frame and re-frame2 adapters share: event and subscription
   tools, their codecs, the declarations Source and the app-db resource,
   built over a Host of ports. Each adapter namespace supplies only its Host,
   so neither one loads the other's re-frame. The Host contract is `Host`
   below; a third Host (another re-frame generation, a test double) is
   written from it alone.

   How an actor travels with an event is the Host's business: the kernel
   hands it over in the dispatch opts and never touches the event."
  (:require [autonomous.core :as core]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [autonomous.re-frame.model :as model]
            [autonomous.surface :as surface]
            [autonomous.thenable :as thenable]
            [malli.core :as m]
            [malli.error :as me])
  (:require-macros [autonomous.domain.answer :as answer]))

;; =============================================================================
;; The Host contract
;; =============================================================================

(def DispatchOpts
  "What a dispatch port receives besides the event. Every key is optional.
     :frame         frame-id keyword; nil is the Host's ambient frame
     :actor         who asked for the dispatch (a grant's :actor); nil is the
                    app itself. The Host carries it so the event's handlers,
                    its observer and the :autonomous/actor coeffect can see it
     :fx-overrides  {fx-id replacement} for this dispatch and the events it
                    dispatches (needs the :fx-overrides capability)
     :settle        true or {:timeout-ms :settle-window-ms}: :dispatch-sync
                    answers a thenable that resolves once the cascade the
                    event started has settled (needs the :settle capability).
                    The thenable resolves to re-frame's settle result,
                    {:ok? true ...} or {:ok? false :reason :timeout
                    :captured-epochs [...]} (see model/settle-outcome)
     :probe         true: :dispatch-sync answers the effects map the event's
                    handler returned, captured before any effect ran, so a
                    dry run (with :fx-overrides stubbing :db and the rest)
                    can say what the event asked for (needs the :probe
                    capability)"
  [:map
   [:frame {:optional true} [:maybe keyword?]]
   [:actor {:optional true} any?]
   [:fx-overrides {:optional true} [:maybe [:map-of keyword? any?]]]
   [:settle {:optional true} any?]
   [:probe {:optional true} boolean?]])

(def ReadOpts
  "What a read port receives: {:frame}, nil being the ambient frame."
  [:map [:frame {:optional true} [:maybe keyword?]]])

(def Host
  "The ports an adapter namespace supplies, as data.
     :capabilities    set of what this re-frame can do. The kernel reads it
                      in one place, `capability-refusal`:
                        :frames        app-db per frame (re-frame2)
                        :fx-overrides  DispatchOpts :fx-overrides is honoured
                        :settle        DispatchOpts :settle is honoured
                        :probe         DispatchOpts :probe is honoured
                        :declarations  :declared-tools answers the tools
                                       declared at registration
                        :tracing       start! takes :trace
                        :dev-tools     start! takes :dev?
     :adapter         optional keyword naming the adapter namespace, said in
                      a refusal of a capability it lacks
     :registered?     (fn [kind id frame]) is a handler registered
     :dispatch        (fn [event DispatchOpts]) enqueue, answer anything
     :dispatch-sync   (fn [event DispatchOpts]) run the event now; throw when
                      its handler failed
     :read-sub        (fn [query ReadOpts]) one read of a subscription
     :app-db          (fn [ReadOpts]) the app-db value
     :check-frame     (fn [frame]) throw unless frame can be used now
     :reg-fx          (fn [id handler]) register effect `id`; `handler` is
                      (fn [ctx value]), the re-frame2 shape, with ctx a map
                      that may carry :frame and :event. A Host whose
                      re-frame calls effect handlers with the value alone
                      adapts it
     :provide-actor!  (fn []) make the :autonomous/actor coeffect available,
                      by whatever means this re-frame has (see the adapter
                      namespace for how a handler asks for it)
     :declared-tools  optional (fn []) the tools declared where their event
                      or subscription is registered, under :autonomous/tool
                      in the registration metadata, as
                      [{:kind :event|:sub :id id :spec spec}]. Needs the
                      :declarations capability; `install-declared-tools!`
                      registers them"
  [:map
   [:capabilities [:set keyword?]]
   [:adapter {:optional true} keyword?]
   [:registered? fn?]
   [:dispatch fn?]
   [:dispatch-sync fn?]
   [:read-sub fn?]
   [:app-db fn?]
   [:check-frame fn?]
   [:reg-fx fn?]
   [:provide-actor! fn?]
   [:declared-tools {:optional true} fn?]])

(defn checked-host
  "L3 Promote: `host` when it satisfies `Host`, else throw naming what is
   wrong with it. Run once, when an adapter builds its declarations."
  [host]
  (when-let [problem (m/explain Host host)]
    (throw (ex-info "a re-frame Host does not satisfy autonomous.re-frame.kernel/Host"
                    {:autonomous/error :invalid-host :errors (me/humanize problem)})))
  host)

(def ^:private capability-names
  "What each capability is called in a refusal, and the refusal type."
  {:frames       [:re-frame/no-frames "the :frame option needs re-frame2; use autonomous.re-frame2"]
   :fx-overrides [:re-frame/unsupported "fx overrides are not supported by this re-frame adapter"]
   :settle       [:re-frame/unsupported "settling a cascade is not supported by this re-frame adapter"]
   :probe        [:re-frame/unsupported "a dry-run probe is not supported by this re-frame adapter"]
   :declarations [:re-frame/unsupported "tools declared at registration are not supported by this re-frame adapter"]
   :tracing      [:re-frame/unsupported "recording the page as spans is not supported by this re-frame adapter"]
   :dev-tools    [:re-frame/unsupported "the development tools are not supported by this re-frame adapter"]})

(defn capability-refusal
  "L3 Promote: nil when `host` declares `capability` in its :capabilities,
   else the refusal naming it, the option in `data` (when any) and the
   Host's :adapter, with `data` attached. The one place a Host's missing
   capability is refused."
  [host capability data]
  (when-not (contains? (:capabilities host) capability)
    (let [[type message] (get capability-names capability
                              [:re-frame/unsupported (str "this re-frame adapter lacks " capability)])
          adapter        (:adapter host)]
      (answer/refusal type
                      (cond-> message
                        (:option data) (str " (option " (:option data) ")")
                        adapter        (str " (adapter " adapter ")"))
                      (cond-> (assoc data :capability capability)
                        adapter (assoc :adapter adapter))))))

(defn frame-refusal
  "nil when `frame` may be declared on `host`, else the refusal saying why."
  [host frame]
  (cond
    (nil? frame) nil
    (model/frame-problem frame)
    (answer/refusal :invalid-tool (model/frame-problem frame) {:frame frame})
    :else
    (some-> (capability-refusal host :frames {:frame frame})
            (assoc-in [:error :message]
                      (str "the :frame option " (pr-str frame) " needs re-frame2; use autonomous.re-frame2")))))

(defn checked-frame!
  "`frame`, or throw the refusal `frame-refusal` answers for it."
  [host frame]
  (when-let [r (frame-refusal host frame)]
    (throw (ex-info (get-in r [:error :message])
                    (assoc (get-in r [:error :data]) :autonomous/error (get-in r [:error :type])))))
  frame)

(defn option-refusal
  "L3 Promote: nil when the settle and dry-run options of event tool `spec`
   are valid and `host` can honour them, else the refusal saying why: an
   :invalid-tool refusal for a malformed option or :settle with :async?
   (model/event-spec-problem), the capability refusal for an option the
   Host's :capabilities lack (model/missing-capability)."
  [host spec]
  (if-let [problem (model/event-spec-problem spec)]
    (answer/refusal :invalid-tool problem {})
    (when-let [{:keys [option capability]} (model/missing-capability (:capabilities host) spec)]
      (capability-refusal host capability {:option option}))))

(defn raise!
  "Throw refusal `r` as the ex-info the registration functions throw."
  [r]
  (throw (ex-info (get-in r [:error :message])
                  (assoc (get-in r [:error :data]) :autonomous/error (get-in r [:error :type])))))

(defn checked-options!
  "`spec`, or throw the refusal `option-refusal` answers for it."
  [host spec]
  (some-> (option-refusal host spec) raise!)
  spec)

(defn- usable-frame
  "The tool's frame, after the host confirms it can be used for this call."
  [host frame]
  (when frame ((:check-frame host) frame))
  frame)

(defn- refuse-unregistered [kind id]
  (throw (ex-info (str "no re-frame " (name kind) " handler registered for " id)
                  {:autonomous/error :unregistered-handler :kind kind :id id})))

(defn- result-of
  "What an event tool answers after its dispatch."
  [host tool args event frame]
  (cond
    (:result tool)      ((:result tool) ((:app-db host) {:frame frame}) args)
    (:result-sub tool)  (let [q (:result-sub tool)] ((:read-sub host) (if (fn? q) (q args) q) {:frame frame}))
    (:result-path tool) (get-in ((:app-db host) {:frame frame}) (:result-path tool))
    :else               {:dispatched (wire/->wire event)}))

(defn dispatch-opts
  "L3 Promote: the DispatchOpts of a call to `tool` under `grant`: its
   frame, the calling actor, the no-op :fx-overrides of its :stub-fx
   (model/fx-stubs) and its :settle, each only when the tool has it. How
   the actor reaches the event is the Host's business."
  [tool grant]
  (cond-> {:frame (:frame tool) :actor (:actor grant)}
    (seq (:stub-fx tool)) (assoc :fx-overrides (model/fx-stubs (:stub-fx tool)))
    (some? (:settle tool)) (assoc :settle (:settle tool))))

(defn- settled-result
  "L3 Pipeline: a thenable of the Answer of a :settle tool once re-frame's
   settle `pending` resolves: Ok of the tool's declared result, read after
   the cascade settled, or the refusal model/settle-outcome answers for a
   cascade that did not settle (a value, never a throw)."
  [host tool args event frame pending]
  (thenable/chain pending
                  (fn [result]
                    (answer/bind (model/settle-outcome (first event) result)
                                 (fn [_] (answer/ok (result-of host tool args event (usable-frame host frame))))))))

(defn event-call
  "L3 Pipeline: dispatch an encoded event in the tool's frame and produce
   its declared result. The frame is checked again before the result is
   read: the handler or its effects may have destroyed it. A tool with
   :settle answers a thenable of the Answer of that result, read after the
   cascade the event started has settled (`settled-result`); a tool with
   :stub-fx dispatches with those fx replaced by no-ops (`dispatch-opts`)."
  [host tool args event grant]
  (let [frame (usable-frame host (:frame tool))
        opts  (dispatch-opts tool grant)]
    (when-not ((:registered? host) :event (first event) frame)
      (refuse-unregistered :event (first event)))
    (cond
      (:async? tool)
      (do ((:dispatch host) event opts) {:queued (wire/->wire event)})

      (:settle tool)
      (settled-result host tool args event frame ((:dispatch-sync host) event opts))

      :else
      (do ((:dispatch-sync host) event opts)
          (result-of host tool args event (usable-frame host frame))))))

(defn subscription-call
  "L3 Pipeline: read an encoded query in the tool's frame."
  [host tool query]
  (let [frame (usable-frame host (:frame tool))]
    (when-not ((:registered? host) :sub (first query) frame)
      (refuse-unregistered :sub (first query)))
    ((:read-sub host) query {:frame frame})))

(def event-codec
  "L3 Codec for a re-frame event tool: encode {:event :args}; dispatch
   output becomes its declared result."
  {:encode (fn [tool args]
             (if (fn? (:args->event tool))
               (answer/ok {:event ((:args->event tool) args) :args args})
               (answer/refusal :re-frame/invalid-call "event tool needs :args->event")))
   :decode (fn [_ value] (answer/ok value))})

(def subscription-codec
  "L3 Codec for a re-frame subscription tool: args become a query; the
   subscription's value is the decoded result."
  {:encode (fn [tool args]
             (if (fn? (:args->query tool))
               (answer/ok ((:args->query tool) args))
               (answer/refusal :re-frame/invalid-call "subscription tool needs :args->query")))
   :decode (fn [_ value] (answer/ok value))})

(defn- exposed-specs
  "L3 Collect: only explicitly exposed event and subscription declarations."
  [{:keys [event-kind sub-kind]} {:keys [events subs]}]
  (concat (map (fn [[id spec]] [id (assoc spec :kind event-kind)])
               (filter (comp :expose val) events))
          (map (fn [[id spec]] [id (assoc spec :kind sub-kind :read-only? true)])
               (filter (comp :expose val) subs))))

(defn- declaration-specs
  "L3 Promote: exposed declarations as ToolSpecs; a :frame the host cannot
   take, or an event's :settle or :stub-fx it gets wrong or the host
   cannot honour, refuses the whole source."
  [host kinds source]
  (let [specs (exposed-specs kinds source)]
    (or (some (fn [[id spec]]
                (some-> (or (frame-refusal host (:frame spec))
                            (when (= (:event-kind kinds) (:kind spec)) (option-refusal host spec)))
                        (assoc-in [:error :data :tool] (str id))))
              specs)
        (surface/compile-tools specs))))

(defn adapters
  "The three L3 adapter declarations for `host`: the declarations Source
   and the event and subscription Codecs with their host ports. `kinds`
   names them: {:source-kind :event-kind :sub-kind}."
  [host {:keys [source-kind event-kind sub-kind] :as kinds}]
  (checked-host host)
  {:source {:source-kind source-kind
            :derive (fn [source opts]
                      (answer/let-answer [tools (declaration-specs host kinds source)]
                        (surface/->surface {:app (:app opts {:name "app"}) :tools tools})))}
   :event  {:kind event-kind :codec event-codec
            :invoke (fn [tool {:keys [event args]} grant]
                      (answer/ok (event-call host tool args event grant)))}
   :sub    {:kind sub-kind :codec subscription-codec
            :invoke (fn [tool query _grant]
                      (answer/ok (subscription-call host tool query)))}})

(defn- event-tool
  "L3 Promote: the [tool-id ToolSpec] of event `event-id` as a tool of
   `kind`. How args become the event: model/args->event-fn."
  [kind event-id spec]
  [(or (:tool-id spec) event-id)
   (merge (dissoc spec :tool-id :event-args)
          {:kind kind
           :args->event (model/args->event-fn event-id spec)})])

(defn- sub-tool
  "L3 Promote: the [tool-id ToolSpec] of subscription `query-id` as a
   read-only tool of `kind`."
  [kind query-id spec]
  [(or (:tool-id spec) query-id)
   (merge {:read-only? true}
          (dissoc spec :tool-id)
          {:kind kind
           :args->query (or (:args->query spec) #(model/default-query query-id %))})])

(defn reg-event-tool
  "Register event `event-id` as a tool of `kind`; see autonomous.re-frame.
   A :frame, :settle, :stub-fx or :event-args the spec gets wrong, or that
   `host` cannot honour, is refused here (frame-refusal, option-refusal),
   before anything is registered."
  [host kind event-id spec]
  (checked-frame! host (:frame spec))
  (checked-options! host spec)
  (apply core/reg-tool (event-tool kind event-id spec)))

(defn reg-sub-tool
  "Register subscription `query-id` as a read-only tool of `kind`."
  [host kind query-id spec]
  (checked-frame! host (:frame spec))
  (apply core/reg-tool (sub-tool kind query-id spec)))

(defn expose-db!
  "Register the app-db of `frame` (nil: the host's default) as a resource."
  [host {:keys [uri paths redact scopes description frame]}]
  (checked-frame! host frame)
  (core/reg-resource (or uri "re-frame://app-db")
                     (cond-> {:name "app-db"
                              :description (or description "The re-frame application state")
                              :read (fn [_] (model/db-view ((:app-db host) {:frame (usable-frame host frame)})
                                                           paths redact))}
                       scopes (assoc :scopes scopes))))

(defn probe
  "L3 Pipeline: dry-run `event` on `host` for `grant` and answer, as an
   Answer, what it asked for (model/probe-report): its effect ids and the
   ids of the events it dispatches. Every effect in `stub-fx`, :db and the
   dispatch effects (model/probe-stubbed) are replaced by no-ops, so
   app-db is untouched and no child event runs. Refused by
   `capability-refusal` on a Host without the :probe capability, and
   :unregistered-handler for an event nobody handles."
  [host event stub-fx grant]
  (or (capability-refusal host :probe {:option :re-frame/probe})
      (if-not ((:registered? host) :event (first event) nil)
        (answer/refusal :unregistered-handler
                        (str "no re-frame event handler registered for " (first event))
                        {:kind :event :id (first event)})
        (answer/ok (model/probe-report (first event)
                                       ((:dispatch-sync host) event
                                        {:actor        (:actor grant)
                                         :fx-overrides (model/probe-overrides stub-fx)
                                         :probe        true}))))))

;; =============================================================================
;; Pillars: the :autonomous/journal effect and the :autonomous/actor coeffect
;; =============================================================================

(defn journal-fx
  "L4 Boundary: the :autonomous/journal effect handler, in the binary
   (fn [ctx value]) shape. Each entry model/journal-effects accepts is
   appended to the journal agents read; each refusal goes to `warn!`
   (fn [message]), and nothing is journaled for it. `ctx` is unused: an
   entry says what happened in the app, not which event said it."
  [warn!]
  (fn [_ctx value]
    (doseq [a (model/journal-effects value)]
      (if (answer/ok? a)
        (core/journal! (:ok a))
        (warn! (get-in a [:error :message]))))))

(defn install-pillars!
  "L4 Boundary: register the :autonomous/journal effect and provide the
   :autonomous/actor coeffect through `host`'s ports. `warn!` (fn [message])
   reports an effect value that is not a journal entry. Registering again
   replaces both, so it is safe on hot reload."
  [host warn!]
  ((:reg-fx host) :autonomous/journal (journal-fx warn!))
  ((:provide-actor! host))
  nil)

;; =============================================================================
;; Tools declared at registration: :autonomous/tool registration metadata
;; =============================================================================

(def ^:private declared-registrars
  "How each declared kind is registered: the same functions the explicit
   style calls, so both styles meet every refusal written for them."
  {:event {:register reg-event-tool :tool event-tool :kind-key :event-kind}
   :sub   {:register reg-sub-tool   :tool sub-tool   :kind-key :sub-kind}})

(defn declaration-refusal
  "L3 Promote: nil when declaration `d` ({:kind :id :spec}) can be
   installed on `host`, else the refusal saying why, with :tool naming its
   id: model/declaration->spec for the declaration itself, then the
   refusals reg-event-tool and reg-sub-tool raise (frame-refusal, and
   option-refusal for an event), as values."
  [host {:keys [kind id] :as d}]
  (let [a (model/declaration->spec d)]
    (if (answer/refused? a)
      a
      (let [spec (:ok a)]
        (some-> (or (frame-refusal host (:frame spec))
                    (when (= :event kind) (option-refusal host spec)))
                (assoc-in [:error :data :tool] (str id)))))))

(defn declared-specs
  "L3 Pipeline: the declarations `host` collects (its :declared-tools
   port, Collect) promoted to [kind id spec] triples, as an Answer: Ok of
   them all, or the first refusal (`declaration-refusal`), or the
   capability refusal of a Host without :declarations."
  [host]
  (or (capability-refusal host :declarations {:option :autonomous/tool})
      (answer/reduce-answer
       (fn [acc {:keys [kind id] :as d}]
         (or (declaration-refusal host d)
             (answer/ok (conj acc [kind id (:ok (model/declaration->spec d))]))))
       []
       (sort-by (comp str :id) ((:declared-tools host))))))

(defn install-declared-tools!
  "L4 Boundary: register as tools every event and subscription `host`
   declares at registration (its :declared-tools port), through
   reg-event-tool and reg-sub-tool, with the tool kinds of `kinds`
   ({:event-kind :sub-kind}). All or nothing: every declaration is
   checked (`declared-specs`) and compiled (surface/compile-tools, which
   refuses a missing :description, a bad schema and two tools of one MCP
   name) first, and the first refusal is answered as a value with nothing
   registered. Otherwise answers Ok of the MCP names, in id order. A tool
   keeps its id, so installing again (hot reload) replaces each tool in
   place; a declaration removed from the source leaves its tool registered
   until autonomous.core/unreg-tool."
  [host kinds]
  (answer/let-answer [specs (declared-specs host)
                      _     (surface/compile-tools
                             (map (fn [[kind id spec]]
                                    (let [{:keys [tool kind-key]} (declared-registrars kind)]
                                      (tool (get kinds kind-key) id spec)))
                                  specs))]
    (answer/ok (mapv (fn [[kind id spec]]
                       (let [{:keys [register kind-key]} (declared-registrars kind)]
                         (register host (get kinds kind-key) id spec)))
                     specs))))
