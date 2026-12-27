(ns autonomous.agent.stdio
  "Run an agent over ACP stdio: a thin wrapper over
   propolis.acp.sdk.agent/run-stdio!.

   The ACP SDK (acp-core) is an OPTIONAL dependency: this namespace resolves
   propolis.acp.sdk.agent lazily, only when run! is called, so the core of
   the module loads without the :stdio alias. With it:

     clojure -M:stdio --model gpt-4o-mini --url https://api.example/v1/chat/completions
     clojure -M:stdio --config agent.edn

   or in code:
     (run! (agent/agent {:model (openai/model {:url u :api-key k :model m})
                         :tools [(mcp/over-ring {:handler h})]}))"
  (:refer-clojure :exclude [run!])
  (:require [autonomous.agent :as agent]
            [autonomous.agent.mcp :as amcp]
            [autonomous.agent.openai :as openai]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn run!
  "Run agent `impl` as an ACP agent over stdio (blocks until stdin closes).
   opts: {:agent-info {:name :version :title?}, :cancel-grace-ms n,
   :executor, :mapper}; answers nil."
  ([impl] (run! impl {}))
  ([impl opts]
   ;; hive-dsl 0.6.2 (pinned by hive-providers 0.2.7) has no hive-dsl.resolve,
   ;; so the lazy lookup is a plain requiring-resolve in a try.
   (let [run-stdio! (try (requiring-resolve 'propolis.acp.sdk.agent/run-stdio!)
                         (catch Throwable _ nil))]
     (when-not run-stdio!
       (throw (ex-info "ACP SDK not on the classpath: add the :stdio alias (com.agentclientprotocol/acp-core)"
                       {:alias :stdio})))
     (run-stdio! impl opts))))

(defn- parse-args
  "Parse command line args `args` into a map.
     --config FILE.edn   read the EDN config map from FILE
     --url U --api-key K --model M --system S --max-tokens N --temperature N"
  [args]
  (loop [xs (seq args) acc {}]
    (if-not xs
      acc
      (let [a (first xs)]
        (cond
          (= a "--config")
          (let [path (second xs)
                cfg (try (edn/read-string (slurp path)) (catch Exception _ nil))]
            (recur (nnext xs) (merge cfg acc)))

          (and (string? a) (str/starts-with? a "--"))
          (let [k (keyword (subs a 2))
                v (second xs)]
            (recur (nnext xs) (assoc acc k v)))

          :else (recur (next xs) acc))))
    )
  )

(defn- normalize-opts
  [opts]
  (cond-> opts
    (:max-tokens opts) (assoc :max-tokens (parse-long (str (:max-tokens opts))))
    (:temperature opts) (assoc :temperature (parse-double (str (:temperature opts))))))

(defn -main
  "Entry point for `clojure -M:stdio`. Reads a config from --config FILE.edn
   or flags (see parse-args), builds an agent whose model is the OpenAI
   adapter and whose tools are the http MCP servers named in :mcp-servers,
   then runs it over stdio."
  [& args]
  (let [{:keys [url api-key model system max-tokens temperature mcp-servers info limits]} (normalize-opts (parse-args args))]
    (when-not (and url model)
      (binding [*out* *err*]
        (println "usage: autonomous.agent.stdio --url URL --model MODEL [--api-key KEY] [--system TEXT] [--config FILE.edn]"))
      (System/exit 2))
    (let [opts (cond-> {:url url :api-key api-key :model model}
                 max-tokens (assoc :max-tokens max-tokens)
                 temperature (assoc :temperature temperature))
          servers (vec (map (fn [m]
                              (let [s (amcp/over-http m)]
                                (if (and (map? s) (:propolis/error s))
                                  (throw (ex-info (:message s) {}))
                                  s)))
                            mcp-servers))
          impl (agent/agent (cond-> {:model (openai/model opts)
                                     :tools servers
                                     :system (or system "")}
                              info (assoc :info info)
                              limits (assoc :limits limits)))]
      (run! impl {:agent-info info}))))
