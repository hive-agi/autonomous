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
            [autonomous.conformance.pattern :as pattern]
            [autonomous.conformance.report :as report]
            [autonomous.domain.answer :as answer]
            [autonomous.runtime.registry :as registry]
            [clojure.string :as str]))

(def ^:private default-wait-ms 30000)

(def ^:private own-flags {"--level" :level "--wait-ms" :wait-ms})

(defn split-args
  "L0 Promote: [own target-args]: the options of this command as a map, and
   the arguments that describe the target."
  [args]
  (loop [[a & more :as args] args own {} rest-args []]
    (cond
      (empty? args)  [own rest-args]
      (own-flags a)  (recur (rest more) (assoc own (own-flags a) (first more)) rest-args)
      :else          (recur more own (conj rest-args a)))))

(defn- err
  "L0 Boundary: print `xs` where they do not mix with the report."
  [& xs]
  (binding [*out* *err*] (apply println xs)))

(defn- minted-token!
  "L1 Boundary: a new runtime token, announced."
  []
  (let [token ((requiring-resolve 'autonomous.bridge.auth/mint))]
    (err "runtime token:" token)
    token))

(defn- runtime-token
  "L2 Collect: Ok of the runtime token the app under test presents: the value
   of the variable `token-env` names, or a minted one when it names none."
  [token-env]
  (let [token (if token-env (System/getenv token-env) (minted-token!))]
    (if (str/blank? token)
      (answer/refusal :config/token-unset (str token-env " is unset or empty"))
      (answer/ok token))))

(defn- wait-for-runtime
  "L2 Collect: Ok true once a runtime is in the directory of channel `ch`, or
   a refusal after `wait-ms`."
  [ch wait-ms]
  (let [deadline (+ (registry/now-ms) wait-ms)]
    (loop []
      (cond
        (seq (:ok (port/-runtimes ch))) (answer/ok true)
        (< (registry/now-ms) deadline)  (do (Thread/sleep 50) (recur))
        :else (answer/refusal :channel/no-runtime (str "no runtime dialed in within " wait-ms " ms"))))))

(defn- listener!
  "L2 Boundary: Ok of a listener as `cfg` has it, which admits the runtime that
   presents `token`; where it listens is announced."
  [cfg token]
  (let [entry ((requiring-resolve 'autonomous.bridge.auth/token-entry)
               token (get-in cfg [:target :target/id]) [:runtime])]
    (answer/let-answer [h ((requiring-resolve 'autonomous.ws.server/start!) (assoc (:ws cfg) :tokens [entry]))]
      (err (str "waiting for a runtime on ws://" (get-in cfg [:ws :bind] "127.0.0.1") ":" (:port h) "/autonomous/ws"))
      (answer/ok h))))

(defn- dialed
  "L3 Pipeline: Ok of the channel to the runtime that dials the listener of
   `cfg` within `wait-ms`."
  [cfg wait-ms]
  (let [ch (channel/make (:target cfg))]
    (answer/let-answer [token (runtime-token (:token-env cfg))
                        _     (listener! cfg token)
                        _     (wait-for-runtime ch wait-ms)]
      (answer/ok ch))))

(defn- parsed
  "L1 Promote: Ok of the options `args` name, or the refusal of the first
   mistake in them."
  [args]
  (let [{:keys [opts errors]} (config/parse-args args)]
    (if (seq errors)
      (answer/refusal :usage (first errors))
      (answer/ok opts))))

(defn- promoted
  "L1 Collect: Ok of the validated configuration `opts` ask for. For --ws
   :token-env names the runtime's token, not a remote's, so it is no part of
   the target."
  [{:keys [ws dir] :as opts}]
  (let [{:keys [ok error]} (config/promote {} {} (cond-> opts ws (dissoc :token-env))
                                           (some-> dir config/read-app-dir))]
    (if error
      (answer/refusal :usage (str (:message error) " " (pr-str (:problems error))))
      (answer/ok ok))))

(defn- configured
  "L2 Pipeline: Ok of the validated configuration of the target `args`
   describe."
  [args]
  (answer/let-answer [opts (parsed args)
                      cfg  (promoted opts)]
    (answer/ok (assoc cfg :token-env (:token-env opts)))))

(defn- opened
  "L3 Pipeline: Ok of the channel to the runtime under test, `cfg` its
   configuration."
  [cfg own]
  (if (= :ws (get-in cfg [:target :target/kind]))
    (dialed cfg (or (some-> (:wait-ms own) parse-long) default-wait-ms))
    (answer/ok (channel/make (:target cfg)))))

(defn- binding-rows
  "L3 Pipeline: Ok of the report rows of the transport itself: an app behind a
   URL must also refuse whoever is not its bridge."
  [cfg suite levels]
  (if (and (= :protocol (get-in cfg [:target :target/kind]))
           (or (empty? levels) (contains? levels "http")))
    (answer/let-answer [row ((requiring-resolve 'autonomous.conformance.http/judge) (:target cfg) suite)]
      (answer/ok [row]))
    (answer/ok [])))

(defn- known-suite
  "L1 Collect: Ok of the conformance data, or a refusal naming the operators
   in it that this runner does not know."
  []
  (let [suite   (conformance/load-json "conformance.json")
        unknown (pattern/unknown suite)]
    (if (seq unknown)
      (answer/refusal :conformance/unknown-operator (str "conformance.json asks what this runner cannot: " (pr-str unknown)))
      (answer/ok suite))))

(defn- judged
  "L4 Pipeline: Ok of the Report on the runtime `args` name."
  [args own]
  (let [levels (into #{} (config/split-on (:level own) ","))]
    (answer/let-answer [suite (known-suite)
                        cfg   (configured args)
                        ch    (opened cfg own)
                        rows  (binding-rows cfg suite levels)]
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
