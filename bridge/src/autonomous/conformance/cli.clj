(ns autonomous.conformance.cli
  "`autonomous conformance`: judge a running app that registered the kit
   (autonomous.conformance). Boundary stratum.

     autonomous conformance --url http://127.0.0.1:8080/autonomous [--token-env NAME]
     autonomous conformance --ws 7070 [--token-env NAME] [--wait-ms N]
     autonomous conformance --port 7888 --clj

     --level core,lease   only these levels, each of which must be supported

   With --url the endpoint itself is judged too, as level http: whom it
   serves and how it refuses everyone else.

   With --ws the app dials in: the command listens, waits for one runtime
   and judges it. The runtime token is the value of the variable --token-env
   names; without the option one is minted and printed.

   Exits 0 when the runtime is conformant, 1 when it is not, 2 when it could
   not be asked."
  (:require [autonomous.bridge.channel :as channel]
            [autonomous.bridge.port :as port]
            [autonomous.config :as config]
            [autonomous.conformance :as conformance]
            [autonomous.conformance.report :as report]
            [autonomous.domain.answer :as answer]
            [autonomous.runtime.registry :as registry]
            [clojure.string :as str]))

(def ^:private default-wait-ms 30000)

(def ^:private own-flags {"--level" :level "--wait-ms" :wait-ms})

(defn split-args
  "Promote: [own target-args]: the options of this command as a map, and
   the arguments that describe the target."
  [args]
  (loop [[a & more :as args] args own {} rest-args []]
    (cond
      (empty? args)  [own rest-args]
      (own-flags a)  (recur (rest more) (assoc own (own-flags a) (first more)) rest-args)
      :else          (recur more own (conj rest-args a)))))

(defn- err [& xs] (binding [*out* *err*] (apply println xs)))

(defn- runtime-token
  "Ok of the runtime token the app under test presents: the value of the
   variable `token-env` names, else a minted one, announced."
  [token-env]
  (if token-env
    (let [t (System/getenv token-env)]
      (if (str/blank? t)
        (answer/refusal :config/token-unset (str token-env " is unset or empty"))
        (answer/ok t)))
    (let [t ((requiring-resolve 'autonomous.bridge.auth/mint))]
      (err "runtime token:" t)
      (answer/ok t))))

(defn- wait-for-runtime
  "Ok true once a runtime is in the directory of channel `ch`, or a refusal
   after `wait-ms`."
  [ch wait-ms]
  (let [deadline (+ (registry/now-ms) wait-ms)]
    (loop []
      (cond
        (seq (:ok (port/-runtimes ch))) (answer/ok true)
        (< (registry/now-ms) deadline)  (do (Thread/sleep 50) (recur))
        :else (answer/refusal :channel/no-runtime (str "no runtime dialed in within " wait-ms " ms"))))))

(defn- listen
  "Ok of the channel to the runtime that dials the listener of `cfg`."
  [cfg token-env wait-ms]
  (answer/let-answer
   [token (runtime-token token-env)
    entry (answer/ok ((requiring-resolve 'autonomous.bridge.auth/token-entry)
                      token (get-in cfg [:target :target/id]) [:runtime]))
    ch    (answer/ok (channel/make (:target cfg)))
    h     ((requiring-resolve 'autonomous.ws.server/start!) (assoc (:ws cfg) :tokens [entry]))]
   (err (str "waiting for a runtime on ws://" (get-in cfg [:ws :bind] "127.0.0.1") ":" (:port h) "/autonomous/ws"))
   (answer/let-answer [_ (wait-for-runtime ch wait-ms)]
     (answer/ok ch))))

(defn- configured
  "Ok of the validated configuration of the target `args` describe."
  [args]
  (let [{:keys [opts errors]} (config/parse-args args)
        ;; for --ws the option names the runtime's token, not a remote's
        promoted (when (empty? errors)
                   (config/promote {} {} (cond-> opts (:ws opts) (dissoc :token-env))
                                   (when (:dir opts) (config/read-app-dir (:dir opts)))))]
    (cond
      (seq errors)      (answer/refusal :usage (first errors))
      (:error promoted) (answer/refusal :usage (str (:message (:error promoted)) " "
                                                    (pr-str (:problems (:error promoted)))))
      :else             (answer/ok (assoc (:ok promoted) :token-env (:token-env opts))))))

(defn- opened
  "Ok of the channel to the runtime under test, `cfg` its configuration."
  [cfg own]
  (if (= :ws (get-in cfg [:target :target/kind]))
    (listen cfg (:token-env cfg) (or (some-> (:wait-ms own) parse-long) default-wait-ms))
    (answer/ok (channel/make (:target cfg)))))

(defn- binding-rows
  "Ok of the report rows of the transport itself: an app behind a URL must
   also refuse whoever is not its bridge."
  [cfg suite levels]
  (if (and (= :protocol (get-in cfg [:target :target/kind]))
           (or (empty? levels) (contains? levels "http")))
    (answer/let-answer [row ((requiring-resolve 'autonomous.conformance.http/judge) (:target cfg) suite)]
      (answer/ok [row]))
    (answer/ok [])))

(defn- judged
  "Ok of the Report on the runtime `args` name."
  [args own]
  (let [suite  (conformance/load-json "conformance.json")
        levels (into #{} (config/split-on (:level own) ","))]
    (answer/let-answer [cfg  (configured args)
                        ch   (opened cfg own)
                        rows (binding-rows cfg suite levels)]
      (answer/ok (into (conformance/run-suite (conformance/channel-send ch nil) {:levels levels :suite suite})
                       rows)))))

(defn- told!
  "L3 Boundary: print Report `rows`; the exit code of its verdict."
  [rows]
  (run! println (report/lines rows))
  (if (report/conformant? rows) 0 1))

(defn run
  "L4 Boundary: judge the runtime `args` name, print the report, answer the
   exit code."
  [args]
  (let [[own target-args] (split-args args)
        {:keys [ok error]} (judged target-args own)]
    (if error
      (do (err "autonomous conformance:" (:message error)) 2)
      (told! ok))))
