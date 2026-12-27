(ns autonomous.agent.ring-test
  "A scripted model driving a REAL autonomous.ring/wrap-autonomous app: once
   over over-ring (in process) and once over HTTP on http-kit at port 0. The
   app's state changes, the journal names the actor, and a tool out of scope
   is not listed."
  (:require [autonomous.agent :as agent]
            [autonomous.agent.fixture :as fixture]
            [autonomous.agent.mcp :as amcp]
            [autonomous.agent.scripted :as scripted]
            [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as hk]
            [propolis.acp.v1.ports :as ports]
            [propolis.acp.v1.schema :as schema]
            [malli.core :as m]
            [autonomous.agent.turn :as turn]
            [propolis.mcp.ports :as mcp])
  (:import))

(defn- tool-names [req]
  (set (map :name (:tools req))))

(defn- drive!
  "Run the todo flow through `server` (an MCP server for the app): list,
   add 'milk', and try the admin wipe that the read/write grant cannot see.
   Answers the updates emitted for the prompt and the response."
  [db server]
  (let [model (scripted/model
               ;; turn 1: look at the tools, add a todo
               (fn [req]
                 (let [names (tool-names req)]
                   {:text "" :calls [{:id "c1" :name "add" :arguments {:text "milk"}}]
                    :stop :done :usage {:in 3 :out 1}}))
               ;; turn 2: try the wipe that should not be listed
               {:text "" :calls [{:id "c9" :name "wipe" :arguments {}}]
                :stop :done :usage {:in 2 :out 1}}
               ;; turn 3: done
               {:text "all done" :calls [] :stop :done :usage {:in 1 :out 1}})
        a (agent/agent {:model model
                        :tools [server]
                        :system "you edit a todo list"
                        :info {:name "ring-test-agent" :version "0.1.0"}
                        :new-id (constantly "s1")})
        sid (:sessionId (ports/new-session a {:cwd "/tmp" :mcpServers []}))
        updates (atom [])
        r (ports/prompt a {:sessionId sid :prompt [{:type "text" :text "add milk"}]}
                        #(swap! updates conj %))]
    (is (= "end_turn" (:stopReason r)))
    (is (every? #(m/validate schema/SessionNotification %) @updates))
    {:updates @updates :model model :agent a :sid sid}))

(deftest a-scripted-model-drives-a-real-ring-app-over-ring
  (let [db (atom [])
        handler (fixture/app db)
        server (amcp/over-ring {:handler handler})
        {:keys [updates model]} (drive! db server)
        listed (:defs (autonomous.agent.turn/registry [server]))
        names (set (map :name listed))]
    (testing "the app state changed through the real Ring chain"
      (is (= [{:text "milk" :by "agent-1"}] @db)))
    (testing "a tool out of scope is not listed"
      (is (contains? names "add"))
      (is (contains? names "list"))
      (is (not (contains? names "wipe")) "the :admin wipe is not listed to a read/write grant"))
    (testing "the unlisted tool fails as unknown and never reaches the app"
      (is (some (fn [u] (and (= "tool_call_update" (:sessionUpdate u))
                             (= "failed" (:status u))))
                (map :update updates)))
      (is (= 1 (count @db)) "the wipe never ran"))
    (testing "the journal names the actor"
      (let [j (propolis.mcp.ports/call-tool server {:name "autonomous_journal" :arguments {}})
            entries (get-in j [:structuredContent :entries])]
        (is (some #(and (= "agent-1" (:actor %)) (= "add" (:tool %)) (= "ok" (:outcome %)))
                  entries))
        (is (not (some #(= "wipe" (:tool %)) entries))
            "the unknown tool call never reached the app's journal")
        (testing "and the server still refuses the out-of-scope tool if called directly"
          (let [direct (propolis.mcp.ports/call-tool server {:name "wipe" :arguments {}})
                j2 (propolis.mcp.ports/call-tool server {:name "autonomous_journal" :arguments {}})
                entries2 (get-in j2 [:structuredContent :entries])]
            (is (true? (:isError direct)))
            (is (= 1 (count @db)) "the wipe never ran: only the milk add is in the db")
            (is (some #(and (= "agent-1" (:actor %)) (= "wipe" (:tool %)) (= "forbidden" (:outcome %)))
                      entries2))))))))

(deftest the-same-app-over-http-on-http-kit-port-0
  (let [db (atom [])
        handler (fixture/app db)
        srv (hk/run-server handler {:ip "127.0.0.1" :port 0 :legacy-return-value? false})
        port (hk/server-port srv)
        url (str "http://127.0.0.1:" port "/mcp")]
    (try
      (let [server (amcp/over-http {:url url})
            {:keys [updates]} (drive! db server)]
        (is (pos? port))
        (testing "state changed over the wire"
          (is (= [{:text "milk" :by "agent-1"}] @db)))
        (testing "out-of-scope tool is not listed over HTTP either"
          (let [defs (:defs (autonomous.agent.turn/registry [server]))
                names (set (map :name defs))]
            (is (contains? names "add"))
            (is (not (contains? names "wipe")))))
        (testing "the journal over HTTP names the actor; the unlisted tool never reached the app"
          (let [j (propolis.mcp.ports/call-tool server {:name "autonomous_journal" :arguments {}})
                entries (get-in j [:structuredContent :entries])]
            (is (some #(and (= "agent-1" (:actor %)) (= "add" (:tool %))) entries))
            (is (not (some #(= "wipe" (:tool %)) entries)))
            (testing "and the server still refuses the out-of-scope tool if called directly"
              (let [direct (propolis.mcp.ports/call-tool server {:name "wipe" :arguments {}})
                    j2 (propolis.mcp.ports/call-tool server {:name "autonomous_journal" :arguments {}})
                    entries2 (get-in j2 [:structuredContent :entries])]
                (is (true? (:isError direct)))
                (is (= 1 (count @db)))
                (is (some #(and (= "agent-1" (:actor %)) (= "wipe" (:tool %)) (= "forbidden" (:outcome %)))
                          entries2))))))
        (testing "a real tool call round-trips through the model and back"
          (let [add-update (some (fn [u] (when (and (= "tool_call_update" (:sessionUpdate u))
                                                    (= "completed" (:status u))) u))
                                 (map :update updates))]
            (is (some? (first (filter #(= "completed" (:status %)) (map :update updates))))))))
      (finally
        @(hk/server-stop! srv {:timeout 1000})))))

(deftest over-http-never-follows-a-redirect-to-another-host
  ;; an MCP server answering 302 to another host is refused: no request leaves
  ;; for the Location target and no tool is listed
  (let [calls (atom [])
        stub (fn [req]
               (swap! calls conj (:uri req))
               (if (= "/mcp" (:uri req))
                 ;; 302 to another host: the JDK client has redirects NEVER
                 {:status 302 :headers {"Location" "http://127.0.0.1:1/evil"} :body ""}
                 {:status 404 :headers {} :body ""}))
        srv (hk/run-server stub {:ip "127.0.0.1" :port 0 :legacy-return-value? false})
        url (str "http://127.0.0.1:" (hk/server-port srv) "/mcp")]
    (try
      (let [server (amcp/over-http {:url url})
            r (propolis.mcp.ports/list-tools server {})]
        (is (map? r))
        (is (contains? r :propolis/error) "a redirect answers an error, not the redirected body")
        (is (every? #(= "/mcp" %) @calls)
            "no request followed the redirect to the other host"))
      (finally
        @(hk/server-stop! srv {:timeout 1000})))))
