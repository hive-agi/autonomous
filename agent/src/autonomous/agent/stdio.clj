(ns autonomous.agent.stdio
  "Run an agent over ACP stdio: a thin wrapper over
   propolis.acp.sdk.agent/run-stdio!.

   The ACP SDK (acp-core) is an OPTIONAL dependency: this namespace resolves
   propolis.acp.sdk.agent lazily, only when run! is called, so the core of
   the module loads without the :stdio alias. With it:

     clojure -M:stdio --model gpt-4o-mini --url https://api.example/v1/chat/completions \\
       --api-key-env OPENAI_API_KEY
     clojure -M:stdio --config agent.edn

   The key is NEVER a command-line argument (an argument is visible to every
   process listing and to shell history): --api-key-env NAMES the environment
   variable that holds it, and --api-key is refused. The same holds in the
   --config EDN map (:api-key-env, not :api-key).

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
     --config FILE.edn           read the EDN config map from FILE
     --url U --api-key-env NAME  the environment variable holding the API key
     --model M --system S --max-tokens N --temperature N
   --api-key is NOT a flag: a key on the command line is visible to every
   process listing and to shell history. It answers as :api-key with a
   non-string marker so the caller refuses it by name."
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

          (= a "--api-key")
          (recur (nnext xs) (assoc acc :api-key :refused))

          (str/starts-with? (str a) "--api-key=")
          (recur (next xs) (assoc acc :api-key :refused))

          (and (string? a) (str/starts-with? a "--"))
          (let [k (keyword (subs a 2))
                v (second xs)]
            (recur (nnext xs) (assoc acc k v)))

          :else (recur (next xs) acc))))))

(defn- normalize-opts
  [opts]
  (cond-> opts
    (:max-tokens opts) (assoc :max-tokens (parse-long (str (:max-tokens opts))))
    (:temperature opts) (assoc :temperature (parse-double (str (:temperature opts))))))

(defn- api-key-of
  "The API key for opts via its environment variable name :api-key-env.
   Answers [key-or-nil error-or-nil]: :api-key on the command line (or in the
   config) is an error, a named variable that is unset or blank is an error,
   no :api-key-env at all is [nil nil] (keyless endpoint). `env` is (fn [name])."
  [{:keys [api-key api-key-env]} env]
  (cond
    (some? api-key)
    [nil "--api-key is refused: a key on the command line is visible to every process and in shell history; pass --api-key-env NAME instead"]

    (nil? api-key-env)
    [nil nil]

    :else
    (let [k (env (str api-key-env))]
      (if (and (string? k) (not (str/blank? k)))
        [k nil]
        [nil (str "environment variable " api-key-env " is not set or blank")]))))

(defn- run-from
  "Build the agent from parsed `opts` and run it over stdio. Throws on a
   usage or configuration error. Exposed as a value-taking fn so tests can
   call it without System/exit."
  [{:keys [url model system max-tokens temperature mcp-servers info limits]
    :as opts} env]
  (let [[key key-error] (api-key-of opts env)]
    (cond
      (or (nil? url) (nil? model))
      (throw (ex-info (str "usage: autonomous.agent.stdio --url URL --model MODEL "
                           "[--api-key-env NAME] [--system TEXT] [--config FILE.edn]")
                      {:type :usage}))

      key-error
      (throw (ex-info key-error {:type :config}))

      :else
      (let [model-opts (cond-> {:url url :model model}
                         key (assoc :api-key key)
                         max-tokens (assoc :max-tokens max-tokens)
                         temperature (assoc :temperature temperature))
            servers (vec (map (fn [m]
                                (let [s (amcp/over-http m)]
                                  (if (and (map? s) (:propolis/error s))
                                    (throw (ex-info (:message s) {}))
                                    s)))
                              mcp-servers))
            impl (agent/agent (cond-> {:model (openai/model model-opts)
                                       :tools servers
                                       :system (or system "")}
                                info (assoc :info info)
                                limits (assoc :limits limits)))]
        (run! impl {:agent-info info})))))

(defn -main
  "Entry point for `clojure -M:stdio`. Reads a config from --config FILE.edn
   or flags (see parse-args), builds an agent whose model is the OpenAI
   adapter and whose tools are the http MCP servers named in :mcp-servers,
   then runs it over stdio. Exits 2 on a usage or configuration error, with
   the message on stderr."
  [& args]
  (try
    (run-from (normalize-opts (parse-args args)) System/getenv)
    (catch clojure.lang.ExceptionInfo e
      (binding [*out* *err*]
        (println (ex-message e)))
      (System/exit 2))))
