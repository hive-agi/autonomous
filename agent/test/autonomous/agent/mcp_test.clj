(ns autonomous.agent.mcp-test
  "The MCP client: initialize handshake, Mcp-Session-Id, notifications/
   initialized, tools/list pagination, tools/call, JSON and SSE bodies,
   re-initialize on 404, JSON-RPC errors as propolis error values, and the
   url/type guards."
  (:require [autonomous.agent.mcp :as mcp-client]
            [autonomous.mcp.json :as mjson]
            [clojure.test :refer [deftest is testing]]
            [propolis.core.errors :as errors]
            [propolis.mcp.ports :as mcp])
  (:import (java.io ByteArrayInputStream)))

;; ---------------------------------------------------------------------------
;; A stub MCP server as a Ring handler (no network)

(defn- ring-call
  "POST `msg` as JSON to handler `h` with headers `hs`; answers
   {:status :headers :body :json}."
  [h hs msg]
  (let [r (h {:request-method :post :uri "/mcp" :remote-addr "127.0.0.1"
              :headers (merge {"content-type" "application/json"
                               "accept" "application/json, text/event-stream"} hs)
              :body (ByteArrayInputStream. (.getBytes (mjson/write msg) "UTF-8"))})]
    (assoc r :json (some-> (:body r) mjson/read-json))))

