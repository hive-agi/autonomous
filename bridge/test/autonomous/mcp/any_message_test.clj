(ns autonomous.mcp.any-message-test
  "Whatever JSON value arrives as a message is answered, and the server serves
   the next one."
  (:require [autonomous.bridge.client :as client]
            [autonomous.bridge.local :as local]
            [autonomous.mcp.http :as http]
            [autonomous.mcp.json :as json]
            [autonomous.mcp.server :as server]
            [autonomous.mcp.stdio :as stdio]
            [clojure.test :refer [deftest is testing]]))

(defn- srv []
  (server/server (client/context {:target {:target/kind :local :target/id "app"} :channel (local/channel)})))

(def ^:private no-message
  "JSON values that are no JSON-RPC message."
  ["5" "-1.5" "\"text\"" "\"\"" "true" "false" "null" "[]" "[1]" "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}]" "{}"
   "{\"jsonrpc\":\"2.0\",\"id\":null}" "{\"jsonrpc\":\"2.0\",\"id\":{},\"method\":5}" "{\"jsonrpc\":2,\"method\":[]}"])

(def ^:private odd-params
  "Requests whose method is known and whose params are of no use."
  (for [method ["ping" "tools/call" "resources/read" "initialize"] params ["5" "\"x\"" "true" "null" "[1]" "{\"name\":5}"]]
    (str "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"" method "\",\"params\":" params "}")))

(def ^:private ping "{\"jsonrpc\":\"2.0\",\"id\":\"last\",\"method\":\"ping\"}")

(defn- replies
  "What `serve!` writes for `lines`, as data."
  [lines]
  (let [in (atom lines) out (atom [])]
    (stdio/serve! (srv) {:watch-ms 0}
                  #(ffirst (swap-vals! in rest))
                  #(swap! out conj (json/read-message %)))
    (map :ok @out)))

(deftest stdio-answers-what-is-no-request-and-reads-on
  (doseq [line no-message]
    (testing line
      (let [[refused pong & more] (replies [line ping])]
        (is (= -32600 (get-in refused [:error :code])))
        (is (= {:id "last" :result {}} (select-keys pong [:id :result])))
        (is (nil? more)))))
  (testing "params of any type cost only their own request"
    (let [all (replies (concat odd-params [ping]))]
      (is (= (inc (count odd-params)) (count all)))
      (is (= "last" (:id (last all)))))))

(deftest an-http-session-answers-what-is-no-request
  (let [handle  (http/ring-handler (srv) (http/new-state) {})
        post    (fn [headers body] (handle {:request-method :post :uri "/mcp" :headers headers :body body}))
        opened  (post {} "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}")
        session {"mcp-session-id" (get-in opened [:headers "Mcp-Session-Id"])}]
    (doseq [body no-message]
      (testing body
        (let [{:keys [status body]} (post session body)]
          (is (contains? #{200 400} status))
          (is (= -32600 (get-in (json/read-message body) [:ok :error :code]))))
        (is (= 404 (:status (post {} body))) "and without a session none is opened")))
    (is (= 200 (:status (post session ping))))))
