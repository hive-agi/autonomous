(ns autonomous.sandbox.tool
  "L3 Boundary: the session tool autonomous_run. It gives a program its
   Partition, keeps the number of programs at once within bounds, and makes
   each call of a program as the agent's own: the same session, so the same
   grant, runtime, lease, validation and journal."
  (:require [autonomous.bridge.fleet :as fleet]
            [autonomous.domain.answer :as answer]
            [autonomous.sandbox.narrow :as narrow]
            [autonomous.sandbox.run :as run]
            [autonomous.sandbox.schema :as schema]))

(defn sandbox
  "L1 Promote: a sandbox of SandboxConfig `cfg` over `runner`. `clock` (ms)
   and `new-id` are given by tests."
  ([cfg runner]
   (sandbox cfg runner {}))
  ([{:keys [limits programs]} runner {:keys [clock new-id]}]
   {:runner   runner
    :limits   (narrow/operator-limits limits)
    :programs (merge schema/default-programs programs)
    :running  (atom {})
    :clock    (or clock #(System/currentTimeMillis))
    :new-id   (or new-id #(str (random-uuid)))}))

(defn- call-as
  "L3 Boundary: a fn making one call of a program narrowed to `allowed`, as
   `session` makes it on fleet `f`. The name is resolved once: a name that
   cannot be resolved now is refused, and the tool that was checked is the
   one that is called."
  [f session allowed]
  (fn [tool args]
    (answer/let-answer [tool  (narrow/permitted allowed tool)
                        route (fleet/route-tool f session tool)
                        _     (narrow/app-tool (:local route))]
      (fleet/call-routed! f session route args (:caller f)))))

(defn- partition-of
  "L1 Promote: the Partition `id` of a program of `session` that asks for
   `requested` limits."
  [sandbox session requested id]
  {:id     id
   :actor  (:session/actor session)
   :limits (narrow/limits (:limits sandbox) requested)})

(defn- enter!
  "L3 Boundary: count one more program of `actor` as running, or a
   :sandbox/busy refusal."
  [{:keys [running programs]} actor]
  (let [admit      #(narrow/admit % programs actor)
        [before _] (swap-vals! running #(:ok (admit %) %))]
    (admit before)))

(defn- run-in-partition!
  "L2 Pipeline: the RunResult of the program in tool arguments `args`."
  [{:keys [runner clock new-id] :as sandbox} f session {:keys [program limits tools]}]
  (run/run-program! {:runner runner
                     :clock  clock
                     :mark!  new-id
                     :call!  (call-as f session (narrow/tools tools))}
                    (partition-of sandbox session limits (new-id))
                    program))

(defn- run-admitted!
  "L3 Boundary: Ok of the RunResult of `args`' program while there is room
   for it, else the refusal."
  [sandbox f session args]
  (let [actor (:session/actor session)]
    (answer/let-answer [_ (enter! sandbox actor)]
      (try (answer/ok (run-in-partition! sandbox f session args))
           (finally (swap! (:running sandbox) narrow/leave actor))))))

(def ^:private description
  (str "Run a small Clojure program that calls this app's tools, instead of many single calls. "
       "(call \"tool_name\" {:arg 1}) answers the tool's value, or throws when the call is refused; "
       "(calls [[\"tool_name\" {:arg 1}] ..]) makes independent calls together and answers "
       "[{:ok value} or {:error ..} ..]. The program may do what you may do and nothing more. It has "
       "no network, no environment, no files and no threads. The result holds the last value, what was "
       "printed, every call made and, when a budget ended the program, which one. The program runs "
       "again from its start after each `call` or `calls`, with the earlier answers replayed (about a "
       "second each time), so it must make the same calls every time: no clock and no random numbers in "
       "them. Print once, not in a loop: each println is slow there. limits can only lower this "
       "server's maximum; tools narrows the program to those tools."))

(defn entry
  "L1 Promote: the built-in autonomous_run over `sandbox`, shaped like
   autonomous.mcp.builtins/all."
  [sandbox]
  {:id   :autonomous/run
   :spec {:description description
          :scopes      [:read]
          :input       [:map
                        [:program schema/Program]
                        [:limits {:optional true} [:maybe schema/LimitsRequest]]
                        [:tools {:optional true} schema/Tools]]}
   :run  (fn [f session args] {:answer (run-admitted! sandbox f session args) :session session})})
