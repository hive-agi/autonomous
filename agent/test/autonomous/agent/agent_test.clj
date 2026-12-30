(ns autonomous.agent.agent-test
  "The autonomous.agent value over the propolis ACP ports: initialize's
   honest capabilities, session/new (MCP servers, systemPrompt append and
   override, command refusal), directory/catalog, prompt validation, and
   close."
  (:require [autonomous.agent :as agent]
            [autonomous.agent.mcp :as amcp]
            [autonomous.agent.scripted :as scripted]
            [autonomous.agent.fixture :as fixture]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [propolis.acp.v1.ports :as ports]
            [propolis.acp.v1.schema :as schema]
            [propolis.core.errors :as errors]
            [autonomous.agent.model :as model])
  (:import (java.io Closeable)))

(defn- mk
  ([] (mk {}))
  ([opts]
   (agent/agent (merge {:model (scripted/model {:text "hi" :calls [] :stop :done})
                        :tools []
                        :system "base"
                        :info {:name "test-agent" :version "0.1.0"}
                        :new-id (let [n (atom 0)] #(str "s" (swap! n inc)))}
                       opts))))

(deftest the-agent-implements-every-port-the-brief-names
  (let [a (mk)]
    (is (satisfies? ports/IAcpInitializer a))
    (is (satisfies? ports/IAcpSessions a))
    (is (satisfies? ports/IAcpSessionDirectory a))
    (is (satisfies? ports/IAcpSessionCatalog a))
    (is (satisfies? ports/IAcpPrompter a))
    (is (instance? Closeable a))))

(deftest initialize-answers-honest-capabilities
  (let [a (mk)
        r (ports/initialize a {:protocolVersion 1 :clientCapabilities {} :clientInfo {:name "c" :version "1"}})]
    (is (m/validate schema/InitializeResponse r))
    (is (= 1 (:protocolVersion r)))
    (is (= {:image true :embeddedContext true :audio false} (:promptCapabilities (:agentCapabilities r))))
    (is (= {:http true :sse false} (:mcpCapabilities (:agentCapabilities r))))
    (is (= {:name "test-agent" :version "0.1.0"} (:agentInfo r)))
    (is (false? (:loadSession (:agentCapabilities r)))
        "loadSession is absent/false: no load-session port")
    (is (= {:list {} :close {} :delete {}}
           (:sessionCapabilities (:agentCapabilities r))))
    (is (= [] (:authMethods r)))))

(deftest new-session-refuses-anything-that-would-run-a-program
  (let [a (mk)]
    (testing "stdio server (:command) is refused with invalid-params"
      (let [r (ports/new-session a {:cwd "/tmp" :mcpServers [{:name "x" :command "ls" :args [] :env []}]})]
        (is (errors/error? r))
        (is (= :jsonrpc/invalid-params (:propolis/error r)))))
    (testing "sse is refused with invalid-params"
      (let [r (ports/new-session a {:cwd "/tmp" :mcpServers [{:type "sse" :name "x" :url "http://h/mcp" :headers []}]})]
        (is (errors/error? r))
        (is (= :jsonrpc/invalid-params (:propolis/error r)))))
    (testing "a good session creates no mcp connection until an http server is named"
      (is (= {:sessionId "s1"} (ports/new-session a {:cwd "/tmp" :mcpServers []}))))))

(deftest new-session-uses-connect-for-http-servers
  (let [connected (atom [])
        db (atom [])
        a (mk {:connect (fn [m]
                          (swap! connected conj m)
                          (amcp/over-ring {:handler (fixture/app db)}))
               :tools []})]
    (let [r (ports/new-session a {:cwd "/tmp"
                                  :mcpServers [{:type "http" :name "todo" :url "http://127.0.0.1:1/mcp" :headers []}]})]
      (is (= "s1" (:sessionId r)))
      (is (= 1 (count @connected)))
      (is (= "todo" (:name (first @connected)))))))

(deftest a-connect-error-becomes-the-new-session-error
  (let [a (mk {:connect (fn [_] (errors/error :jsonrpc/invalid-params {:message "bad server"}))})]
    (let [r (ports/new-session a {:cwd "/tmp"
                                  :mcpServers [{:type "http" :name "x" :url "http://127.0.0.1:1/mcp" :headers []}]})]
      (is (errors/error? r))
      (is (= :jsonrpc/invalid-params (:propolis/error r))))
    (testing "the failed session is not recorded"
      (is (= {:sessions []} (ports/list-sessions a {}))))))

(deftest system-prompt-appends-or-overrides-the-base
  (let [seen (atom [])
        model (reify autonomous.agent.model/IModel
                (answer [_ req] (swap! seen conj (:system req))
                  {:text "ok" :calls [] :stop :done}))
        a (mk {:model model})
        s1 (:sessionId (ports/new-session a {:cwd "/tmp" :mcpServers []
                                             :systemPrompt {:mode "append"
                                                            :content [{:type "text" :text "extra"}]}}))
        s2 (:sessionId (ports/new-session a {:cwd "/tmp" :mcpServers []
                                             :systemPrompt {:mode "override"
                                                            :content [{:type "text" :text "only this"}]}}))
        s3 (:sessionId (ports/new-session a {:cwd "/tmp" :mcpServers []}))]
    (is (m/validate schema/NewSessionRequest {:cwd "/tmp" :mcpServers []
                                              :systemPrompt {:mode "append" :content [{:type "text" :text "extra"}]}}))
    (ports/prompt a {:sessionId s1 :prompt [{:type "text" :text "a"}]} identity)
    (ports/prompt a {:sessionId s2 :prompt [{:type "text" :text "b"}]} identity)
    (ports/prompt a {:sessionId s3 :prompt [{:type "text" :text "c"}]} identity)
    (is (= ["base\n\nextra" "only this" "base"] @seen))))

(deftest session-directory-and-catalog
  (let [a (mk)
        s1 (:sessionId (ports/new-session a {:cwd "/a" :mcpServers []}))
        s2 (:sessionId (ports/new-session a {:cwd "/b" :mcpServers []}))]
    (is (true? (ports/session-exists? a s1)))
    (is (false? (ports/session-exists? a "nope")))
    (is (= {:sessions [{:sessionId s1 :cwd "/a"} {:sessionId s2 :cwd "/b"}]}
           (ports/list-sessions a {})))
    (is (= {:sessions [{:sessionId s1 :cwd "/a"}]}
           (ports/list-sessions a {:cwd "/a"})))
    (is (= {} (ports/close-session a {:sessionId s1})))
    (is (false? (ports/session-exists? a s1)))
    (is (errors/error? (ports/close-session a {:sessionId s1})))
    (is (= {} (ports/delete-session a {:sessionId s2})))
    (is (errors/error? (ports/delete-session a {:sessionId "missing"})))))

(deftest prompt-validates-and-unknown-session-is-resource-not-found
  (let [a (mk)
        s (:sessionId (ports/new-session a {:cwd "/tmp" :mcpServers []}))
        out (atom [])
        r (ports/prompt a {:sessionId s :prompt [{:type "text" :text "hello"}]} #(swap! out conj %))
        e (ports/prompt a {:sessionId "nope" :prompt [{:type "text" :text "x"}]} #(swap! out conj %))]
    (is (m/validate schema/PromptRequest {:sessionId s :prompt [{:type "text" :text "hello"}]}))
    (is (m/validate schema/PromptResponse r))
    (is (every? #(m/validate schema/SessionNotification %) @out))
    (is (= "end_turn" (:stopReason r)))
    (is (errors/error? e))
    (is (= :acp/resource-not-found (:propolis/error e)))))

(deftest close-cancels-every-session-and-refuses-new-ones
  (let [a (mk)]
    (ports/new-session a {:cwd "/tmp" :mcpServers []})
    (.close ^Closeable a)
    (is (= {:sessions []} (ports/list-sessions a {})))
    (is (errors/error? (ports/new-session a {:cwd "/tmp" :mcpServers []})))))

(deftest agent-refuses-an-author-error-at-construction
  (is (thrown? Exception (agent/agent {:model nil})))
  (is (thrown? Exception (agent/agent {:model (scripted/model) :tools [{:not :a-server}]}))))

(deftest prompt-carries-pictures-and-resource-links-to-the-model
  (let [got (atom nil)
        model (reify autonomous.agent.model/IModel
                (answer [_ req] (reset! got req) {:text "seen" :calls [] :stop :done}))
        a (mk {:model model})
        s (:sessionId (ports/new-session a {:cwd "/tmp" :mcpServers []}))]
    (ports/prompt a {:sessionId s
                     :prompt [{:type "text" :text "look"}
                              {:type "image" :data "AAAA" :mimeType "image/png"}
                              {:type "resource_link" :uri "https://x/y" :name "doc"}
                              {:type "resource"
                               :resource {:uri "file:///a.txt" :text "body" :mimeType "text/plain"}}]}
                  identity)
    (let [content (:content (first (:messages @got)))]
      (is (= [:text :image :resource-link :resource] (mapv :content/kind content)))
      (is (= "AAAA" (:bytes (second content))))
      (is (= "https://x/y" (:uri (nth content 2)))))))
