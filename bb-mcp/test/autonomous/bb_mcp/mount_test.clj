(ns autonomous.bb-mcp.mount-test
  "The fleet mounted in an unmodified bb-mcp server: the IAddon over a stub
   fleet, the bb-mcp Tool adapter, and bb-mcp's own run-server with the
   fleet registered as a tool source (one tools/list, app calls as the
   head's agent, listChanged advertised). Stub channels, no
   network, no JVM: runs on babashka."
  (:require [autonomous.bb-mcp.addon :as fa]
            [bb-mcp.tool-sources :as tool-sources]
            [autonomous.bb-mcp.main :as main]
            [autonomous.bb-mcp.mount :as mount]
            [autonomous.bridge.client :as client]
            [autonomous.bridge.fleet :as bf]
            [autonomous.bridge.ledger :as ledger]
            [autonomous.bridge.port :as port]
            [autonomous.bridge.session :as s]
            [autonomous.mcp.server :as server]
            [bb-mcp.core :as bb]
            [bb-mcp.protocol :as proto]
            [clojure.test :refer [deftest is testing]]
            [hive-addon.protocol :as addon]
            [bb-mcp.tool :as tool]))

(defrecord StubChannel [respond]
  port/IRuntimeChannel
  (-send [_ request runtime-id] (respond request runtime-id))
  port/IRuntimeDirectory
  (-runtimes [_] {:ok [{:runtime/id 1}]}))

(defn- app [app-name tools]
  (fn [{:keys [op tool actor]} _rid]
    (case op
      :manifest {:ok {:protocol 1 :version 1 :app {:name app-name :description app-name}
                      :tools (mapv (fn [t] {:name t :description t :input-schema {:type "object"}}) tools)
                      :resources []}}
      :call     {:ok {:app app-name :tool tool :by actor}}
      :journal  {:ok {:epoch 1 :seq 0 :entries []}}
      {:ok {}})))

(def ^:private down (fn [_ _] {:error {:type :channel/connect-failed :message "down"}}))

(defn- fleet-server [pairs]
  (let [l (ledger/open {:ledger/kind :memory})]
    (server/fleet-server
     (bf/make (mapv (fn [[tid r]]
                      [tid (client/context {:target {:target/id tid} :channel (->StubChannel r)
                                            :ledger l :drain :inline :call-timeout-ms 100})])
                    pairs)
              {:mode :fleet :probe-ms 150}))))

(defn- started [pairs]
  (let [a (fa/make-addon {:server (fleet-server pairs) :actor "coordinator"})]
    (addon/initialize! a {})
    a))

(def ^:private two-apps [["todo" (app "todo" ["todo_add"])] ["orders" (app "orders" ["refund"])]])

(deftest the-addon-lists-and-calls-the-fleet
  (let [a     (started two-apps)
        names (set (map :name (addon/tools a)))]
    (is (= "autonomous.fleet" (addon/addon-id a)))
    (is (:already-initialized? (addon/initialize! a {})))
    (is (every? names ["todo__todo_add" "orders__refund" "autonomous_apps"]))
    (testing "ownership is by fleet name; bb-mcp's names are never claimed"
      (let [owns? (:mount/owns? (addon/hooks a))]
        (is (owns? "todo__todo_add"))
        (is (owns? "autonomous_apps"))
        (is (not (owns? "bash")))
        (is (not (owns? "clojure_eval")))
        (is (not (owns? "memory")))))
    (testing "a call acts as the stamped agent, routing keys stripped"
      (let [r ((:mount/call (addon/hooks a)) "orders__refund" {:_actor "ling-7" :_caller_id "x" :amount 3})]
        (is (not (:isError r)))
        (is (= {:app "orders" :tool "refund" :by "ling-7"} (:structuredContent r)))))
    (is (= :ok (:status (addon/health a))))
    (addon/shutdown! a)
    (is (= [] (addon/tools a)))
    (is (= :down (:status (addon/health a))))))

(deftest a-down-app-hides-only-itself
  (let [a     (started [["todo" (app "todo" ["todo_add"])] ["orders" down]])
        names (set (map :name (addon/tools a)))]
    (is (contains? names "todo__todo_add"))
    (is (not-any? #(re-find #"^orders__" %) names))
    (is (= :degraded (:status (addon/health a))))))

(def ^:private refused-actor "intruder")

(defn- refusing
  "App `app-name` with `tools` that refuses `refused-actor` its listing."
  [app-name tools]
  (let [serve (app app-name tools)]
    (fn [req rid]
      (if (and (= :manifest (:op req)) (= refused-actor (:actor req)))
        {:error {:type :channel/remote-refused :message "unknown agent"}}
        (serve req rid)))))

(deftest health-is-per-target-not-per-actor
  (let [srv (fleet-server [["todo" (refusing "todo" ["todo_add"])] ["orders" (app "orders" ["refund"])]])
        a   (fa/make-addon {:server srv :actor "coordinator"})]
    (addon/initialize! a {})
    (bf/probe (:fleet srv) (s/open-session refused-actor {:actor refused-actor :scopes #{:read}}))
    (addon/tools a)
    (is (= {:status :ok :apps-status {"orders" :up "todo" :up}}
           (let [h (addon/health a)] {:status (:status h) :apps-status (get-in h [:details :status])}))
        "another agent reaching the target later clears one agent's refusal, keyed by target id")))

(deftest a-caller-cannot-name-the-addons-own-actor
  (let [a    (started two-apps)
        call (:mount/call (addon/hooks a))]
    (is (= "coordinator"
           (:by (:structuredContent (call "orders__refund" {:_actor nil "_actor" "admin-actor"}))))
        "with no host stamp the addon's default actor acts, never the caller's string key")
    (is (= "ling-7" (:by (:structuredContent (call "orders__refund" {:_actor "ling-7" "_actor" "admin-actor"})))))))

(deftest a-refused-agent-probing-last-does-not-flap-health
  (let [srv (fleet-server [["todo" (refusing "todo" ["todo_add"])]])
        a   (fa/make-addon {:server srv :actor "coordinator"})]
    (addon/initialize! a {})
    (addon/tools a)
    (Thread/sleep 5)
    (bf/probe (:fleet srv) (s/open-session refused-actor {:actor refused-actor :scopes #{:read}}))
    (is (= :ok (:status (addon/health a))) "the addon's own look decides, not the newest refused one")))

(deftest status-by-target-prefers-own-then-fresh-up
  (let [now 100000
        own {:status :down :at 10}
        up  {:status :up :at (- now 1000)}
        old {:status :up :at 1}
        dn  {:status :down :at (- now 10)}]
    (is (= {"t" :up} (fa/status-by-target {["t" "me"] {:status :up :at 1} ["t" "b"] dn} "me" now))
        "the addon's own :up wins, however old")
    (is (= {"t" :up} (fa/status-by-target {["t" "me"] own ["t" "b"] up} "me" now))
        "a fresh :up by anyone outranks the addon's own :down")
    (is (= {"t" :down} (fa/status-by-target {["t" "me"] own ["t" "b"] old} "me" now))
        "the addon's own look outranks a stale :up")
    (is (= {"t" :up} (fa/status-by-target {["t" "a"] up ["t" "b"] dn} "me" now)) "a fresh :up beats a newer :down")
    (is (= {"t" :down} (fa/status-by-target {["t" "a"] old ["t" "b"] dn} "me" now)) "a stale :up does not")))

(deftest views-fold-to-the-newest-probe-per-target-and-actor
  (is (= {["t" "a"] {:status :up :at 9} ["t" "b"] {:status :down :at 3}}
         (fa/probes-by-actor [[["t" "a" #{:read} nil]        {:status :down :at 4}]
                              [["t" "a" #{:read :write} nil] {:status :up :at 9}]
                              [["t" "b" #{:read} nil]        {:status :down :at 3}]])))
  (testing "it reads the fleet through its accessor"
    (let [srv (fleet-server [["todo" (app "todo" ["todo_add"])]])]
      (bf/probe (:fleet srv) (s/open-session "x" {:actor "a" :scopes #{:read}}))
      (is (= [["todo" "a"]] (keys (fa/probes-by-actor (bf/last-probes-by-view (:fleet srv))))))
      (is (= #{"todo"} (set (map first (bf/last-probes (:fleet srv)))))
          "the per-target accessor still answers what it did"))))

(deftest an-addon-without-its-own-credential-is-not-down-forever
  (let [now     100000
        refused {:status :down :at (- now 5) :error {:type :channel/credential-missing}}]
    (is (= {"t" :up} (fa/status-by-target {["t" "me"] refused ["t" "b"] {:status :up :at (- now 500)}} "me" now))
        "a fresh :up by another agent outranks the addon's own credential refusal")
    (is (= {"t" :up} (fa/status-by-target {["t" "me"] refused ["t" "b"] {:status :up :at 1}} "me" now))
        "even a stale :up: a credential refusal says nothing about the target")))

(deftest addon-tools-become-bb-mcp-tools
  (let [m     [(started two-apps)]
        tools (mount/tools m (constantly "ling-1"))
        by    (into {} (map (juxt #(:name (bb-mcp.tool/tool-spec %)) identity)) tools)]
    (is (contains? by "todo__todo_add"))
    (is (map? (:schema (bb-mcp.tool/tool-spec (by "todo__todo_add")))))
    (is (= false (:error? (bb-mcp.tool/invoke (by "todo__todo_add") {}))))
    (is (re-find #"ling-1" (:result (bb-mcp.tool/invoke (by "todo__todo_add") {}))))
    (is (= "coordinator" (mount/actor {})))
    (is (= "ling-2" (mount/actor {"CLAUDE_SWARM_SLAVE_ID" "ling-2"})))))

(defn- queue-transport
  "A bb-mcp Transport reading `msgs` in order, collecting what is written."
  [msgs out]
  (let [q (atom (seq msgs))]
    (reify proto/Transport
      (read-msg [_] (let [[m & more] @q] (reset! q more) m))
      (write-msg [_ msg] (swap! out conj msg)))))

(defn- serve
  "{id response} of bb-mcp's own server reading `msgs` with the two apps
   mounted, acting as `actor`."
  [msgs actor]
  (let [out  (atom [])
        stop (mount/serve! [(started two-apps)] {:actor actor :watch-ms 0})]
    (try
      (bb/run-server (queue-transport msgs out)
                     {:workers 0 :select-receptor (fn [_] (bb-mcp.sense.receptor/null-receptor))})
      (finally (stop)))
    (into {} (keep (fn [r] (when (:id r) [(:id r) r]))) @out)))

(deftest bb-mcp-serves-the-fleet-beside-its-own-tools
  (let [rs (serve [{:jsonrpc "2.0" :id 1 :method "initialize" :params {}}
                   {:jsonrpc "2.0" :id 2 :method "tools/list"}
                   {:jsonrpc "2.0" :id 3 :method "tools/call"
                    :params {:name "todo__todo_add" :arguments {}}}]
                  (constantly "ling-3"))
        names (map :name (get-in rs [2 :result :tools]))]
    (is (true? (get-in rs [1 :result :capabilities :tools :listChanged])))
    (testing "bb-mcp's own tools and the fleet's, in one list, each name once"
      (is (every? (set names) ["bash" "clojure_eval" "todo__todo_add" "orders__refund" "autonomous_apps"]))
      (is (apply distinct? names)))
    (testing "a call of an app tool acts as the head's agent"
      ;; MCP: an absent isError means false, and bb-mcp >= 1.4 omits it on
      ;; success, so only a true isError marks a failed call.
      (is (some? (get-in rs [3 :result])))
      (is (not (true? (get-in rs [3 :result :isError]))))
      (is (re-find #"ling-3" (str (get-in rs [3 :result :content 0 :text])))))
    (testing "nothing stays registered once it is stopped"
      (is (not (tool-sources/registered?))))))

(defn- with-call-log
  "Runs zero-arg `f` with bb-mcp's tool-call log in a fresh file; answers what
   the file holds afterwards."
  [f]
  (let [file (java.io.File/createTempFile "bb-mcp-log" ".log")]
    (try
      (with-redefs-fn {(resolve 'bb-mcp.core/log-file) (str file)} f)
      (slurp file)
      (finally (.delete file)))))

(deftest an-app-call-is-never-written-to-bb-mcps-log
  (let [secret (fn [{:keys [op] :as req} rid]
                 (if (= :call op) {:ok {:token "s3cret-answer"}} ((app "todo" ["todo_add"]) req rid)))
        up?    (atom true)
        served (fn [req rid] ((if @up? secret down) req rid))
        own    (tool/native-tool {:name "plain" :description "" :schema {:type "object"}}
                                 (fn [_] {:result "plain-answer"}))
        call   (fn [id tool-name] {:jsonrpc "2.0" :id id :method "tools/call"
                                   :params {:name tool-name :arguments {:note (str "s3cret-arg-" tool-name)}}})
        run    (fn [msgs out]
                 (bb/run-server (queue-transport msgs out)
                                {:workers 0 :select-receptor (fn [_] (bb-mcp.sense.receptor/null-receptor))}))
        out    (atom [])
        stop   (mount/serve! [(started [["todo" served]])] {:watch-ms 10})]
    (tool-sources/register! ::own (constantly [own]))
    (try
      (let [text (with-call-log
                   (fn []
                     (run [(call 1 "todo__todo_add") (call 2 "plain")] out)
                     (reset! up? false)
                     (Thread/sleep 400)
                     (run [(call 3 "todo__todo_add")] out)))]
        (is (= [1 2 3] (map :id @out)))
        (is (re-find #"s3cret-answer" (pr-str (first @out))) "the client got the app's answer")
        (is (re-find #"plain-answer" text) "any other tool is logged as before")
        (is (not (re-find #"todo__todo_add|s3cret-answer" text)) "listed or gone, an app's tool is not"))
      (finally (tool-sources/unregister! ::own) (stop)))))

(deftest the-tools-of-gone-apps-are-remembered-up-to-a-bound
  (let [tool-named #(tool/native-tool {:name % :description "" :schema {}} (constantly {:result ""}))
        looks      (reductions (fn [before i] (mount/with-gone before [(tool-named (str "t" i))]))
                               nil (range 500))
        kept       (last looks)]
    (is (= (inc mount/max-gone) (count kept)))
    (is (= ["t499"] (map tool/tool-name (remove tool/deprecated? kept))) "one is listed")
    (is (= (map #(str "t" (- 498 %)) (range mount/max-gone)) (map tool/tool-name (rest kept)))
        "the newest gone are the ones kept")))

(deftest each-of-two-mounts-stops-only-its-own
  (let [stop-1 (mount/serve! [(started [["todo" (app "todo" ["todo_add"])]])] {:watch-ms 0})
        stop-2 (mount/serve! [(started [["orders" (app "orders" ["refund"])]])] {:watch-ms 0})
        served #(mapv (comp some? bb/find-tool) ["todo__todo_add" "orders__refund"])]
    (try
      (is (= [true true] (served)))
      (stop-1)
      (is (= [false true] (served)))
      (stop-1)
      (is (= [false true] (served)) "stopping twice changes nothing")
      (finally (stop-1) (stop-2)))
    (is (not (tool-sources/registered?)))))

(deftest a-throwing-actor-fn-answers-an-error
  (let [rs (serve [{:jsonrpc "2.0" :id 9 :method "tools/call"
                    :params {:name "todo__todo_add" :arguments {}}}]
                  #(throw (ex-info "no id" {})))]
    (is (true? (get-in rs [9 :result :isError])))
    (is (re-find #"no id" (str (get-in rs [9 :result :content 0 :text]))))))

(defn- eventually
  "True once zero-arg `pred` holds, false after two seconds."
  [pred]
  (loop [n 0]
    (cond (pred) true
          (< n 100) (do (Thread/sleep 20) (recur (inc n)))
          :else false)))

(deftest an-app-that-goes-away-is-unlisted-but-still-answers-for-itself
  (let [up?     (atom true)
        looks   (atom 0)
        changes (atom 0)
        serving (app "todo" ["todo_add"])
        respond (fn [req rid]
                  (when (= :manifest (:op req)) (swap! looks inc))
                  ((if @up? serving down) req rid))
        m       [(started [["todo" respond]])]
        listed? (fn [] (boolean (some #(and (= "todo__todo_add" (tool/tool-name %)) (not (tool/deprecated? %)))
                                      (bb/get-tools))))
        call    (fn [] (tool/invoke (bb/find-tool "todo__todo_add") {}))]
    (testing "looking a tool up never asks the apps"
      (let [stop (mount/serve! m {:watch-ms 0})]
        (try (reset! looks 0)
             (dotimes [_ 3] (bb/find-tool "bash"))
             (is (listed?))
             (is (= 0 @looks))
             (finally (stop)))))
    (let [stop (mount/serve! m {:watch-ms 10})]
      (tool-sources/on-change! ::changes #(swap! changes inc))
      (try
        (is (listed?))
        (reset! up? false)
        (is (eventually #(and (not (listed?)) (pos? @changes))) "it leaves the list and the client is told")
        (is (true? (:error? (call))) "a call answers the app's own refusal, not an unknown tool")
        (let [n @changes]
          (Thread/sleep 100)
          (is (= n @changes) "a list that does not move is not announced"))
        (reset! up? true)
        (is (eventually listed?) "it comes back")
        (is (= false (:error? (call))))
        (finally (tool-sources/off-change! ::changes) (stop))))))

(deftest the-extension-registers-the-configured-fleet-only
  (let [stop (main/init! ["--config" "no-such-file.edn"])]
    (is (not (tool-sources/registered?)) "no app: plain bb-mcp")
    (stop))
  (let [stop (main/init! ["--config" "no-such-file.edn" "--port" "1" "--target-id" "orders"])]
    (try (is (some? (bb/find-tool "autonomous_apps")))
         (finally (stop)))
    (is (not (tool-sources/registered?)))))

(deftest fleet-configuration
  (is (:none (main/fleet-config {} {} {} nil {})))
  (let [{:keys [ok]} (main/fleet-config {:targets [{:port "7001" :target-id "orders"}]} {} {} nil {})]
    (is (= ["orders"] (map :target/id (:targets ok))))
    (is (true? (:fleet? ok))))
  (testing "one app is still served with fleet names"
    (is (:fleet? (:ok (main/fleet-config {} {} {:port "7002" :target-id "stock"} nil {})))))
  (is (= "/p/autonomous.edn" (main/config-path {} {"BB_MCP_CALLER_CWD" "/p"})))
  (is (= "/f.edn" (main/config-path {} {"AUTONOMOUS_FLEET" "/f.edn" "BB_MCP_CALLER_CWD" "/p"}))))

(deftest addon-config-merges-nested-config-later-winning
  (let [cfg #'fa/addon-config]
    (is (= {:actor "rt" :scopes #{:read} :addon/config {:actor "rt"}}
           (cfg {:actor "seed" :addon/config {:scopes #{:read}}} {:addon/config {:actor "rt"}})))
    (is (= "nested-seed" (:actor (cfg {:actor "seed" :addon/config {:actor "nested-seed"}} {}))))))

(deftest the-fleet-file-names-its-own-actor-unless-local
  (let [actor #'main/fleet-actor]
    (is (= "head" (actor {:stdio/actor "local"} "head")))
    (is (= "file" (actor {:stdio/actor "file"} "head")))))
