(ns autonomous.mcp.protocol
  "MCP over JSON-RPC 2.0, as pure functions from Answers and Manifests to
   protocol messages. No transport, no state: stdio and HTTP share this."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.mcp.json :as json]
            [propolis.core.jsonrpc :as jsonrpc]
            [propolis.core.errors :as errors]
            [propolis.core.lifecycle :as lifecycle]
            [propolis.mcp.methods :as methods]
            [propolis.mcp.revisions :as revisions]
            [propolis.mcp.results :as results]))

(def supported-versions
  "The MCP revisions this server speaks, newest first: a choice, not every
   revision propolis models. A client asking for another version gets the
   newest."
  ["2025-06-18" "2025-03-26" "2024-11-05"])

(defn negotiate
  "L1 Promote: the protocol version to speak: `requested` when supported,
   else the newest."
  [requested]
  (revisions/negotiate supported-versions :initialize requested))

(def error-codes
  "The public legacy keywords mapped to propolis JSON-RPC error codes."
  {:parse            (errors/code-of :jsonrpc/parse-error)
   :invalid-request  (errors/code-of :jsonrpc/invalid-request)
   :method-not-found (errors/code-of :jsonrpc/method-not-found)
   :invalid-params   (errors/code-of :jsonrpc/invalid-params)
   :internal         (errors/code-of :jsonrpc/internal-error)})

(defn result
  "L1 Promote: the JSON-RPC success response to request `id`."
  [id r]
  (jsonrpc/result id r))

(defn error
  "L1 Promote: the JSON-RPC error response to request `id`; `code-key`
   names an entry of error-codes, `data` is left out when nil."
  ([id code-key message] (error id code-key message nil))
  ([id code-key message data]
   (let [kind (case code-key
                :parse :jsonrpc/parse-error
                :invalid-request :jsonrpc/invalid-request
                :method-not-found :jsonrpc/method-not-found
                :invalid-params :jsonrpc/invalid-params
                :internal :jsonrpc/internal-error)
         error-value (cond-> (errors/error kind {:message message})
                       (some? data) (assoc :data data))]
     (errors/->jsonrpc id error-value))))

(defn refusal-error
  "L1 Promote: the JSON-RPC :invalid-params error carrying refusal `a`'s
   message and `data`."
  [id a data]
  (error id :invalid-params (get-in a [:error :message]) data))

(defn notification
  "L1 Promote: a JSON-RPC notification of `method`, `params` left out when
   falsy."
  [method params]
  (if params
    (jsonrpc/notification method params)
    (jsonrpc/notification method)))

(def list-changed
  "The notification telling a client to list the tools again."
  (notification (methods/method-name :notifications/tools-list-changed) nil))

(defn notification?
  "L1 Promote: true when `msg` is a JSON-RPC notification."
  [msg]
  (and (map? msg) (not (contains? msg :id))
       (= :notification (jsonrpc/classify msg))))

(defn request?
  "L1 Promote: true when `msg` is a JSON-RPC 2.0 request: it has an id, and
   propolis reads it as one."
  [msg]
  (= :request (jsonrpc/classify msg)))

(defn readable-id
  "L1 Promote: the id to answer `msg` under: its own when that is a string
   or a number, else nil, as JSON-RPC asks of an id that cannot be read."
  [msg]
  (let [id (when (map? msg) (:id msg))]
    (when (or (string? id) (number? id)) id)))

(defn ->mcp-tool
  "L1 Promote: MCP tool definition of a manifest tool entry."
  [t]
  (let [annotations (or (:annotations t)
                        (let [hints (keep (fn [[source target]]
                                            (when (contains? t source)
                                              [target (get t source)]))
                                          [[:read-only? :readOnlyHint]
                                           [:destructive? :destructiveHint]
                                           [:idempotent? :idempotentHint]
                                           [:open-world? :openWorldHint]])]
                          (when (seq hints) (into {} hints))))]
    (into {} (remove (comp nil? val))
          (cond-> {:name (:name t)
                   :title (:title t)
                   :description (:description t)
                   :inputSchema (or (:input-schema t) {:type "object"})
                   :annotations annotations}
            (:output-schema t) (assoc :outputSchema (:output-schema t))))))

(defn ->mcp-resource
  "L1 Promote: MCP resource definition of a manifest resource entry."
  [r]
  (into {} (remove (comp nil? val))
        {:uri (:uri r) :name (:name r) :description (:description r) :mimeType (:mime r)}))

(defn- text-content
  "L1 Promote: an MCP content vector of one text item."
  [text]
  [{:type "text" :text text}])

(defn- ok-result
  "L1 Promote: CallToolResult of Ok value `v`; structuredContent must be
   an object, so a value that is not a map is carried as {:result v}."
  ([v] (ok-result (first supported-versions) v))
  ([version v]
   (results/call-tool-result version (text-content (json/write v))
                             {:structured (if (map? v) v {:result v})})))

(defn- pending-result
  "L1 Promote: CallToolResult telling the agent how to collect Pending `id`."
  ([id] (pending-result (first supported-versions) id))
  ([version id]
   (results/call-tool-result
    version
    (text-content (str "still running; collect the result with autonomous_poll id=" id))
    {:structured {:pending id}})))

(defn- work-state
  "L1 Promote: the propolis work state of Answer `a`."
  [a]
  (cond
    (answer/ok? a)      :completed
    (answer/pending? a) :working
    (answer/refused? a) :rejected
    :else               :failed))

(defn tool-result
  "L1 Promote: MCP CallToolResult of Answer `a` in protocol `version`
   (the newest by default), one per variant. The bridge does not speak MCP
   tasks, so a Pending answer has no MCP outcome of its own and is answered
   as a result carrying the handle autonomous_poll collects."
  ([a] (tool-result a (first supported-versions)))
  ([a version]
   (case (lifecycle/work-state->mcp-outcome (work-state a) version false)
     :complete   (ok-result version (:ok a))
     :tool-error (results/call-tool-result version (text-content (json/write (:error a)))
                                           {:error? true})
     (pending-result version (:pending a)))))

(defn resource-contents
  "L1 Promote: MCP ReadResourceResult of Answer `a` for `uri`."
  ([uri a] (resource-contents uri a (first supported-versions)))
  ([uri a version]
   (results/read-resource-result
    version
    [{:uri uri
      :mimeType (get-in a [:ok :mime] "application/json")
      :text (json/write (get-in a [:ok :value]))}])))

(def base-instructions
  (str "This server exposes a running application. Its own tools act on the app; tools prefixed "
       "autonomous_ manage your session: autonomous_runtimes lists the running instances (tabs, "
       "processes) and autonomous_attach pins you to one; autonomous_lease gives you exclusive "
       "write access while you run a multi-step change (release it after); autonomous_journal and "
       "autonomous_ledger show what you, other agents and the human did. Arguments are validated: "
       "an error answer says what to change."))

(defn- instructions
  "L1 Promote: the server instructions, led by the app's own description."
  [app]
  (str (when-let [d (:description app)] (str (:name app) ": " d "\n\n"))
       base-instructions))

(defn initialize-result
  "L1 Promote: the MCP InitializeResult for protocol `version`, `app` and
   `server-version`."
  [version app server-version]
  (results/initialize-result
   version
   {:tools {:listChanged true}
    :resources {}}
   {:name "autonomous" :version server-version}
   (instructions app)))