(defn- stub-handler
  "A stub MCP server over state atom `st` {:sessions #{sid} :inits n
   :initialized n :calls [..] :tools-pages [..] :paginate? :sse?
   :errors-map}. Answers like the real bridge: initialize hands out a
   session id, everything else needs the session, 404 if gone."
  [st]
  (fn [req]
    (let [msg (mjson/read-json (slurp (:body req)))
          sid (get-in req [:headers "mcp-session-id"])
          method (:method msg)
          msgid (:id msg)
          json (fn [status body] {:status status :headers {} :body (mjson/write body)})
          ok (fn [result] (json 200 {:jsonrpc "2.0" :id msgid :result result}))]
      (case method
        "initialize"
        (let [new-sid (str "sid-" (swap! st update :next-id (fnil inc 0)))]
          (swap! st (fn [s] (-> s
                                (update :sessions (fnil conj #{}) new-sid)
                                (update :inits (fnil inc 0)))))
          {:status 200 :headers {"Mcp-Session-Id" new-sid}
           :body (mjson/write {:jsonrpc "2.0" :id msgid
                               :result {:protocolVersion "2025-06-18"
                                        :capabilities {:tools {}}
                                        :serverInfo {:name "stub" :version "0"}}})})

        "notifications/initialized"
        (do (swap! st update :initialized (fnil inc 0))
            {:status 202 :headers {} :body ""})

        ;; every other request needs a live session
        (if-not (contains? (:sessions @st) sid)
          (json 404 {:jsonrpc "2.0" :id msgid
                     :error {:code -32600 :message "unknown session"}})
          (case method
            "tools/list"
            (if (get-in msg [:params :cursor])
              (do (swap! st update :tools-pages (fnil conj []) 2)
                  (ok {:tools [{:name "b" :description "B" :inputSchema {:type "object"}}]}))
              (do (swap! st update :tools-pages (fnil conj []) 1)
                  (ok (cond-> {:tools [{:name "a" :description "A" :inputSchema {:type "object"}}]}
                        (:paginate? @st) (assoc :nextCursor "p2")))))

            "tools/call"
            (let [err (get-in @st [:errors-map (get-in msg [:params :name])])]
              (swap! st update :calls (fnil conj []) (:params msg))
              (cond
                err (json 200 {:jsonrpc "2.0" :id msgid :error err})
                (:sse? @st)
                {:status 200 :headers {"Content-Type" "text/event-stream"}
                 :body (str ": stream open\n\n"
                            "event: message\ndata: "
                            (mjson/write {:jsonrpc "2.0" :method "notifications/progress"
                                          :params {:x 1}}) "\n\n"
                            "data: "
                            (mjson/write {:jsonrpc "2.0" :id msgid
                                          :result {:content [{:type "text" :text "sse ok"}]
                                                   :structuredContent {:ok true}}})
                            "\n\n")}
                :else
                (ok {:content [{:type "text" :text "json ok"}]
                     :structuredContent {:ok true}})))

            {:status 405 :headers {} :body ""}))))))

(defn- new-stub
  "State atom of a fresh stub MCP server. Wrap it with (stub-handler st) to
   obtain the Ring handler."
  ([] (new-stub {}))
  ([state] (atom (merge {:sessions #{} :paginate? false :sse? false} state))))

;; ---------------------------------------------------------------------------

(deftest rings-satisfy-the-mcp-ports
  (let [s (mcp-client/over-ring {:handler (stub-handler (new-stub))})]
    (is (satisfies? mcp/IMcpToolCatalog s))
    (is (satisfies? mcp/IMcpToolCaller s))))

(deftest handshake-and-calls
  (let [st (new-stub)
        s (mcp-client/over-ring {:handler (stub-handler st)})
        ts (:tools (mcp/list-tools s {}))
        cs (mcp/call-tool s {:name "a" :arguments {:x 1}})]
    (is (= ["a"] (mapv :name ts)))
    (is (= 1 (:inits @st)))
    (is (= 1 (:initialized @st)))
    (is (= {:x 1} (-> @st :calls first :arguments)))
    (is (nil? (:isError cs)))
    (is (= {:ok true} (:structuredContent cs)))
    (is (= 1 (count (:sessions @st))))))

(deftest tools-list-follows-next-cursor
  (let [st (new-stub {:paginate? true})
        s (mcp-client/over-ring {:handler (stub-handler st)})
        ts (:tools (mcp/list-tools s {}))]
    (is (= ["a" "b"] (mapv :name ts)))
    (is (= [1 2] (:tools-pages @st)))))

(deftest sse-body-yields-the-message-with-our-id
  (let [st (new-stub {:sse? true})
        s (mcp-client/over-ring {:handler (stub-handler st)})
        cs (mcp/call-tool s {:name "a" :arguments {}})]
    (is (= {:ok true} (:structuredContent cs)))
    (is (= "sse ok" (get-in cs [:content 0 :text])))))

(deftest json-rpc-error-becomes-a-propolis-error-value
  (let [st (new-stub {:errors-map {"a" {:code -32602 :message "bad args"}}})
        s (mcp-client/over-ring {:handler (stub-handler st)})
        r (mcp/call-tool s {:name "a" :arguments {}})]
    (is (errors/error? r))
    (is (= :jsonrpc/invalid-params (:propolis/error r)))
    (is (= "bad args" (:message r)))))

(deftest a-404-on-a-lost-session-initializes-again-once
  (let [st (new-stub)
        s (mcp-client/over-ring {:handler (stub-handler st)})]
    (is (= {:ok true} (:structuredContent (mcp/call-tool s {:name "a" :arguments {}}))))
    (let [inits-before (:inits @st)]
      ;; the server forgets the session
      (swap! st assoc :sessions #{})
      (let [r (mcp/call-tool s {:name "a" :arguments {}})]
        (is (= {:ok true} (:structuredContent r)))
        (is (= (inc inits-before) (:inits @st))
            "the lost session is re-initialized exactly once")))))

(deftest a-transport-failure-is-an-error-value-not-an-exception
  (let [s (mcp-client/over-ring {:handler (fn [_] (throw (ex-info "socket gone" {})))})]
    (is (errors/error? (mcp/list-tools s {})))
    (is (errors/error? (mcp/call-tool s {:name "a" :arguments {}}))))
  (let [s (mcp-client/over-ring {:handler (fn [_] {:status 500 :headers {} :body "boom"})})]
    (let [r (mcp/list-tools s {})]
      (is (errors/error? r))
      (is (re-find #"500" (:message r))))))

(deftest url-and-type-guards
  (testing "only http and https urls"
    (is (errors/error? (mcp-client/over-http {:url "file:///etc/passwd"})))
    (is (errors/error? (mcp-client/over-http {:url "ftp://x/mcp"})))
    (is (errors/error? (mcp-client/over-http {:url ""})))
    (is (errors/error? (mcp-client/over-http {:url nil}))))
  (testing "an ACP MCP server map: http accepted, stdio/sse refused"
    (is (satisfies? mcp/IMcpToolCatalog (mcp-client/over-http {:type "http" :name "t" :url "http://127.0.0.1:1/mcp" :headers []})))
    (let [r (mcp-client/over-http {:type "sse" :name "t" :url "http://127.0.0.1:1/mcp" :headers []})]
      (is (errors/error? r))
      (is (= :jsonrpc/invalid-params (:propolis/error r))))
    (let [r (mcp-client/over-http {:name "t" :command "npx" :args [] :env []})]
      (is (errors/error? r)))))
