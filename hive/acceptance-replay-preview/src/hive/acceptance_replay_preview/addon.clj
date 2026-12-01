(ns hive.acceptance-replay-preview.addon
  "IAddon `hive.acceptance-replay-preview`: the first, smallest HOST SURFACE over
   the verified Autonomous acceptance wrapper.

   A thin adapter and nothing more. It composes
   `hive.acceptance-replay-preview.surface`, which itself composes the verified
   `autonomous.acceptance.plan` / `autonomous.acceptance.receipt` and changes
   neither. The portable runner is untouched: this module depends on it, never
   the reverse.

   One tool, `acceptance_replay_preview`, with a command per operation:

     help      the operation list
     describe  the admitted vocabulary: operations, capabilities, effects,
               obligations, verdicts, the port and the adapter class
     plan      compile a DECLARED workflow into the wrapper's data-only plan
     receipt   seal a portable receipt from the synthetic case or a configured target
     replay    re-derive a verdict from a supplied or archived sealed receipt

   Isolation, which is what makes an offline preview safe to mount:

     - The service is a PRIVATE in-memory atom pair (store, call counter) owned
       by this instance. Nothing is shared between instances or with any other
       addon.
     - `initialize!` and `shutdown!` are IDEMPOTENT, and `shutdown!` resets the
       store so a stopped addon holds no observations.
     - The host supplies the diagnosis and optional scoped receipt reader.
       Requests carry data for those ports.

   The addon keeps used target run IDs for the lifetime of the instance."
  (:require [autonomous.acceptance.archive :as archive]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.string :as str]
            [hive.acceptance-replay-preview.surface :as surface]
            [hive-addon.protocol :as addon]))

(def addon-id-value
  "The registry key: a new, unique id. No pre-existing addon claims it."
  "hive.acceptance-replay-preview")

(def tool-name
  "The one tool this addon contributes."
  "acceptance_replay_preview")

;; =============================================================================
;; Request normalization (pure)
;; =============================================================================

(defn param
  "Read `k` from host `params`, which may spell keys as strings or keywords."
  [params k]
  (or (get params k) (get params (keyword k))))

(defn op-of
  "The operation `params` names, as a keyword. Accepts \"plan\" and :plan."
  [params]
  (let [c (param params "command")]
    (cond
      (keyword? c) c
      (string? c)  (keyword c)
      :else        nil)))

(def ^:private request-keys
  "Host field spellings -> the request keys the surface reads.

   A JSON host names `run_id`; the surface reads `:run-id`. Keywordizing blindly
   would bind `:run_id`, read nil, and silently fall back to a default -- a run
   identity quietly replaced by \"run-preview\". The mapping is explicit so a
   field the host sends always lands on the key that consumes it."
  {"workflow" :workflow
   "plan"     :plan
   "run_id"   :run-id
   "case"     :case
   "faults"   :faults
   "receipt"  :receipt
   "request"  :request
   "req"      :req})

(defn request-key
  "The request key host field `k` names: a mapped spelling, else keyword kebab."
  [k]
  (let [s (if (keyword? k) (name k) (str k))]
    (or (get request-keys s)
        (keyword (str/replace s "_" "-")))))

(defn request-of
  "The request map `params` carries: its `request`/`req` member, else the params
   themselves minus the routing keys.

   A host hands one flat map; this keeps that usable while letting a caller be
   explicit. Nothing is read or evaluated: whatever is here is passed as data."
  [params]
  (let [p        (into {} (map (fn [[k v]] [(request-key k) v])) params)
        explicit (or (:request p) (:req p))]
    (if (some? explicit)
      explicit
      (dissoc p :command :request :req :agent-id))))

;; =============================================================================
;; State
;; =============================================================================

