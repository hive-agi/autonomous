(ns autonomous.re-frame.start
  "One call that makes a re-frame app operable by agents: autonomous.re-frame/start!
   and autonomous.re-frame2/start! are this `start!` over their own Host.
   Everything is checked before anything is installed, and calling it again
   (hot reload) replaces what the last call installed and keeps the
   connection to the bridge."
  (:require [autonomous.core :as core]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.schema :as schema]
            [autonomous.re-frame.kernel :as kernel]
            [autonomous.re-frame.model :as model]
            [autonomous.ws :as ws]
            [malli.core :as m]
            [malli.error :as me]))

(def Options
  "What `start!` takes. Closed, so a misspelled option (a :redact that would
   have hidden something) is refused, not ignored.
     :app      {:name :description :version}; the description is the first
               thing an agent reads                                 [required]
     :tools    {:events {event-id spec} :subs {query-id spec}}: tools to
               declare here, beside those declared at registration under
               :autonomous/tool. A spec is the one either style takes
     :frame    re-frame2: the frame of :db and of every tool that names none
     :db       show app-db as a resource: expose-db!'s options. Without
               :paths all of it is shown                    [default: not shown]
     :observe  journal the app's events, so agents see what the human did:
               observe-events!'s options, or false      [default: ids, no args]
     :trace    record spans: true or install-tracing!'s options [default: off]
     :dev?     install the :admin development tools             [default: off]
     :bridge   dial a bridge: autonomous.ws/connect!'s options, at least
               {:url :token}. Without it the bridge reaches the app through
               its nREPL                                        [default: off]"
  [:map {:closed true}
   [:app schema/AppInfo]
   [:tools {:optional true}
    [:map {:closed true}
     [:events {:optional true} [:maybe [:map-of :keyword :any]]]
     [:subs {:optional true} [:maybe [:map-of :keyword :any]]]]]
   [:frame {:optional true} [:maybe :keyword]]
   [:db {:optional true}
    [:maybe [:map {:closed true}
             [:uri {:optional true} :string]
             [:paths {:optional true} [:maybe [:sequential [:sequential :any]]]]
             [:redact {:optional true} [:maybe [:sequential [:sequential :any]]]]
             [:scopes {:optional true} [:or [:set :keyword] [:sequential :keyword]]]
             [:description {:optional true} :string]]]]
   [:observe {:optional true}
    [:maybe [:or :boolean
             [:map {:closed true}
              [:payloads? {:optional true} :boolean]
              [:ignore {:optional true} [:maybe [:or [:set :keyword] [:sequential :keyword]]]]]]]]
   [:trace {:optional true} [:maybe [:or :boolean :map]]]
   [:dev? {:optional true} [:maybe :boolean]]
   [:bridge {:optional true} [:maybe [:map [:url :string] [:token :string]]]]])

(def ^:private option-capabilities
  "Options that need something of the Host, and the capability each needs."
  {:trace :tracing
   :dev?  :dev-tools})

(defn- unregistered
  "L3 Promote: nil when `host` has a handler for declaration `d`, else the
   :unregistered-handler refusal. A tool declared at registration has one by
   construction; one declared in :tools may be misspelled or too early."
  [host {:keys [kind id]}]
  (when-not ((:registered? host) kind id nil)
    (answer/refusal :unregistered-handler
                    (str "no re-frame " (name kind) " handler is registered for " id
                         "; call start! after the namespaces that register handlers")
                    {:kind kind :id id})))

(defn options-refusal
  "L3 Promote: nil when `opts` can be started on `host`, else the refusal:
   :invalid-options (the schema's complaints by option, never the values: a
   token may be among them), an option the Host lacks the capability for, a
   :frame it cannot take, or a :tools entry nobody handles."
  [host opts]
  (if-let [problem (m/explain Options opts)]
    (let [errors (me/humanize (me/with-spell-checking problem))]
      (answer/refusal :invalid-options (str "start! cannot use these options: " (pr-str errors))
                      {:errors errors}))
    (or (some (fn [[option capability]]
                (when (get opts option) (kernel/capability-refusal host capability {:option option})))
              option-capabilities)
        (kernel/frame-refusal host (:frame opts))
        (some #(unregistered host %) (model/explicit-declarations (:tools opts))))))

(defn- declaring
  "L3 Promote: `host` whose declared tools include those of `opts`."
  [host {:keys [tools frame]}]
  (let [declared (:declared-tools host)]
    (assoc host :declared-tools
           #(model/merge-declarations (declared) (model/explicit-declarations tools) frame))))

(defn- option-map
  "An option given as true or as a map of options, as a map."
  [x]
  (if (map? x) x {}))

(defn- install!
  "L3 Boundary: register the tools declared for `host` and in `opts` as
   `kinds`; their MCP names. Throws when one of them is refused, with none
   registered."
  [host kinds opts]
  (let [installed (kernel/install-declared-tools! (declaring host opts) kinds)]
    (when (answer/refused? installed) (kernel/raise! installed))
    (:ok installed)))

(defn- show!
  "L3 Boundary: make visible to agents what `opts` ask for: app-db, the app's
   events, its spans, and the development tools."
  [{:keys [host observe! trace! dev-tools!]} {:keys [db frame observe trace dev?]}]
  (when db (kernel/expose-db! host (cond-> db frame (assoc :frame frame))))
  (when-not (false? observe) (observe! (option-map observe)))
  (when trace (trace! (option-map trace)))
  (when dev? (dev-tools!)))

(defn start!
  "L4 Boundary: start `opts` (`Options`) on the adapter `ports`:
     :host         the kernel Host
     :kinds        {:event-kind :sub-kind}
     :observe!     (fn [opts]) journal the app's events
     :trace!       (fn [opts]) record spans, on a Host with :tracing
     :dev-tools!   (fn []) install the dev tools, on a Host with :dev-tools
   Throws the first refusal as reg-event-tool throws it, with nothing
   installed. The bridge is dialed last, when the surface is whole. Answers
   {:tools [MCP name] :bridge handle-or-nil}."
  [{:keys [host kinds] :as ports} {:keys [app bridge] :as opts}]
  (some-> (options-refusal host opts) kernel/raise!)
  (let [tools (install! host kinds opts)]
    (core/set-app-info! app)
    (show! ports opts)
    {:tools  tools
     :bridge (ws/keep-connected! bridge)}))
