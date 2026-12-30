(ns autonomous.sandbox.tool-test
  "autonomous_run through the MCP server, over a fake runner: what a program
   may do, as whom, and within which bounds."
  (:require [autonomous.bridge.client :as client]
            [autonomous.bridge.port :as port]
            [autonomous.sandbox.tool :as tool]
            [autonomous.cli :as cli]
            [autonomous.config :as config]
            [autonomous.mcp.json :as json]
            [autonomous.mcp.server :as server]
            [autonomous.sandbox.kit :as kit]
            [autonomous.sandbox.run :as run]
            [autonomous.sandbox.schema :as schema]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [autonomous.approval :as approval]
            [autonomous.core :as a]
            [autonomous.decorator :as decorator]
            [autonomous.domain.fleet :as fleet]
            [autonomous.bridge.fleet :as bridge-fleet]
            [autonomous.bridge.ledger :as ledger]))

(def ^:private agent-1 (kit/agent-session "agent-1"))

(defn- run-calls
  "{:result :bridge :runner} of a program of `session` that makes `calls`."
  [session calls args]
  (let [runner (kit/fake (kit/asking calls))
        b      (kit/bridge runner {})]
    {:result (:ok (kit/run-as b session (merge {:program "p"} args))) :bridge b :runner runner}))

(deftest a-call-of-a-program-is-the-agents-own-call
  (let [{:keys [result bridge runner]} (run-calls agent-1 [["demo/add" {:n 1}] ["demo_add" {:n 2}]] {})]
    (is (m/validate schema/RunResult result))
    (is (= [{:ok {:sum 2 :by "agent-1"}} {:ok {:sum 3 :by "agent-1"}}] (:value result)))
    (is (= [{:tool "demo/add" :outcome :ok} {:tool "demo_add" :outcome :ok}] (:calls result)))
    (is (= [["agent-1" "demo_add" :ok] ["agent-1" "demo_add" :ok]] (kit/journaled bridge)))
    (testing "every step has a mark of its own"
      (is (= 3 (:steps result) (count (set (map :mark @(:steps runner)))))))))

