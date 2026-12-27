(ns autonomous.agent
  "A standalone agent loop on propolis's ACP and MCP ports.

   (agent {:model IModel          ; autonomous.agent.model/IModel, required
           :tools [server ..]    ; MCP servers (IMcpToolCatalog + IMcpToolCaller)
           :connect (fn [mcp-server] server-or-error) ; default mcp/over-http
           :system \"text\"        ; base system prompt
           :info {:name :version} ; agentInfo for initialize
           :limits {..}          ; turn bounds, see autonomous.agent.turn/default-limits
           :context 128000       ; model context size for usage_update
           :new-id (fn [] s)})   ; session id maker (default random uuid)

   answers one value implementing propolis.acp.v1.ports IAcpInitializer,
   IAcpSessions, IAcpSessionDirectory, IAcpSessionCatalog, IAcpPrompter and
   java.io.Closeable. It starts no program: session/new MCP servers of type
   http are opened through :connect, anything that would run a command or
   speak sse is refused with :jsonrpc/invalid-params.

   Session/new :systemPrompt appends to or overrides :system. One turn at a
   time per session; a second prompt is refused with :jsonrpc/invalid-request.
   Nothing throws out of a port: failures are propolis error values."
  (:refer-clojure :exclude [agent])
  (:require [autonomous.agent.mcp :as amcp]
            [autonomous.agent.model :as model]
            [autonomous.agent.turn :as turn]
            [clojure.string :as str]
            [propolis.acp.v1.ports :as ports]
            [propolis.capability :as capability]
            [propolis.core.content :as content]
            [propolis.core.errors :as errors]
            [propolis.mcp.ports :as mcp])
  (:import (java.io Closeable)))

(def default-info {:name "autonomous-agent" :version "0.1.0"})

(defn- internal-error [e]
  (errors/error :jsonrpc/internal-error
                {:message (or (ex-message e) (.getName (class e)))}))

(defn- acp->neutral
  "ACP ContentBlock maps -> neutral blocks for history and the model."
  [blocks]
  (into []
        (keep (fn [b]
                (when (map? b)
                  (let [n (content/acp-block->block b)]
                    (when (:content/kind n) n)))))
        (or blocks [])))

(defn- system-prompt-text
  "The text parts of an ACP SystemPrompt map's :content blocks."
  [sp]
  (->> (:content sp)
       (acp->neutral)
       (keep (fn [b] (when (= :text (:content/kind b)) (:text b))))
       (str/join "\n")))

(defn- mcp-server-refusal
  "The refusal to return for an ACP MCP server map `m` this agent does not
   accept, or nil when :connect may handle it (http)."
  [m]
  (let [t (:type m)]
    (cond
      (or (nil? t) (some? (:command m)))
      (errors/error :jsonrpc/invalid-params
                    {:message (str "MCP server " (:name m)
                                   " would start a program; this agent starts no program")})

      (not= t "http")
      (errors/error :jsonrpc/invalid-params
                    {:message (str "MCP server " (:name m) " has type " t
                                   "; this agent speaks streamable http only")})

      :else nil)))

(defn- new-session-id [agent]
  (str ((:new-id agent))))

(defn- find-session [agent sid]
  (when (string? sid)
    (get @(:sessions agent) sid)))

(defn- unknown-session [sid]
  (errors/error :acp/resource-not-found
                {:message (str "Unknown session: " sid)
                 :data [{:sessionId sid}]}))

;; ===========================================================================
;; The agent record

(declare cancel-agent-session!)

