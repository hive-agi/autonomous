(ns autonomous.bb-mcp.mount
  "IAddons as bb-mcp tools. A Mount is a seq of initialized IAddons; this
   turns them into what bb-mcp serves, `bb-mcp.tool/Tool` records, and
   registers those as one tool source (`serve!`).

   Host-agnostic on the addon side (only hive-addon.protocol), bb-mcp-shaped
   on the other (its public seams, bb-mcp.tool and bb-mcp.tool-sources, and
   its call log through autonomous.bb-mcp.call-log)."
  (:require [autonomous.bb-mcp.call-log :as call-log]
            [autonomous.mcp.json :as json]
            [bb-mcp.tool :as tool]
            [clojure.string :as str]
            [hive-addon.protocol :as addon]
            [bb-mcp.tool-sources :as tool-sources]))

(defn- hook
  "Boundary: hook `k` of addon `a`, or nil when it has none or does not
   implement hooks; any other failure is rethrown."
  [a k]
  (try (get (addon/hooks a) k)
       (catch Exception e
         (if (addon/unimplemented-method? e) nil (throw e)))))

(defn result-text
  "Promote: the text of MCP CallToolResult `r`: its text blocks joined."
  [r]
  (str/join "\n\n" (keep :text (:content r))))

(defn ->bb-result
  "Promote: bb-mcp's {:result :error?} of CallToolResult `r`."
  [r]
  {:result (result-text r) :error? (boolean (:isError r))})

(defn ->spec
  "Promote: bb-mcp tool spec {:name :description :schema} of IAddon tool def `t`,
   as JSON data (string keys inside the schema, no nils)."
  [t]
  {:name        (:name t)
   :description (or (:description t) "")
   :schema      (json/->json-data (or (:inputSchema t) {:type "object" :properties {}}))})

(defn ->tool
  "Promote: a bb-mcp NativeTool of IAddon tool def `t`, stamping every call with the
   acting agent `(actor-fn)` and marked so that bb-mcp logs none of them."
  [t actor-fn]
  (call-log/unlogged
   (tool/native-tool (->spec t)
                     (fn [args] (->bb-result ((:handler t) (assoc args :_actor (actor-fn))))))))

(defn- addon-tools
  "Boundary: the tools addon `a` offers now as bb-mcp Tools; [] (logged)
   when it fails to list."
  [a actor-fn]
  (try (mapv #(->tool % actor-fn) (addon/tools a))
       (catch Exception e
         (binding [*out* *err*]
           (println "[autonomous.bb-mcp]" (addon/addon-id a) "tools failed:" (ex-message e)))
         [])))

(defn tools
  "Boundary: every tool the addons of `mount` offer now, as bb-mcp Tools.
   An addon that fails to list contributes none."
  [mount actor-fn]
  (into [] (mapcat #(addon-tools % actor-fn)) mount))

(defn- unlisted
  "Promote: bb-mcp Tool `t` hidden from tools/list and still callable; `t`
   itself when it already is."
  [t]
  (if (tool/deprecated? t)
    t
    (with-meta (tool/forwarding-tool (tool/tool-spec t) #(tool/invoke t %) true) (meta t))))

(def max-gone
  "The most tools of apps that went away a served mount keeps callable."
  256)

(defn with-gone
  "Promote: the Tools `now`, then the Tools of `before` whose names are no
   longer among them, unlisted, the last to go first and at most `max-gone`:
   a call to an app that went away reaches the app's own refusal instead of
   an unknown tool."
  [before now]
  (let [names (into #{} (map tool/tool-name) now)]
    (into (vec now)
          (comp (remove #(contains? names (tool/tool-name %))) (take max-gone) (map unlisted))
          before)))

(defn fingerprint
  "Boundary: one value that moves when any addon's tool list moves."
  [mount]
  (mapv (fn [a] (when-let [f (hook a :mount/fingerprint)] (f))) mount))

(def default-watch-ms
  "How often a served mount is looked at for a changed tool list."
  2000)

(defonce ^:private serial (atom 0))

(defn- new-source-id
  "Boundary: a fresh id to register one served mount under, so stopping it
   removes no other."
  []
  [:autonomous/mount (swap! serial inc)])

(defn- look
  "Boundary: {:fingerprint :tools} of `mount` now, given the look `before`.
   The fingerprint is read first, so a change between the two reads is seen
   by the next look."
  [mount actor-fn before]
  (let [fp (fingerprint mount)]
    {:fingerprint fp :tools (with-gone (:tools before) (tools mount actor-fn))}))

(defn- refresh!
  "Boundary: take a new look into `seen` and tell bb-mcp's clients, when the
   fingerprint of `mount` moved. A look that throws is logged and dropped."
  [mount actor-fn seen]
  (try
    (when (not= (:fingerprint @seen) (fingerprint mount))
      (reset! seen (look mount actor-fn @seen))
      (tool-sources/notify-list-changed!))
    (catch Exception e
      (binding [*out* *err*] (println "[autonomous.bb-mcp] watcher:" (ex-message e))))))

(defn serve!
  "Boundary: register the tools of `mount` as one bb-mcp tool source; answers
   the zero-arg fn that removes it. bb-mcp asks its sources on every lookup,
   so the source answers the last look and never waits for an app; a watcher
   looks again every :watch-ms (default 2000; 0: never). The first look is
   taken here, so this call does wait for the apps. opts :actor is the
   zero-arg fn naming who acts. The calls of these tools are kept out of
   bb-mcp's log. An empty mount registers nothing."
  [mount {:keys [actor watch-ms] :or {actor (constantly "coordinator") watch-ms default-watch-ms}}]
  (if (empty? mount)
    (constantly nil)
    (let [seen     (atom (look mount actor nil))
          id       (new-source-id)
          running? (atom true)]
      (call-log/install!)
      (tool-sources/register! id #(:tools @seen))
      (when (pos? watch-ms)
        (future
          (loop []
            (Thread/sleep (long watch-ms))
            (when @running?
              (refresh! mount actor seen)
              (recur)))))
      (fn []
        (reset! running? false)
        (tool-sources/unregister! id)))))

(defn actor
  "Promote: the agent a bb-mcp head acts as, from its environment `env` (a
   map): the ling id bb-mcp stamps (BB_MCP_AGENT_ID, BB_MCP_CLIENT_ID,
   CLAUDE_SWARM_SLAVE_ID), else \"coordinator\"."
  [env]
  (or (some #(let [v (get env %)] (when-not (str/blank? v) v))
            ["BB_MCP_AGENT_ID" "BB_MCP_CLIENT_ID" "CLAUDE_SWARM_SLAVE_ID"])
      "coordinator"))