(deftest what-the-agent-may-not-do-the-app-refuses-and-journals-as-that-agent
  (let [{:keys [result bridge]} (run-calls agent-1 [["demo/wipe" {}] ["demo/add" {:n "x"}] ["nope" {}]] {})]
    (is (= [:forbidden :invalid-args :unknown-tool] (map :outcome (:calls result))))
    (is (= [["agent-1" "demo_wipe" :forbidden] ["agent-1" "demo_add" :invalid-args] ["agent-1" "nope" :unknown-tool]]
           (kit/journaled bridge))))
  (testing "a read-only agent's program only reads"
    (let [{:keys [result bridge]} (run-calls (kit/agent-session "reader" #{:read}) [["demo/note" {}] ["demo/add" {:n 1}]] {})]
      (is (= [:ok :forbidden] (map :outcome (:calls result))))
      (is (= [["reader" "demo_note" :ok] ["reader" "demo_add" :forbidden]] (kit/journaled bridge))))))

(defrecord RemoteBridge [asked]
  port/IRuntimeChannel
  (-send [_ request _runtime-id]
    (swap! asked conj (:tool request))
    {:ok {:attached "local"}}))

(deftest a-session-tool-is-out-of-reach-whatever-the-target-is
  (let [asked  (atom [])
        remote (client/context {:target {:target/kind :http :target/id "b"} :channel (->RemoteBridge asked)})
        names  ["autonomous_whoami" "autonomous/attach" "autonomous_lease" "autonomous_runtimes" "autonomous_release"
                "b__autonomous_attach" "b__c__autonomous_attach" "autonomous_a_tool_of_a_later_version"]
        runner (kit/fake (kit/asking (mapv (fn [n] [n {:runtime_id "local"}]) names)))
        srv    (server/server remote [(tool/entry (tool/sandbox {} runner))])
        run    #(:ok (kit/run-as {:srv srv} agent-1 (merge {:program "p"} %)))]
    (doseq [args [{} {:tools names}]]
      (is (= (repeat (count names) :sandbox/session-tool) (map :outcome (:calls (run args))))))
    (is (= [] @asked) "the remote bridge was never asked")))

(defrecord RemoteFleet [tools asked before-list]
  port/IRuntimeChannel
  (-send [_ {:keys [op tool]} _runtime-id]
    (when (= :call op) (swap! asked conj tool))
    (if (= :manifest op)
      (or (before-list)
          {:ok {:protocol 1 :version 1 :app {:name "b" :description "b"} :resources []
                :tools (mapv (fn [t] {:name t :description t :input-schema {:type "object"}}) tools)}})
      {:ok {:ran tool}}))
  port/IRuntimeDirectory
  (-runtimes [_] {:ok [{:runtime/id "1"}]}))

(def ^:private long-app "production-orders-service")
(def ^:private attach "production-payments-east__autonomous_attach")
(def ^:private refund "production-payments-east__orders_refund_everything")

(defn- shortened
  "The name a fleet lists `tool` of the app `long-app` under."
  [tool]
  (fleet/exposed-name (fleet/prefix long-app) tool))

(defn- before-a-remote-fleet
  "{:fleet :asked :run} of a bridge in `mode` whose one app is a fleet that
   lists `tools`. :run answers the outcomes of the calls a program makes of
   `names`, :asked holds the tools that fleet was asked to run. `before-list`
   is called at each look at its list and may answer in its place."
  [mode tools before-list]
  (let [asked  (atom [])
        remote (client/context {:target {:target/kind :http :target/id long-app}
                                :channel (->RemoteFleet tools asked before-list)
                                :ledger (ledger/open {:ledger/kind :memory}) :drain :inline})
        f      (bridge-fleet/make [[long-app remote]] {:mode mode :probe-ms 500})]
    {:fleet f
     :asked asked
     :run   (fn [names args]
              (let [runner (kit/fake (kit/asking (mapv (fn [n] [n {}]) names)))
                    srv    (server/fleet-server f [(tool/entry (tool/sandbox {} runner))])]
                (map :outcome (:calls (:ok (kit/run-as {:srv srv} agent-1 (merge {:program "p"} args)))))))}))

(deftest a-session-tool-is-out-of-reach-behind-a-shortened-name-too
  (let [{:keys [asked run]} (before-a-remote-fleet :fleet [attach refund] (constantly nil))
        names (mapv shortened [attach refund])]
    (is (every? fleet/cut? names) "neither name shows the tool it stands for")
    (doseq [args [{} {:tools names}]]
      (is (= [:sandbox/session-tool :ok] (run names args))))
    (is (= [refund refund] @asked) "the remote bridge was asked for the app's tool only")))

(deftest a-session-tool-is-out-of-reach-while-the-tool-list-is-unknown
  (let [names (mapv shortened [attach attach refund])]
    (testing "the first look at the list is refused"
      (let [looks (atom 0)
            {:keys [asked run]} (before-a-remote-fleet :fleet [attach refund]
                                                       #(when (= 1 (swap! looks inc))
                                                          {:error {:type :channel/unreachable :message "not up yet"}}))]
        (is (= [:channel/unreachable :sandbox/session-tool :ok] (run names {})))
        (is (= [refund] @asked))))
    (testing "the list comes after the first look gave up"
      (let [gave-up (promise)
            {:keys [asked run] f :fleet} (before-a-remote-fleet :fleet [attach refund] #(do (deref gave-up 10000 nil) nil))]
        (add-watch (:last f) ::slow
                   (fn [_ _ _ views]
                     (when (some #(= :slow (get-in % [:probe :status])) (vals views)) (deliver gave-up true))))
        (is (= [:target/slow :sandbox/session-tool :ok] (run names {})))
        (is (= [refund] @asked))))))

(deftest a-name-another-fleet-shortened-is-not-called
  (let [listed (mapv shortened [attach refund])
        plain  "orders__list-subscription"]
    (doseq [[mode names] {:single (conj listed plain) :fleet (mapv shortened (conj listed plain))}]
      (testing mode
        (let [{:keys [asked run]} (before-a-remote-fleet mode (conj listed plain) (constantly nil))]
          (is (= [:sandbox/hidden-tool :sandbox/hidden-tool :ok] (run names {})))
          (is (= [plain] @asked) "a name that ends like a shortened one but is whole hides nothing"))))))

(deftest tools-narrow-the-grant-and-never-widen-it
  (let [{:keys [result bridge]} (run-calls agent-1 [["demo/add" {:n 1}] ["demo/note" {}]] {:tools ["demo/note"]})]
    (is (= [:sandbox/tool-not-listed :ok] (map :outcome (:calls result))))
    (is (= [["agent-1" "demo_note" :ok]] (kit/journaled bridge)) "the app never saw the other call"))
  (let [{:keys [result]} (run-calls agent-1 [["demo/wipe" {}]] {:tools ["demo/wipe"]})]
    (is (= [:forbidden] (map :outcome (:calls result))))))

(deftest a-lease-of-another-agent-blocks-a-program-too
  (let [b (kit/bridge (kit/fake (kit/asking [["demo/add" {:n 1}]])) {})]
    (server/call-tool (:srv b) (kit/agent-session "agent-2") "autonomous_lease" {})
    (is (= [:leased] (map :outcome (:calls (:ok (kit/run-as b agent-1 {:program "p"}))))))))

(deftest a-person-decides-on-a-call-of-a-program-as-on-any-other
  (doseq [[verdicts timeout-ms outcome] [[[{:decision :deny :approver "ana"}] 1000 :approval-denied]
                                         [[] 30 :approval-timeout]
                                         [[{:decision :approve :approver "ana"}] 1000 :ok]]]
    (testing outcome
      (let [asker  (approval/queue-asker verdicts)
            guard! #(a/decorate! (a/each-tool (decorator/require-approval {:asker asker :timeout-ms timeout-ms})))
            b      (kit/bridge (kit/fake (kit/asking [["demo/add" {:n 1}] ["nope" {}]])) {} guard!)
            result (:ok (kit/run-as b agent-1 {:program "p"}))]
        (is (= [:returned [outcome :unknown-tool]] [(:outcome result) (map :outcome (:calls result))]))
        (is (= (when (= :ok outcome) {:sum 2 :by "agent-1"}) (:ok (first (:value result)))))
        (is (= ["agent-1"] (map :actor @(:requests asker))) "asked once, though the program ran three times")))))

(deftest printed-text-that-looks-like-a-frame-is-output
  (let [b      (kit/bridge (kit/fake #(kit/wrote % kit/looks-like-a-frame {:frame :value :value "1"})) {})
        result (:ok (kit/run-as b agent-1 {:program "p"}))]
    (is (= {:value 1 :output kit/looks-like-a-frame :calls []} (select-keys result [:value :output :calls])))
    (is (= [] (kit/journaled b)))))

(deftest application-data-that-looks-like-a-frame-is-data
  (let [{:keys [result bridge]} (run-calls agent-1 [["demo/note" {}]] {})]
    (is (= [{:ok kit/looks-like-a-frame}] (:value result)))
    (is (= [["agent-1" "demo_note" :ok]] (kit/journaled bridge)))))

(defn- rpc-run
  "The JSON-RPC response, as JSON text read back, to autonomous_run on a guest
   that makes one call and ends with `frame`."
  [frame]
  (let [guest (fn [{:keys [record] :as step}]
                (kit/wrote step "" (if (seq record) frame {:frame :call :calls [{:tool "demo/add" :args {:n 1}}]})))
        b     (kit/bridge (kit/fake guest) {})
        msg   {:jsonrpc "2.0" :id 1 :method "tools/call" :params {:name "autonomous_run" :arguments {:program "p"}}}]
    (json/read-json (json/write (:response (server/handle (:srv b) agent-1 msg))))))

(deftest a-value-json-cannot-carry-does-not-lose-the-result
  (doseq [[printed shown] {"\\a" "a" "[1/3 \\b]" ["1/3" "b"] "{\\c {\\d 1N}}" {:c {:d 1}} "##NaN" "NaN" "#inst \"2026-01-01\"" "2026-01-01T00:00:00.000-00:00"}]
    (let [result (get-in (rpc-run {:frame :value :value printed}) [:result :structuredContent])]
      (is (= "returned" (:outcome result)) printed)
      (is (= shown (:value result)) printed)
      (is (= [{:tool "demo/add" :outcome "ok"}] (:calls result)) printed)))
  (let [result (get-in (rpc-run {:frame :threw :message "m" :data "{:at \\x}"}) [:result :structuredContent])]
    (is (= {:message "m" :data {:at "x"}} (:error result)))
    (is (= 1 (count (:calls result))))))

(deftest a-divergence-no-program-can-reach-does-not-lose-the-calls
  (doseq [[at outcome] {Long/MAX_VALUE "died", 1001 "died", 1000 "diverged"}]
    (testing at
      (let [{:keys [error result]} (rpc-run {:frame :diverged :at at})]
        (is (nil? error))
        (is (= outcome (get-in result [:structuredContent :outcome])))
        (is (= [{:tool "demo/add" :outcome "ok"}] (get-in result [:structuredContent :calls])))))))

(deftest limits-are-the-operators-or-lower
  (let [b      (kit/bridge (kit/fake (kit/asking [])) {:limits {:calls 5 :time 9000}})
        limits #(:limits (:ok (kit/run-as b agent-1 {:program "p" :limits %})))]
    (is (= [5 9000] ((juxt :calls :time) (limits {:calls 1000 :time 60000}))))
    (is (= [1 9000] ((juxt :calls :time) (limits {:calls 1}))))
    (is (= :invalid-args (get-in (kit/run-as b agent-1 {:program "p" :limits {:calls 1000000}}) [:error :type])))
    (is (= :invalid-args (get-in (kit/run-as b agent-1 {:program ""}) [:error :type])))))

(deftest a-program-out-of-time-makes-no-further-call
  (let [now    (atom 0)
        made   (atom 0)
        result (run/run-program! {:runner (kit/fake (kit/asking (vec (repeat 9 ["t" {}]))))
                                  :clock  #(deref now)
                                  :mark!  #(str (random-uuid))
                                  :call!  (fn [_ _] (swap! now + 40) (swap! made inc) {:ok 1})}
                                 {:id "p" :actor "a" :limits (assoc schema/default-limits :time 100)}
                                 "p")]
    (is (= [:ended :time :bridge] ((juxt :outcome :budget :evidence) result)))
    (is (= 3 @made (count (:calls result))))))

(defn- burning
  "A guest that uses `need` units of fuel before each thing it does, and is
   stopped when its step has fewer; else as `guest`."
  [need guest]
  (fn [step]
    (if (< (get-in step [:limits :fuel]) need)
      {:ok {:exit 1 :out "" :err "" :full? false :trap :fuel}}
      (guest step))))

(deftest fuel-is-for-the-whole-program
  (let [run (fn [fuel need n]
              (let [runner (kit/fake (burning need (kit/asking (vec (repeat n ["demo/add" {:n 1}])))))
                    b      (kit/bridge runner {:limits {:fuel fuel}})
                    result (:ok (kit/run-as b agent-1 {:program "p"}))]
                [(:outcome result) (:budget result) (reduce + (map #(get-in % [:limits :fuel]) @(:steps runner)))
                 (count (:calls result)) (count (kit/journaled b))]))]
    (testing "a program that burns 27M before each of 4 calls does not get 5 times its 30M"
      (let [[outcome budget burnt] (run 30000000 27000000 4)]
        (is (= [:ended :fuel] [outcome budget]))
        (is (<= burnt 30000000))))
    (testing "a step stopped for fuel runs again with more, and no call is made twice"
      (let [[outcome _ burnt calls journaled] (run 1000000000 27000000 4)]
        (is (= [:returned 4 4] [outcome calls journaled]))
        (is (<= burnt 1000000000))))
    (testing "every call the program may make has its share"
      (is (= [:returned 50] ((juxt first #(nth % 3)) (run (:fuel schema/default-limits) 3000000 50)))))
    (testing "no call is made whose answer the program has no fuel left to read"
      (is (= [:ended :fuel 5000000 0 0] (run 5000000 3000000 1))))))

(deftest a-call-that-throws-is-an-error-of-that-call
  (let [result (run/run-program! {:runner (kit/fake (kit/asking [["t" {:n 1}] ["t" {:n 2}]]))
                                  :clock  (constantly 0)
                                  :mark!  #(str (random-uuid))
                                  :call!  (fn [_ {:keys [n]}] (if (= 2 n) (throw (ex-info "boom" {:at n})) {:ok n}))}
                                 {:id "p" :actor "a" :limits schema/default-limits}
                                 "p")]
    (is (= [:returned [:ok :tool-threw]] [(:outcome result) (map :outcome (:calls result))]))))

(deftest an-answer-that-is-none-is-a-malformed-one-of-that-call
  (doseq [odd [{:error "boom"} {:error nil} {:ok 1 :error "boom"} {:pending 7} {} nil 42 "text"]]
    (testing (pr-str odd)
      (let [result (run/run-program! {:runner (kit/fake (kit/asking [["t" {:n 1}] ["t" {:n 2}] ["t" {:n 3}]]))
                                      :clock  (constantly 0)
                                      :mark!  #(str (random-uuid))
                                      :call!  (fn [_ {:keys [n]}] (if (= 2 n) odd {:ok n}))}
                                     {:id "p" :actor "a" :limits schema/default-limits}
                                     "p")]
        (is (= [:returned [:ok :malformed :ok]] [(:outcome result) (map :outcome (:calls result))]))
        (is (m/validate schema/RunResult result))))))

(deftest a-runner-that-cannot-run-is-said-so
  (let [b (kit/bridge (kit/fake (constantly {:error {:type :sandbox/host-failed :message "no cljw"}})) {})]
    (is (= [:died "no cljw"] ((juxt :outcome :reason) (:ok (kit/run-as b agent-1 {:program "p"})))))))

(deftest one-agents-program-leaves-room-for-the-others
  (let [inside (promise)
        go     (promise)
        b      (kit/bridge (kit/fake (fn [step] (deliver inside true) @go (kit/wrote step "" {:frame :value :value "1"}))) {})
        first-run (future (kit/run-as b agent-1 {:program "p"}))]
    (is (true? (deref inside 5000 false)))
    (is (= :sandbox/busy (get-in (kit/run-as b agent-1 {:program "p"}) [:error :type])))
    (is (= {:sum 2 :by "agent-1"} (:ok (:answer (server/call-tool (:srv b) agent-1 "demo_add" {:n 1})))) "single calls go on")
    (let [other (future (kit/run-as b (kit/agent-session "agent-2") {:program "p"}))]
      (deliver go true)
      (is (= [1 1] (map #(:value (:ok (deref % 5000 nil))) [first-run other]))))
    (is (= 1 (:value (:ok (kit/run-as b agent-1 {:program "p"})))) "the room is given back")))

(deftest the-callers-coordinate-reaches-the-calls-of-a-program
  (let [seen (atom nil)
        srv  (assoc-in (:srv (kit/bridge (kit/fake (kit/asking [])) {})) [:builtins "autonomous_run" :run]
                       (fn [f session _] (reset! seen (:caller f)) {:answer {:ok 1} :session session}))]
    (server/call-tool srv agent-1 "autonomous_run" {:program "p"} {:run/task-id "card"})
    (is (= {:run/task-id "card"} @seen))))

;; =============================================================================
;; Off unless the operator turns it on
;; =============================================================================

(defn- promoted [file args]
  (config/promote file {} (:opts (config/parse-args (into ["--port" "7000"] args))) nil))

(deftest the-sandbox-is-off-unless-configured
  (is (nil? (:sandbox (:ok (promoted {} [])))))
  (is (= {:guest "g.wasm"} (:sandbox (:ok (promoted {} ["--sandbox-guest" "g.wasm"])))))
  (is (= {:guest "g.wasm" :cljw "/x/cljw" :limits {:calls 3}}
         (:sandbox (:ok (promoted {:sandbox {:guest "old" :limits {:calls 3}}}
                                  ["--sandbox-guest" "g.wasm" "--sandbox-cljw" "/x/cljw"])))))
  (is (:error (promoted {:sandbox {:limits {:calls 3}}} [])) "a guest file is needed")
  (is (:error (promoted {:sandbox {:guest "g" :limits {:call 3}}} [])) "a misspelled budget"))

(deftest the-tool-exists-only-with-a-guest-file
  (let [names #(set (keys (:builtins (cli/build-server (:ok (promoted {} %))))))]
    (is (not (contains? (names []) "autonomous_run")))
    (is (contains? (names ["--sandbox-guest" "deps.edn"]) "autonomous_run"))
    (is (thrown? Exception (names ["--sandbox-guest" "no-such.wasm"])))))