(defrecord Agent [model tools connect system info limits context new-id sessions closed?]
  ports/IAcpInitializer
  (initialize [this req]
    (try
      (let [_pv (:protocolVersion req)]
        {:protocolVersion 1
         :agentCapabilities (merge (capability/acp-agent-capabilities this)
                                   {:promptCapabilities {:image true
                                                         :embeddedContext true
                                                         :audio false}
                                    :mcpCapabilities {:http true :sse false}})
         :authMethods []
         :agentInfo info})
      (catch Throwable e (internal-error e))))

  ports/IAcpSessions
  (new-session [this req]
    (try
      (if @closed?
        (errors/error :jsonrpc/invalid-request {:message "the agent is closed"})
        (let [mcps (or (:mcpServers req) [])
              refusal (some mcp-server-refusal mcps)]
          (if refusal
            refusal
            (let [conn (doall (map (fn [m]
                                     (try (connect m)
                                          (catch Throwable e (internal-error e))))
                                   mcps))
                  bad (some #(when (errors/error? %) %) conn)]
              (if bad
                bad
                (let [base system
                      sp (:systemPrompt req)
                      sys (cond
                            (nil? sp) base
                            (= "override" (:mode sp)) (system-prompt-text sp)
                            :else (let [more (system-prompt-text sp)]
                                    (if (str/blank? base) more (str base "\n\n" more))))
                      sid (new-session-id this)
                      session {:id sid
                               :cwd (:cwd req)
                               :servers (vec conn)
                               :system sys
                               :limits limits
                               :context context
                               :history (atom [])
                               :busy? (atom false)
                               :cancel-flag (atom false)}]
                  (swap! sessions assoc sid session)
                  {:sessionId sid}))))))
      (catch Throwable e (internal-error e))))

  ports/IAcpSessionDirectory
  (session-exists? [this sid]
    (try
      (boolean (find-session this sid))
      (catch Throwable _ false)))

  ports/IAcpSessionCatalog
  (list-sessions [this req]
    (try
      (let [cwd (:cwd req)
            rows (->> @sessions
                      vals
                      (filter #(or (nil? cwd) (= cwd (:cwd %))))
                      (sort-by :id)
                      (mapv (fn [s] {:sessionId (:id s) :cwd (:cwd s)})))]
        {:sessions rows})
      (catch Throwable e (internal-error e))))

  (delete-session [this req]
    (try
      (let [sid (:sessionId req)]
        (if-let [s (find-session this sid)]
          (do (cancel-agent-session! s)
              (swap! sessions dissoc sid)
              {})
          (unknown-session sid)))
      (catch Throwable e (internal-error e))))

  (close-session [this req]
    (try
      (let [sid (:sessionId req)]
        (if-let [s (find-session this sid)]
          (do (cancel-agent-session! s)
              (swap! sessions dissoc sid)
              {})
          (unknown-session sid)))
      (catch Throwable e (internal-error e))))

  ports/IAcpPrompter
  (prompt [this req emit!]
    (try
      (let [sid (:sessionId req)
            session (find-session this sid)]
        (if (nil? session)
          (unknown-session sid)
          (if (compare-and-set! (:busy? session) false true)
            (try
              (reset! (:cancel-flag session) false)
              (let [emit-one! (fn [update]
                                (try (emit! {:sessionId sid :update update})
                                     (catch Throwable _ nil)))
                    serviced (fn [] (into (vec tools) (:servers session)))]
                (turn/run-turn {:history (:history session)
                                :model model
                                :servers (serviced)
                                :limits (:limits session)
                                :context (:context session)
                                :system (:system session)
                                :emit! emit-one!
                                :cancelled? #(true? @(:cancel-flag session))
                                :now-ms #(System/currentTimeMillis)}
                               (acp->neutral (:prompt req))))
              (finally
                (reset! (:cancel-flag session) false)
                (reset! (:busy? session) false)))
            (errors/error :jsonrpc/invalid-request
                          {:message (str "session " sid " already has a turn in progress")}))))
      (catch Throwable e (internal-error e))))

  (cancel [this notif]
    (try
      (when-let [s (find-session this (:sessionId notif))]
        (reset! (:cancel-flag s) true))
      nil
      (catch Throwable _ nil)))

  Closeable
  (close [this]
    (reset! closed? true)
    (doseq [s (vals @sessions)] (cancel-agent-session! s))
    (reset! sessions {})
    nil))

(defn- cancel-agent-session!
  [session]
  (reset! (:cancel-flag session) true)
  nil)

(defn- valid-server?
  [s]
  (and (satisfies? mcp/IMcpToolCatalog s) (satisfies? mcp/IMcpToolCaller s)))

(defn agent
  "Build the ACP agent over opts:
     :model   an autonomous.agent.model/IModel (required)
     :tools   MCP server values given to every session
     :connect (fn [mcp-server] server-or-error); default autonomous.agent.mcp/over-http
     :system  base system prompt (string)
     :info    agentInfo {:name :version}, default default-info
     :limits  turn bounds merged over autonomous.agent.turn/default-limits
     :context model context size for usage_update (default 128000)
     :new-id  (fn [] session-id), default random uuid

   Answers the agent value. Throws ex-info on an author error (no model, a
   tool that is not an MCP server)."
  [{:keys [model tools connect system info limits context new-id]}]
  (when-not (satisfies? model/IModel model)
    (throw (ex-info "agent needs a :model implementing autonomous.agent.model/IModel" {})))
  (doseq [t tools]
    (when-not (valid-server? t)
      (throw (ex-info "agent :tools must implement propolis.mcp.ports IMcpToolCatalog and IMcpToolCaller"
                      {:tool t}))))
  (->Agent model
           (vec tools)
           (or connect amcp/over-http)
           (or system "")
           (merge default-info info)
           (merge turn/default-limits limits)
           (or context turn/default-context)
           (or new-id #(str (random-uuid)))
           (atom {})
           (atom false)))

(defn close!
  "Close the agent (java.io.Closeable/close). Cancels every running turn."
  [a]
  (.close ^Closeable a))
