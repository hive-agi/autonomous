(ns autonomous.cli
  "Command line. Boundary stratum: collects configuration, starts the
   bridge, prints. Commands:

     serve  run the MCP bridge for an app
            --dir PATH         app directory (finds shadow-cljs.edn / port files)
            --build ID         shadow build (default: the first in shadow-cljs.edn)
            --port N | --port-file PATH | --host H | --clj
            --url URL          an app that serves the autonomous protocol
                               itself, in any language (doc/protocol.md)
            --token-env NAME   with --url: the environment variable holding
                               the bearer token the app expects
            --target-id ID     app id (default: the dir name)
                               repeat --dir / --port / --port-file / --url to
                               serve a fleet: tools are named <app>__<tool>
            --fleet            fleet naming even for one target
            --probe-ms N       how long a fleet waits for an app (default 1500)
            --http [HOST:]PORT serve MCP over HTTP instead of stdio
            --ws [HOST:]PORT   listen for runtimes that dial in (production,
                               no nREPL); without --dir/--port the target is
                               --target-id, served over the websocket only
            --ledger memory|datahike [--datahike-path PATH]
            --trace-otlp URL   export collected spans to an OpenTelemetry
                               collector (OTLP/HTTP JSON, e.g.
                               http://localhost:4318/v1/traces)
            --trace-dir DIR    export them as files, --trace-format
                               otlp-json (default) | jsonl | edn
            --trace-poll-ms N  collect spans every N ms, not only when an
                               agent asks (autonomous_trace)
            --sandbox-guest FILE  let agents send programs (autonomous_run),
                               each run in this cljw.wasm (doc/sandbox.md);
                               off without it. --sandbox-cljw PATH names the
                               cljw that hosts it (default: on the PATH)
            --actor NAME --scopes read,write   (stdio identity; --actor or
                               AUTONOMOUS_ACTOR also names the caller of
                               HTTP without tokens)
            --config PATH      EDN file (default ./autonomous.edn)
     token  mint a bearer token
            --actor NAME --scopes read,write
     plan   compile one workflow EDN file to canonical plan EDN
     graph  emit a stable-ID graph from the same compiled plan
     conformance  judge a runtime that speaks the autonomous protocol, in
            any language (autonomous.conformance.cli, doc/protocol.md)

   Only stdout carries MCP in stdio mode; everything else goes to stderr."
  (:require [autonomous.bridge.client :as client]
            [autonomous.bridge.ledger :as ledger]
            [autonomous.bridge.channel :as channel]
            [autonomous.bridge.url :as url]
            [autonomous.config :as config]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [autonomous.mcp.server :as server]
            [autonomous.mcp.stdio :as stdio]
            [autonomous.bridge.fleet :as fleet]
            [autonomous.bridge.trace :as trace]
            [autonomous.domain.naming :as naming]
            [autonomous.sandbox.cljw :as cljw]
            [autonomous.sandbox.tool :as sandbox]
            [clojure.string :as str]
            [clojure.java.io :as io]))

;; HTTP and token minting load on demand: they need hashing and an HTTP
;; server, which ClojureWasm does not have, while stdio serving needs neither.
(defn- http-start! [srv cfg] ((requiring-resolve 'autonomous.mcp.http.start/start!) srv cfg))
(defn- stop-on-exit! [stop!] ((requiring-resolve 'autonomous.mcp.http.start/stop-on-exit!) stop!))
(defn- mint [] ((requiring-resolve 'autonomous.bridge.auth/mint)))
(defn- token-entry [t actor scopes] ((requiring-resolve 'autonomous.bridge.auth/token-entry) t actor scopes))

(defn- err [& xs] (binding [*out* *err*] (apply println xs)))

(defn- start-ws!
  "Start the runtime websocket listener when `cfg` asks for one (--ws).
   Answers nil when it runs (or is not asked for), else the exit code."
  [cfg]
  (when-let [ws (:ws cfg)]
    (let [h ((requiring-resolve 'autonomous.ws.server/start!) (assoc ws :tokens (:tokens cfg)))]
      (if (answer/refused? h)
        (do (err "autonomous serve --ws:" (get-in h [:error :message])) 3)
        (do (stop-on-exit! (get-in h [:ok :stop!]))
            (err (str "autonomous: runtimes dial ws://" (:bind ws "127.0.0.1") ":" (get-in h [:ok :port])
                      "/autonomous/ws (runtime token required)"))
            nil)))))

(defn member-context [cfg ledger target]
  (client/context {:target          target
                   :channel         (channel/make target)
                   :ledger          ledger
                   :call-timeout-ms (:call-timeout-ms cfg)}))

(defn target-label
  "The non-secret target facts startup may print: a url without userinfo,
   query or fragment, and credentials only as the references they are."
  [target]
  (cond-> (select-keys target [:target/kind :target/id :nrepl/host :nrepl/port :nrepl/port-file])
    (:url target) (assoc :url (url/redacted (:url target)))))

(defn- sandbox-builtins
  "L3 Boundary: the built-ins SandboxConfig `cfg` adds: autonomous_run, or
   none without one. Throws when its guest file does not exist."
  [cfg]
  (if cfg [(sandbox/entry (sandbox/sandbox cfg (cljw/runner cfg)))] []))

(defn build-server
  "MCP server for validated `cfg`: one target in single mode, or a fleet of
   :targets sharing one ledger."
  [cfg]
  (let [ledger (some-> (:ledger cfg) ledger/open)
        coll   (trace/collector (select-keys (:trace cfg) [:exporters :cap]))
        tools  (sandbox-builtins (:sandbox cfg))
        srv    (if-let [targets (seq (:targets cfg))]
                 (server/fleet-server
                  (fleet/make (mapv (fn [t] [(:target/id t) (member-context cfg ledger t)]) targets)
                              {:mode :fleet :probe-ms (:probe-ms cfg) :trace coll})
                  tools)
                 (let [t (:target cfg)]
                   (server/fleet-server
                    (fleet/make [[(:target/id t "app") (member-context cfg ledger t)]]
                                {:mode :single :trace coll})
                    tools)))]
    (doseq [[n a] (:failed coll)]
      (err "autonomous: span exporter" n "not started:" (get-in a [:error :message])))
    (when-let [ms (get-in cfg [:trace :poll-ms])]
      (trace/start-poller! coll (:fleet srv) ms))
    srv))

(defn anonymous-grant
  "The grant of every caller of an HTTP server without tokens (loopback
   only): the configured actor (AUTONOMOUS_ACTOR, or --actor, else
   \"local\"), with read and write, the same identity stdio serves with."
  [cfg]
  {:actor (or (:stdio/actor cfg) "local") :scopes #{:read :write}})

(defn http-config
  "Configuration autonomous.mcp.http runs on, from validated `cfg`: its
   :http settings, the tokens, and the anonymous grant."
  [cfg]
  (merge (:http cfg) {:tokens (:tokens cfg) :anonymous (anonymous-grant cfg)}))

(defn http-banner
  "Pure: the stderr line announcing HTTP for `cfg` on `port`. Without
   tokens it names the anonymous actor as naming/quoted-actor shows it, so
   a configured actor (AUTONOMOUS_ACTOR or --actor) with a control, bidi or
   zero-width character is escaped, never written to the terminal."
  [cfg port]
  (str "autonomous: MCP on http://" (get-in cfg [:http :bind] "127.0.0.1") ":" port "/mcp"
       (if (seq (:tokens cfg))
         " (bearer tokens required)"
         (str " (loopback, no tokens, acting as "
              (naming/quoted-actor (:actor (anonymous-grant cfg))) ")"))))

(defn- serve-http!
  "Start HTTP for `cfg`, announce it on stderr and block until the process
   is told to end. Answers the exit code when it cannot start."
  [srv cfg]
  (let [h (http-start! srv (http-config cfg))]
    (if (answer/refused? h)
      (do (err "autonomous serve:" (get-in h [:error :message])) 3)
      (do (stop-on-exit! (get-in h [:ok :stop!]))
          (err (http-banner cfg (get-in h [:ok :port])))
          @(promise)))))

(defn- serve [args]
  (let [{:keys [opts errors]} (config/parse-args args)]
    (if (seq errors)
      (do (err "autonomous serve:" (first errors)) 2)
      (let [file (config/read-file (or (:config opts) "autonomous.edn"))
            res  (config/promote file
                                 (config/read-env (System/getenv))
                                 opts
                                 (when (:dir opts) (config/read-app-dir (:dir opts)))
                                 (config/read-fleet-dirs file opts))]
        (if-let [e (:error res)]
          (do (err "autonomous serve:" (:message e) (pr-str (:problems e))) 2)
          (let [cfg (:ok res)
                srv (try (build-server cfg)
                         (catch Exception start-failure
                           (err "autonomous serve:" (ex-message start-failure))
                           nil))]
            (when srv
              (if (:targets cfg)
                (doseq [t (:targets cfg)] (err "autonomous: fleet target" (pr-str (target-label t))))
                (err "autonomous: target" (pr-str (target-label (:target cfg))))))
            (cond
              (nil? srv) 2
              (start-ws! cfg) 3
              (= :stdio (:transport cfg))
              (do (stdio/serve! srv {:actor (:stdio/actor cfg) :scopes (:stdio/scopes cfg)})
                  0)
              :else
              (serve-http! srv cfg))))))))

(defn- token [args]
  (let [{:keys [opts errors]} (config/parse-args args)]
    (if (or (seq errors) (nil? (:actor opts)))
      (do (err "autonomous token --actor NAME [--scopes read,write]") 2)
      (let [minted (try (let [t (mint)]
                          {:token t
                           :entry (token-entry t (:actor opts)
                                               (config/split-on (or (:scopes opts) "read,write") ","))})
                        (catch Exception no-crypto
                          {:failure (ex-message no-crypto)}))]
        (if-let [why (:failure minted)]
          (do (err "autonomous token: this runtime cannot mint tokens (it needs SecureRandom, base64 and"
                   "SHA-256; ClojureWasm has none yet). Run `bb token` or `clojure -M:token`." why)
              3)
          (do (println "token (give it to the agent, store it like a password; shown once):")
              (println (:token minted))
              (println "config entry (put it in :tokens of autonomous.edn or AUTONOMOUS_TOKENS):")
              (println (wire/print-edn (:entry minted)))
              0))))))

(defn- export-command [command args renderer-qn]
  (if (= 1 (count args))
    (let [compile-file (requiring-resolve 'autonomous.acceptance.export/compile-file)
          render       (requiring-resolve renderer-qn)
          result       (compile-file (first args))]
      (if (answer/ok? result)
        (do (println (render (:ok result))) 0)
        (do (err (wire/print-edn result)) 2)))
    (do (err (wire/print-edn {:error {:type :usage
                                      :message (str "autonomous " command
                                                    " requires one workflow EDN path")}}))
        2)))

(defn- plan-command [args]
  (export-command "plan" args 'autonomous.acceptance.export/print-plan))

(defn- graph-dot [compiled]
  ((requiring-resolve 'autonomous.acceptance.dot/graph->dot)
   ((requiring-resolve 'autonomous.acceptance.export/plan-graph) compiled)))

(defn- render-png! [dot-text output]
  (let [target (java.io.File. output)
        parent (or (.getParentFile target) (java.io.File. "."))
        temporary (try
                    (java.io.File/createTempFile ".autonomous-graph-" ".png" parent)
                    (catch java.io.IOException e
                      (err "autonomous graph: could not create temporary PNG beside output:" (.getMessage e))
                      nil))]
    (if-not temporary
      2
      (try
        (let [process (try
                        (.start (ProcessBuilder. ^java.util.List ["dot" "-Tpng" "-o" (.getPath temporary)]))
                        (catch java.io.IOException e
                          (if (re-find #"(?i)(cannot run program.*dot|error=2|no such file or directory)"
                                       (or (.getMessage e) ""))
                            (do (err "autonomous graph: Graphviz 'dot' is unavailable; install Graphviz to write PNG") nil)
                            (do (err "autonomous graph: could not start Graphviz dot:" (.getMessage e)) nil))))]
          (if-not process
            3
            (do
              (let [error-future (future (with-open [reader (io/reader (.getErrorStream process))]
                                           (slurp reader)))]
                (with-open [stdin (.getOutputStream process)]
                  (.write stdin (.getBytes ^String dot-text "UTF-8")))
                (let [exit (.waitFor process)
                      error @error-future]
                  (if (zero? exit)
                    (do
                      (try
                        (java.nio.file.Files/move (.toPath temporary) (.toPath target)
                                                  (into-array java.nio.file.CopyOption
                                                              [java.nio.file.StandardCopyOption/REPLACE_EXISTING
                                                               java.nio.file.StandardCopyOption/ATOMIC_MOVE]))
                        ;; AtomicMoveNotSupportedException is an IOException that
                        ;; babashka does not expose; a second failure of the plain
                        ;; move still reaches the outer handler.
                        (catch java.io.IOException _
                          (java.nio.file.Files/move (.toPath temporary) (.toPath target)
                                                    (into-array java.nio.file.CopyOption
                                                                [java.nio.file.StandardCopyOption/REPLACE_EXISTING]))))
                      0)
                    (do (err "autonomous graph: Graphviz dot failed:" (str/trim error)) 3)))))))
        (catch Exception e
          (err "autonomous graph: could not write PNG output:" (or (ex-message e) (.getMessage e)))
          2)
        (finally (.delete temporary))))))

(defn- graph-command [args]
  (let [file (first args)
        raw-options (partition 2 (rest args))
        keys (map first raw-options)
        opts (into {} (map vec raw-options))
        format (get opts "--format" "edn")
        output (get opts "--output")
        option-error (cond
                       (nil? file) "a workflow EDN path is required"
                       (not= (* 2 (count raw-options)) (count (rest args))) "every graph option needs a value"
                       (some #(not (contains? #{"--format" "--output"} %)) keys) "unknown graph option"
                       (not= (count keys) (count (distinct keys))) "graph options may not be repeated"
                       :else nil)]
    (cond
      option-error
      (do (err "usage: autonomous graph WORKFLOW.edn [--format edn|dot|png] [--output PATH] (" option-error ")") 2)

      (not (contains? #{"edn" "dot" "png"} format))
      (do (err "autonomous graph: unknown format " (pr-str format) " (expected edn, dot, or png)") 2)

      (and output (not= "png" format))
      (do (err "autonomous graph: --output is supported only with --format png") 2)

      (and (= "png" format) (not output))
      (do (err "autonomous graph: --format png requires --output PATH") 2)

      :else
      (let [result ((requiring-resolve 'autonomous.acceptance.export/compile-file) file)]
        (if (answer/ok? result)
          (case format
            "edn" (do (println ((requiring-resolve 'autonomous.acceptance.export/print-graph) (:ok result))) 0)
            "dot" (do (print (graph-dot (:ok result))) (flush) 0)
            "png" (render-png! (graph-dot (:ok result)) output))
          (do (err (wire/print-edn result)) 2))))))

(defn dispatch
  "Public command dispatch. Plan reads and compiles workflow data without starting a runtime."
  [command args]
  (case command
    "serve" (serve args)
    "token" (token args)
    "plan" (plan-command args)
    "graph" (graph-command args)
    "conformance" ((requiring-resolve 'autonomous.conformance.cli/run) args)
    (do (err "usage: autonomous serve|token|plan|graph|conformance [options]") 2)))

(defn -main [& [command & args]]
  (let [code (dispatch command args)]
    (shutdown-agents)
    (System/exit code)))
