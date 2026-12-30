(ns autonomous.mcp.revision-test
  "What autonomous.mcp.server/handle answers a client, per MCP revision the
   client negotiated."
  (:require [autonomous.bridge.client :as client]
            [autonomous.bridge.ledger :as ledger]
            [autonomous.bridge.local :as local]
            [autonomous.bridge.session :as session]
            [autonomous.core :as a]
            [autonomous.mcp.json :as json]
            [autonomous.mcp.server :as server]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(defn- install-app!
  "A list app: one tool that answers at once, one that never settles."
  []
  (a/reset-registry!)
  (a/reg-tool :todo/add {:description "Add a todo" :input [:map [:text :string]]
                         :output [:map [:added :string]]
                         :handler (fn [{:keys [text]} _grant] {:added text})})
  (a/reg-tool :todo/sync {:description "Never settles" :handler (fn [_ _] (promise))}))

(use-fixtures :each (fn [t] (install-app!) (try (t) (finally (a/reset-registry!)))))

(defn- srv []
  (server/server (client/context {:target     {:target/kind :local :target/id "todo"}
                                  :channel    (local/channel)
                                  :ledger     (ledger/open {:ledger/kind :memory})
                                  :timeout-ms 50})))

(def ^:private opened
  (session/open-session "s" {:actor "a" :scopes #{:read :write}}))

(defn- request [method params]
  {:jsonrpc "2.0" :id 1 :method method :params params})

(defn- on-revision
  "The session of a client that negotiated `revision` with `srv`."
  [srv revision]
  (:session (server/handle srv opened (request "initialize" {:protocolVersion revision}))))

(defn- call-result
  "The CallToolResult a client on `revision` gets for `tool`."
  [revision tool args]
  (let [srv (srv)]
    (get-in (server/handle srv (on-revision srv revision) (request "tools/call" {:name tool :arguments args}))
            [:response :result])))

(defn- text [result] (get-in result [:content 0 :text]))

(deftest a-client-on-2024-11-05-gets-the-value-as-text-only
  (let [result (call-result "2024-11-05" "todo_add" {:text "milk"})]
    (is (= {:added "milk"} (json/read-json (text result))))
    (is (= #{:content} (set (keys result))))))

(deftest a-client-on-2025-03-26-gets-the-value-as-text-only
  (let [result (call-result "2025-03-26" "todo_add" {:text "milk"})]
    (is (= {:added "milk"} (json/read-json (text result))))
    (is (= #{:content} (set (keys result))))))

(deftest a-client-on-2025-06-18-gets-structured-content-too
  (let [result (call-result "2025-06-18" "todo_add" {:text "milk"})]
    (is (= {:added "milk"} (json/read-json (text result))))
    (is (= {:added "milk"} (:structuredContent result)))))

(deftest an-output-schema-is-listed-exactly-where-structured-content-is-answered
  (doseq [[revision structured?] {"2024-11-05" false "2025-03-26" false "2025-06-18" true}]
    (testing revision
      (let [srv    (srv)
            listed (get-in (server/handle srv (on-revision srv revision) (request "tools/list" {}))
                           [:response :result :tools])
            tool   (some #(when (= "todo_add" (:name %)) %) listed)
            result (call-result revision "todo_add" {:text "milk"})]
        (is (some? tool))
        (is (= structured? (contains? tool :outputSchema)))
        (is (= structured? (contains? result :structuredContent)))))))

(deftest a-client-that-never-initialized-gets-the-newest-revision
  (is (= {:added "milk"}
         (get-in (server/handle (srv) opened (request "tools/call" {:name "todo_add" :arguments {:text "milk"}}))
                 [:response :result :structuredContent]))))

(deftest a-pending-call-names-its-handle-in-the-text-of-every-revision
  (doseq [[revision structured?] {"2024-11-05" false "2025-03-26" false "2025-06-18" true}]
    (testing revision
      (let [result (call-result revision "todo_sync" {})]
        (is (str/includes? (text result) "autonomous_poll id="))
        (is (= structured? (contains? result :structuredContent)))))))
