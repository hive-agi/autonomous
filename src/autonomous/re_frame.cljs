(ns autonomous.re-frame
  "re-frame adapter: make a re-frame app agent-operable with the vocabulary
   it already has. One call, `start!`, is the whole integration:

     (autonomous.re-frame/start!
       {:app   {:name \"todo\" :description \"A todo list.\"}
        :tools {:events {:todo/add {:description \"Add a todo item\"
                                    :input [:map [:text :string]]
                                    :event-args [:text]
                                    :result-sub [:todos/visible]}}
                :subs   {:todos/visible {:description \"The todos shown\"}}}
        :db    {:paths [[:todos]]}})

   The parts it is made of are public too:

     (autonomous.re-frame/reg-event-tool :todo/add
       {:description \"Add a todo item\"
        :input [:map [:text [:string {:min 1}]]]
        :args->event (fn [{:keys [text]}] [:todo/add text])
        :result-sub [:todos/visible]})

     (autonomous.re-frame/reg-sub-tool :todos/visible
       {:description \"The todos currently shown\"})

     (autonomous.re-frame/observe-events! {:payloads? false})
     (autonomous.re-frame/expose-db! {:paths [[:todos] [:filter]]})

   Events run through re-frame (dispatch-sync by default), so interceptors,
   effects and the UI behave exactly as for a human. The calling actor rides
   on the event's metadata; the observer (a global interceptor) journals
   each event with its origin and hands the actor on to the events it
   dispatches, so agents see what the human did and the human's tools
   (10x, re-frisk) see what agents did.

   For re-frame2, whose app-db lives per frame, use autonomous.re-frame2:
   reg-event-tool, reg-sub-tool and expose-db!, with a :frame option, and
   an observe-events! whose interceptor a frame names in its config. It has
   no install-dev-tools! yet. This namespace has no frames, so a :frame is
   refused here.

   Pure decisions live in autonomous.re-frame.model; the tool-building code
   both adapters share lives in autonomous.re-frame.kernel."
  (:require [autonomous.core :as core]
            [autonomous.domain.wire :as wire]
            [autonomous.re-frame.kernel :as kernel]
            [autonomous.re-frame.model :as model]
            [autonomous.re-frame.start :as start]
            [autonomous.re-frame.trace :as rf-trace]
            [autonomous.runtime.invoke :as invoke]
            [autonomous.spi :as spi]
            [autonomous.trace.browser :as browser]
            [re-frame.core :as rf]
            ;; re-frame.db/app-db is not re-exported by re-frame.tooling; the Host reads the app-db value.
            [re-frame.db :as rf-db]
            ;; re-frame.loggers/console is re-frame's documented console; the journal effect warns through it.
            [re-frame.loggers :as loggers]
            ;; tooling exports kind->id->handler but not registrar/get-handler used by registered?.
            [re-frame.registrar :as registrar]
            [re-frame.tooling :as tooling]
            [reagent.ratom :as ratom]
            [autonomous.specified-machine :as machine]))

(defn- registered? [kind id]
  (some? (registrar/get-handler kind id)))

(defn- read-sub
  "Value of re-frame `query`, read with a component's lifecycle: pending
   reactions are flushed (no stale cache), the subscription is derefed
   inside an auto-run reaction (a reactive context, so re-frame does not
   warn), and that reaction is disposed at once, so the subscription leaves
   re-frame's cache unless a mounted component still holds it."
  [query]
  (ratom/flush!)
  (let [r (ratom/make-reaction #(deref (rf/subscribe query)) :auto-run true)]
    (try @r
         (finally (ratom/dispose! r)))))

(defn- dispatch!
  "L4 Boundary: enqueue `event` with the calling actor on its metadata, its
   effects overridden when opts carry :fx-overrides (re-frame's
   dispatch-with, which hands the overrides on to the events it
   dispatches)."
  [event {:keys [actor fx-overrides]}]
  (let [ev (model/with-actor event actor)]
    (if fx-overrides (rf/dispatch-with ev fx-overrides) (rf/dispatch ev))))

(defn- probe-interceptor
  "L4 Boundary: a global interceptor whose :after puts into `captured` the
   :effects of the event carrying `token` on its metadata, as the handler
   returned them, before re-frame's do-fx applies any."
  [token captured]
  (rf/->interceptor
   :id ::probe
   :after (fn [ctx]
            (let [event (or (rf/get-coeffect ctx :original-event) (rf/get-coeffect ctx :event))]
              (when (= token (::probe (meta event)))
                (reset! captured (or (:effects ctx) {}))))
            ctx)))

(defn- probe!
  "L4 Boundary: run `event` now with `overrides` and answer the effects map
   its handler returned. The effects are caught by a one-shot global
   interceptor (`probe-interceptor`), registered for this call and
   removed after it, so re-frame's tracing is not needed."
  [event overrides]
  (let [token    (str (random-uuid))
        captured (atom nil)]
    (rf/reg-global-interceptor (probe-interceptor token captured))
    (try
      (rf/dispatch-sync-with (vary-meta event assoc ::probe token) overrides)
      (finally (rf/clear-global-interceptor ::probe)))
    (or @captured {})))

(defn- dispatch-sync!
  "L4 Boundary: run `event` now with the calling actor on its metadata.
   With :fx-overrides its effects are overridden (dispatch-sync-with). With
   :settle it answers re-frame's dispatch-and-settle promise, which
   resolves once the events it dispatched have run too; :settle may be a
   map of dispatch-and-settle's :timeout-ms and :settle-window-ms. With
   :probe it answers the effects map the handler returned (`probe!`)."
  [event {:keys [actor fx-overrides settle probe]}]
  (let [ev (model/with-actor event actor)]
    (cond
      probe        (probe! ev fx-overrides)
      settle       (tooling/dispatch-and-settle ev (cond-> (if (map? settle) settle {})
                                                     fx-overrides (assoc :overrides fx-overrides)))
      fx-overrides (tooling/dispatch-sync-with ev fx-overrides)
      :else        (rf/dispatch-sync ev))))

(defn- reg-fx!
  "L4 Boundary: register effect `id` whose `handler` takes (ctx value).
   re-frame 1 calls an effect handler with the value alone, so the handler
   gets an empty ctx: re-frame 1 does not tell an effect which event
   asked for it."
  [id handler]
  (rf/reg-fx id (fn [value] (handler {} value))))

(defn- provide-actor!
  "L4 Boundary: register the :autonomous/actor coeffect. A handler asks for
   it with (rf/inject-cofx :autonomous/actor) in its interceptor chain and
   finds the calling actor under :autonomous/actor in its coeffects, nil
   for an event the app dispatched itself. It reads :original-event, so
   trim-v and unwrap earlier in the chain do not hide the actor. Events
   that this event dispatches carry the actor too once `observe-events!`
   is installed, whose interceptor hands it on; without it they do not."
  []
  (rf/reg-cofx :autonomous/actor
               (fn [coeffects]
                 (assoc coeffects :autonomous/actor
                        (model/actor-of (or (:original-event coeffects) (:event coeffects)))))))

(defn- declared-tools
  "L3 Collect: the tools declared at registration, read from the metadata
   of the registered event chains and subscription handlers (where
   autonomous.re-frame.core keeps a registration's metadata map), as
   [{:kind :event|:sub :id id :spec spec}]."
  []
  (let [registry @tooling/kind->id->handler]
    (for [kind [:event :sub]
          [id handler] (get registry kind)
          :let [spec (:autonomous/tool (meta handler))]
          :when (some? spec)]
      {:kind kind :id id :spec spec})))

(def host
  "The kernel Host for re-frame 1: one global app-db, no frames. The actor
   rides on the event's metadata. Tools declared at registration are read
   from the registered handlers' metadata, which autonomous.re-frame.core
   keeps there."
  {:capabilities   #{:fx-overrides :settle :probe :declarations :tracing :dev-tools}
   :adapter        :autonomous.re-frame
   :registered?    (fn [kind id _frame] (registered? kind id))
   :dispatch       dispatch!
   :dispatch-sync  dispatch-sync!
   :read-sub       (fn [query _opts] (read-sub query))
   :app-db         (fn [_opts] @rf-db/app-db)
   :check-frame    (fn [frame] (kernel/checked-frame! {:capabilities #{}} frame))
   :reg-fx         reg-fx!
   :provide-actor! provide-actor!
   :declared-tools declared-tools})

(defn install-pillars!
  "L4 Boundary: register the :autonomous/journal effect and the
   :autonomous/actor coeffect with re-frame. Loading this namespace already
   did; call it again after something cleared re-frame's registrar. An
   :autonomous/journal value that is not a journal entry is reported through
   re-frame's console as a warning and journals nothing."
  []
  (kernel/install-pillars! host #(loggers/console :warn "autonomous.re-frame:" %)))

;; Registered when this namespace loads, as day8.re-frame.http-fx registers
;; :http-xhrio: requiring autonomous.re-frame is enough for an event handler
;; to return [:autonomous/journal entry] in its :fx and to inject the
;; :autonomous/actor coeffect.
(install-pillars!)

(def ^:private adapters
  (kernel/adapters host {:source-kind :autonomous.re-frame/declarations
                         :event-kind  :re-frame/event
                         :sub-kind    :re-frame/sub}))

(def event-codec kernel/event-codec)

(def subscription-codec kernel/subscription-codec)

(def re-frame-adapter
  "L3 Source of explicit {:events {id spec} :subs {id spec}} declarations.
   Each spec opts in with :expose true; codec adapters are `event-adapter`
   and `subscription-adapter`."
  (:source adapters))

(def event-adapter
  "L3 re-frame event Codec and its host dispatch port."
  (:event adapters))

(def subscription-adapter
  "L3 re-frame subscription Codec and its host query port."
  (:sub adapters))

(spi/register-adapter! re-frame-adapter)
(spi/register-adapter! event-adapter)
(spi/register-adapter! subscription-adapter)

(defn reg-event-tool
  "Expose re-frame event `event-id` as a tool.

   spec: everything reg-tool takes except :handler, plus
     :tool-id      tool id (default `event-id`)
     :args->event  (fn [args] event-vector)  default [id] / [id args]
     :async?       dispatch (queued) instead of dispatch-sync
     :result       (fn [db args] value) answered after the dispatch, or
     :result-sub   query vector (or (fn [args] query)) to deref after, or
     :result-path  app-db path to read after
     :settle       true or {:timeout-ms :settle-window-ms}: answer only once
                   the events this event dispatches have run too
                   (re-frame's dispatch-and-settle); the call is Pending
                   until then, and a cascade that does not settle in time
                   is refused :re-frame/settle-timeout. Not with :async?
     :stub-fx      set of fx ids replaced by a no-op for this tool's
                   dispatches and the events they dispatch (dispatch-with)
   Answers the MCP tool name."
  [event-id spec]
  (kernel/reg-event-tool host :re-frame/event event-id spec))

(defn reg-sub-tool
  "Expose re-frame subscription `query-id` as a read-only tool.
   spec: as reg-tool minus :handler, plus :tool-id and
   :args->query (fn [args] query-vector), default [id] / [id args]."
  [query-id spec]
  (kernel/reg-sub-tool host :re-frame/sub query-id spec))

(defn reg-machine!
  "Register the provider's typed events through reg-event-tool, their guard
   refusals as tool errors and their evidence as a read-only resource.
   The host installs pure event handlers/coeffects/interceptors and effect
   handlers first; this preserves its normal re-frame dispatch path."
  [provider]
  (let [{:keys [id operations]} (machine/-description provider)
        uri (str "machine://" (namespace id) "/" (name id) "/evidence")]
    (doseq [[event-id spec] operations]
      (reg-event-tool event-id
                      (merge spec
                             {:result (fn [db _args]
                                        (let [result (get-in db [:machine/results event-id])]
                                          (if (:error result)
                                            (throw (ex-info (get-in result [:error :message])
                                                            (merge (get-in result [:error :data])
                                                                   {:autonomous/error (get-in result [:error :type])})))
                                            result)))})))
    (core/reg-resource uri
                       {:name "machine evidence"
                        :scopes [:read]
                        :read (fn [_grant]
                                (let [data (machine/-evidence provider)]
                                  (if (= :current (:currency data)) data
                                      {:currency (or (:currency data) :stale)})))})))

(defn install-declared-tools!
  "Register as tools the events and subscriptions declared with an
   :autonomous/tool spec in their registration metadata, through
   autonomous.re-frame.core (an alias swap for re-frame.core):

     (rf/reg-event-db :todo/add
       {:autonomous/tool {:description \"Add a todo item\"
                          :input [:map [:text :string]]
                          :event-args [:text]
                          :result-sub [:todos/visible]}}
       (fn [db [_ text]] ...))

   A spec is the one reg-event-tool or reg-sub-tool takes (:event-args
   [:text] gives [:todo/add text]), without MCP key names: behaviour hints
   are :read-only?, :destructive?, :idempotent? and :open-world?.
   Every declaration is checked before any is registered, with the checks
   reg-event-tool and reg-sub-tool make. Answers Ok of the MCP names, or
   the first refusal as a value with nothing registered. Calling it again
   (hot reload) replaces each tool in place."
  []
  (kernel/install-declared-tools! host {:event-kind :re-frame/event :sub-kind :re-frame/sub}))

(defn expose-db!
  "Register app-db as a resource. opts: :uri (default re-frame://app-db),
   :paths (only these), :redact (paths shown as <redacted>), :scopes,
   :description."
  ([] (expose-db! {}))
  ([opts] (kernel/expose-db! host opts)))

(defn- journal-interceptor
  "L4 Boundary: the global interceptor `observe-events!` registers. Its
   :after journals the event (unless its id is in `ignore`) and tags every
   event the handler dispatches with the event's actor and id, through
   model/tag-origin, so the child's own entry keeps the provenance."
  [payloads? ignore]
  (rf/->interceptor
   :id ::journal
   :after (fn [ctx]
            (let [event (or (rf/get-coeffect ctx :original-event) (rf/get-coeffect ctx :event))
                  m     (meta event)]
              (when-not (contains? ignore (first event))
                (core/journal! (model/event-entry event m payloads?)))
              (update ctx :effects model/map-dispatches
                      #(model/tag-origin % (:autonomous/actor m) (first event)))))))

(defn observe-events!
  "L4 Boundary: journal every re-frame event with its origin (:agent or
   :app), through a global interceptor with id :autonomous.re-frame/journal.
   opts: :payloads? keep event arguments (default false: only the id),
   :ignore set of event ids not to journal (e.g. high-frequency ticks).
   re-frame keeps one global interceptor per id, so calling it again (hot
   reload, a reinstall) replaces the observer in place.

   Provenance through a cascade: an event the handler dispatches
   (:dispatch, :dispatch-n, :dispatch-later and their :fx forms) carries
   the parent's actor and, as :cause, the parent's event id, so an event
   an agent's event dispatched is journaled with :origin :agent, the same
   :actor and that :cause. A child the app's own event dispatches is
   journaled :origin :app, with the :cause. An actor or a cause a child
   already carries is never replaced, so this composes with
   autonomous.re-frame.trace in either install order. It does not depend
   on re-frame's tracing (re-frame 1 sets :re-frame/parent-dispatch-id
   only when its tracing is on).

   When: an event is journaled in the interceptor's :after, which runs
   after the handler and before re-frame's do-fx applies its effects. So
   its entry precedes the entries its own :autonomous/journal effect
   writes, and an event whose effect handler later throws has already
   been journaled. An event whose handler (or an earlier interceptor)
   throws is not journaled: re-frame 1 runs no :after for it.

   An event dispatched from an async callback (an :http-xhrio on-success,
   a timer) has no parent being handled, so it is journaled :origin :app;
   only autonomous.re-frame.trace, when installed, keeps such an event a
   child of its cause, in the trace."
  ([] (observe-events! {}))
  ([{:keys [payloads? ignore]}]
   (rf/reg-global-interceptor (journal-interceptor (boolean payloads?) (set ignore)))
   nil))

(defn install-tracing!
  "Record the page as OpenTelemetry spans: clicks and other UI events,
   every re-frame event (what it changed in app-db, its effects, the
   events it dispatched, each a child of its cause), fetch and XHR calls
   (carrying `traceparent` to same-origin servers), uncaught errors and
   console.error, and agent tool calls. Agents read them with
   autonomous_trace; the bridge exports them (OTLP, files).
   opts: those of autonomous.trace.browser/install! (:payloads? :cap
   :dom? :fetch? :xhr? :errors? :console? :propagate?)."
  ([] (install-tracing! {}))
  ([opts]
   (browser/install! opts)
   (rf-trace/install! opts)
   nil))

(defn- refuse-unregistered [kind id]
  (throw (ex-info (str "no re-frame " (name kind) " handler registered for " id)
                  {:autonomous/error :unregistered-handler :kind kind :id id})))

(defn install-dev-tools!
  "Register generic, :admin-scoped tools for development: dispatch any
   event, dry-run one (:re-frame/probe), read any app-db path, list
   registered handlers. Never install in production; an :admin grant is
   required to see or call them."
  []
  (core/reg-tool :re-frame/probe
                 {:description (str "Dry-run a re-frame event, given as EDN text: app-db is untouched, no event it "
                                    "dispatches runs, and the fx ids in stub-fx (EDN, e.g. \"[:http-xhrio]\") are "
                                    "not run. Answers the effect ids and the dispatched event ids the event asked "
                                    "for. Other effects still run. Development only.")
                  :scopes [:admin]
                  :input [:map [:event :string] [:stub-fx {:optional true} :string]]
                  :handler (fn [{:keys [event stub-fx]} grant]
                             (invoke/return-answer
                              (kernel/probe host (wire/read-edn event)
                                            (set (when stub-fx (wire/read-edn stub-fx))) grant)))})
  (core/reg-tool :re-frame/dispatch
                 {:description "Dispatch any re-frame event, given as EDN text, e.g. \"[:todo/add \\\"milk\\\"]\". Development only."
                  :scopes [:admin]
                  :input [:map [:event :string]]
                  :handler (fn [{:keys [event]} grant]
                             (let [ev (wire/read-edn event)]
                               (when-not (registered? :event (first ev)) (refuse-unregistered :event (first ev)))
                               (dispatch-sync! ev {:actor (:actor grant)})
                               {:dispatched ev}))})
  (core/reg-tool :re-frame/db
                 {:description "Read app-db at an EDN path, e.g. \"[:todos]\"; omit path for all of it. Development only."
                  :scopes [:admin]
                  :read-only? true
                  :input [:map [:path {:optional true} :string]]
                  :handler (fn [{:keys [path]} _]
                             (get-in @rf-db/app-db (if path (wire/read-edn path) [])))})
  (core/reg-tool :re-frame/registry
                 {:description "List the registered re-frame event and subscription ids. Development only."
                  :scopes [:admin]
                  :read-only? true
                  :handler (fn [_ _]
                             {:events (vec (sort (map str (keys (get @tooling/kind->id->handler :event)))))
                              :subs   (vec (sort (map str (keys (get @tooling/kind->id->handler :sub)))))})}))

(defn start!
  "Make the app operable by agents, in one call. Call it once the namespaces
   that register handlers are loaded; calling it again (hot reload) replaces
   what it installed and keeps the connection.

     (autonomous.re-frame/start!
       {:app    {:name \"todo\" :description \"A todo list. Add with todo_add.\"}
        :tools  {:events {:todo/add {:description \"Add a todo item\"
                                     :input [:map [:text :string]]
                                     :event-args [:text]
                                     :result-sub [:todos/visible]}}
                 :subs   {:todos/visible {:description \"The todos shown\"}}}
        :db     {:paths [[:todos] [:filter]]}
        :bridge {:url \"wss://bridge.example/autonomous/ws\" :token \"aut_...\"}})

   opts (autonomous.re-frame.start/Options; an unknown one is refused):
     :app      {:name :description :version}                       [required]
     :tools    {:events {id spec} :subs {id spec}}, beside every tool
               declared at registration under :autonomous/tool. A spec is
               the one reg-event-tool or reg-sub-tool takes
     :db       show app-db as a resource; expose-db!'s options. Without
               :paths all of it is shown                   [default: not shown]
     :observe  observe-events!'s options, or false   [default: event ids, no args]
     :trace    record spans: true, or install-tracing!'s options [default: off]
     :dev?     install-dev-tools!; pass goog.DEBUG, never true     [default: off]
     :bridge   autonomous.ws/connect!'s options: dial this bridge. In
               development the bridge can use shadow-cljs's nREPL instead

   Throws ex-info ({:autonomous/error type}) for a wrong option or
   declaration, with nothing installed. Answers {:tools [MCP name] :bridge
   handle-or-nil}."
  [opts]
  (start/start! {:host       host
                 :kinds      {:event-kind :re-frame/event :sub-kind :re-frame/sub}
                 :observe!   observe-events!
                 :trace!     install-tracing!
                 :dev-tools! install-dev-tools!}
                opts))