(defn- initial-state
  "A fresh, uninitialized state with the host ports."
  [diagnosis read-receipt targets receipt-archive]
  {:lifecycle :new
   :store     (atom {})
   :calls     (atom 0)
   :diagnosis diagnosis
   :read-receipt read-receipt
   :targets targets
   :receipt-archive receipt-archive
   :run-ids (atom #{})
   :runs      0})

(defn- env-of
  "The dispatch environment the surface needs."
  [state]
  {:store     (:store state)
   :calls     (:calls state)
   :diagnosis (:diagnosis state)
   :read-receipt (:read-receipt state)
   :targets (:targets state)
   :receipt-archive (:receipt-archive state)
   :run-ids (:run-ids state)})

;; =============================================================================
;; Tool
;; =============================================================================

(def ^:private tool-template
  "The advertised tool: a closed command enum plus the operation's own fields.
   The description states the isolation so a caller knows the blast radius
   before calling."
  {:name tool-name
   :description (str "Acceptance replay PREVIEW (offline, data-only). Compile a declared workflow into "
                     "a plan, run a configured host case or the synthetic service case, and replay a "
                     "sealed receipt. Use command=describe to see configured targets and archive access.")
   :inputSchema {:type "object"
                 :properties {"command" {:type "string"
                                         :enum (vec surface/op-order)
                                         :description "help | describe | plan | receipt | replay"}
                              "target" {:type "string"
                                        :description "[plan|receipt] a host-configured case target"}
                              "workflow" {:type "object"
                                          :description "[plan|receipt] a declared workflow; omit for the built-in smoke declaration"}
                              "plan" {:type "object"
                                      :description "[receipt] a compiled plan; [replay] the independent plan for a native receipt"}
                              "run_id" {:type "string"
                                        :description "[receipt] run identity, required with target. [replay] expected run ID for a supplied or archived native receipt"}
                              "case" {:type "string"
                                      :description "[receipt] the case id to run (default :case/preview-write)"}
                              "faults" {:type "object"
                                        :description "[receipt] override one obligation's observed value, to drive a declared-vs-observed mismatch"}
                              "receipt" {:type "object"
                                         :description "[replay] a preview envelope or native receipt. Omit to request an archived run"}
                              "agent_id" {:type "string"
                                          :description "you: for attribution; never a filter"}}
                 :required ["command"]}})

(defn- content
  "The MCP content envelope: the Answer as EDN text, marked an error when it is
   a refusal."
  [a]
  (cond-> {:content [{:type "text" :text (wire/print-edn a)}]}
    (answer/refused? a) (assoc :isError true)))

(defn- dispatch-op [state op req]
  (let [snapshot @state
        lifecycle (:lifecycle snapshot)]
    (cond
      (contains? #{:help :describe} op)
      (surface/dispatch (env-of snapshot) op req)

      (not= :active lifecycle)
      (answer/refusal :preview/not-running
                      "the acceptance replay preview is not initialized"
                      {:preview/scope surface/scope-id :preview/lifecycle lifecycle})

      :else
      (let [a (surface/dispatch (env-of snapshot) op req)]
        (when (= :receipt op)
          (swap! state update :runs inc))
        a))))

(defn- run-op [state params]
  (let [op (op-of params)
        req (request-of params)]
    (if (and (= :receipt op) (map? req) (contains? req :target))
      (locking state (dispatch-op state op req))
      (dispatch-op state op req))))

(defn tool
  "Boundary: attach the handler to the advertised schema."
  [state]
  (assoc tool-template
         :handler (fn [params] (content (run-op state params)))))

;; =============================================================================
;; IAddon
;; =============================================================================

(defrecord AcceptanceReplayPreview [state]
  addon/IAddon
  (addon-id [_] addon-id-value)
  (addon-type [_] :native)
  (capabilities [_] #{:tools :health-reporting})
  (initialize! [_ config]
    (locking state
      (if (= :active (:lifecycle @state))
        ;; idempotent: a second call says so and touches nothing
        {:success? true :already-initialized? true
         :metadata {:preview/scope surface/scope-id}}
        (let [cfg  (or config {})
              diag (or (param cfg "diagnosis")
                       (:diagnosis cfg)
                       (:diagnosis @state))]
          (if (and (some? diag) (not (fn? diag)))
            {:success? false
             :errors ["the injected :diagnosis must be a fn of [run-id checks run]"]}
            (do
              (swap! state assoc
                     :lifecycle :active
                     :diagnosis diag
                     :runs 0)
              (reset! (:store @state) {})
              (reset! (:calls @state) 0)
              {:success? true
               :errors []
               :metadata {:preview/scope surface/scope-id
                          :preview/ops (vec surface/op-order)}}))))))
  (shutdown! [_]
    (locking state
      ;; idempotent, and it leaves no observation behind
      (reset! (:store @state) {})
      (reset! (:calls @state) 0)
      (swap! state assoc :lifecycle :stopped :runs 0))
    nil)
  (tools [_] [(tool state)])
  (schema-extensions [_] {})
  (health [_]
    (let [{:keys [lifecycle runs]} @state]
      (if (= :active lifecycle)
        {:status :ok
         :details {:preview/scope surface/scope-id
                   :preview/runs runs
                   :preview/ops (vec surface/op-order)}}
        {:status :down :details {:lifecycle lifecycle}})))
  (excluded-tools [_] #{})
  (hooks [_] {}))

(defn make-addon
  "Construct an UNINITIALIZED addon.

   The host can supply `:diagnosis` to produce a report from run ID, checks
   and observations. It can also supply `:read-receipt` to read a sealed native
   receipt by run ID. The reader returns an Answer and owns its archive scope.
   The preview uses its reference diagnosis for synthetic runs by default.
   The host can register `:targets` by name with a fixed `:plan`, `:case` and
   acceptance `:port` for execution. Supply `:receipt-archive` to reserve target
   run IDs and save their receipts through the same scoped store."
  ([] (make-addon {}))
  ([opts]
   (let [diag (or (:diagnosis opts) (param opts "diagnosis"))
         read-receipt (get opts :read-receipt (get opts "read-receipt"))
         receipt-archive (get opts :receipt-archive (get opts "receipt-archive"))
         targets (surface/validate-targets! (get opts :targets (get opts "targets" {})))]
     (when (and (some? diag) (not (fn? diag)))
       (throw (ex-info "the injected :diagnosis must be a fn of [run-id checks run]"
                       {:preview/scope surface/scope-id})))
     (when (and (some? read-receipt) (not (fn? read-receipt)))
       (throw (ex-info "the injected :read-receipt must be a fn of [run-id]"
                       {:preview/scope surface/scope-id})))
     (when (and (some? receipt-archive) (not (archive/archive-port? receipt-archive)))
       (throw (ex-info "the injected :receipt-archive must be an archive port"
                       {:preview/scope surface/scope-id})))
     (let [reader (or read-receipt (when receipt-archive (partial archive/fetch receipt-archive)))]
       (->AcceptanceReplayPreview (atom (initial-state diag reader targets receipt-archive)))))))

(defn addon-ctor
  "Pipeline: the hive-addon.mount constructor, config -> uninitialized IAddon."
  [config]
  (make-addon (or config {})))
