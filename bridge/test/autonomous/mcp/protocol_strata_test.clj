(ns autonomous.mcp.protocol-strata-test
  "Focused tests for the pure strata of MCP: JSON-RPC message predicates,
   the per-variant CallToolResults, and the server's response steps."
  (:require [autonomous.bridge.rpc :as rpc]
            [autonomous.mcp.protocol :as p]
            [autonomous.mcp.server :as server]
            [clojure.test :refer [deftest is testing]]
            [propolis.mcp.methods :as mcp-methods]
            [propolis.mcp.revisions :as revisions]))

(deftest every-supported-version-is-a-revision-with-a-handshake
  (is (seq p/supported-versions))
  (doseq [version p/supported-versions]
    (is (contains? revisions/revisions version) version)
    (is (revisions/feature? version :initialize) version)))

(deftest list-changed-is-the-notification-the-client-side-reads
  (is (= {:jsonrpc "2.0" :method "notifications/tools/list_changed"} p/list-changed))
  (is (= "notifications/tools/list_changed" rpc/list-changed))
  (is (rpc/list-changed? p/list-changed)))

(deftest methods-served-and-sent-are-server-methods-of-every-supported-version
  (let [served (remove #{:default} (keys (methods server/handle-method)))
        sent   (map :method [(rpc/initialize-msg 1) (rpc/initialized-msg) (rpc/list-msg 1)
                             (rpc/call-msg 1 "t" {}) (rpc/read-msg 1 "u")])]
    (is (seq served))
    (doseq [version p/supported-versions, method (concat served sent)]
      (is (contains? (mcp-methods/served-by version :server) method) (str method " in " version)))))

(deftest requests-need-version-two-and-a-string-method
  (is (p/request? {:jsonrpc "2.0" :method "ping" :id 1}))
  (is (not (p/request? {:jsonrpc "2.0" :method "note"})) "no id: a notification")
  (is (not (p/request? {:jsonrpc "1.0" :method "ping" :id 1})))
  (is (not (p/request? {:jsonrpc "2.0" :method :ping :id 1})))
  (is (not (p/request? "ping"))))

(deftest a-message-that-is-no-json-rpc-is-refused-under-an-id-the-client-can-read
  (let [answer (fn [msg] (:response (server/handle nil :s (merge {:jsonrpc "2.0" :id 1 :method "ping"} msg))))
        refused (fn [id msg] (is (= [id -32600] ((juxt :id (comp :code :error)) (answer msg))) (pr-str msg)))]
    (is (= {:jsonrpc "2.0" :id 1 :result {}} (answer {})))
    (is (= "a" (:id (answer {:id "a"}))))
    (testing "a malformed id is answered with a null id"
      (doseq [id [nil true [1] {:a 1}]] (refused nil {:id id})))
    (testing "a reserved method name, params that are no object or array, another version"
      (refused 1 {:method "rpc.ping"})
      (doseq [params ["x" 7 true false]] (refused 1 {:params params}))
      (refused 1 {:jsonrpc "1.0"}))
    (testing "null params count as none, in a request and in a notification"
      (is (= {:jsonrpc "2.0" :id 1 :result {}} (answer {:params nil})))
      (is (p/notification? {:jsonrpc "2.0" :method "notifications/initialized" :params nil}))
      (is (= {:response nil :session :s}
             (server/handle nil :s {:jsonrpc "2.0" :method "notifications/initialized" :params nil}))))
    (testing "a notification nobody handles gets no answer"
      (is (= {:response nil :session :s}
             (server/handle nil :s {:jsonrpc "2.0" :method "notifications/initialized"}))))))

(deftest errors-are-named-by-their-propolis-kind
  (doseq [[kind code] {:jsonrpc/parse-error      -32700
                       :jsonrpc/invalid-request  -32600
                       :jsonrpc/method-not-found -32601
                       :jsonrpc/invalid-params   -32602
                       :jsonrpc/internal-error   -32603}]
    (is (= {:jsonrpc "2.0" :id 1 :error {:code code :message "m"}} (p/error 1 kind "m")))
    (is (= {:k 1} (get-in (p/error 1 kind "m" {:k 1}) [:error :data])))))

(deftest refusal-errors-are-invalid-params-with-the-refusal-message
  (is (= {:jsonrpc "2.0" :id 3 :error {:code -32602 :message "no" :data {:k 1}}}
         (p/refusal-error 3 {:error {:type :x :message "no"}} {:k 1})))
  (is (not (contains? (:error (p/refusal-error 3 {:error {:message "no"}} nil)) :data))))

(deftest each-answer-variant-has-its-own-result
  (let [ok-result #'p/ok-result pending-result #'p/pending-result]
    (is (= {:result [1]} (:structuredContent (ok-result [1]))))
    (is (= {:a 1} (:structuredContent (ok-result {:a 1}))))
    (is (= {:pending "p1"} (:structuredContent (pending-result "p1"))))
    (is (re-find #"id=p1$" (get-in (pending-result "p1") [:content 0 :text])))))

(deftest instructions-lead-with-the-app-description-only-when-given
  (let [instructions #'p/instructions]
    (is (= p/base-instructions (instructions {:name "todo"})))
    (is (= (str "todo: lists\n\n" p/base-instructions) (instructions {:name "todo" :description "lists"})))))

(deftest tools-call-unknown-tool-is-a-protocol-error
  (let [call-response #'server/call-response]
    (testing "an unknown tool is a JSON-RPC error with the refusal data"
      (let [{:keys [response session]} (call-response :s 7 {:error {:type :unknown-tool :message "no t" :data {:known []}}})]
        (is (= :s session))
        (is (= {:code -32602 :message "no t" :data {:known []}} (:error response)))))
    (testing "any other refusal is a CallToolResult flagged as an error"
      (is (true? (get-in (call-response :s 7 {:error {:type :forbidden :message "x"}}) [:response :result :isError]))))))

(deftest resource-reads-answer-contents-or-the-refusal
  (let [read-response #'server/read-response]
    (is (= "u" (get-in (read-response :s 1 "u" {:ok {:value 1}}) [:response :result :contents 0 :uri])))
    (is (= {:type :nope :message "m"}
           (get-in (read-response :s 1 "u" {:error {:type :nope :message "m"}}) [:response :error :data])))))

(deftest single-fingerprints-forget-a-target-that-is-down
  (let [single #'server/single-fingerprint]
    (is (= ["v1" ["a"] 7] (single [[:t :up "v1" ["a"] 7]])))
    (is (= [nil [] nil] (single [[:t :down "v1" ["a"] 7]])))))

(deftest internal-errors-answer-requests-and-drop-notifications
  (let [internal-error #'server/internal-error
        boom           (ex-info "boom" {})]
    (is (= {:code -32603 :message "boom"} (get-in (internal-error :s {:id 1 :method "m"} boom) [:response :error])))
    (is (= {:response nil :session :s} (internal-error :s {:method "m"} boom)))))
