(ns autonomous.bridge.http-test
  "The remote-MCP channel: its pure JSON-RPC codec, its SSE framing, and the
   channel contract against a stub IHttpClient (no network). A stub record,
   not with-redefs: the port is the seam.

   The stub is a small remote MCP server, honest about the parts that
   matter: initialize hands out a session owned by the caller's token,
   tools/list is filtered by that actor's scopes, another actor's session
   answers 404, and tools/call reports the actor it saw so attribution can
   be checked."
  (:require [autonomous.bridge.channel :as channel]
            [autonomous.bridge.client :as client]
            [autonomous.bridge.port :as port]
            [autonomous.bridge.rpc :as rpc]
            [autonomous.bridge.session :as s]
            [autonomous.domain.answer :as answer]
            [autonomous.mcp.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [autonomous.bridge.http :as http]
            [autonomous.bridge.fleet :as bf]
            [autonomous.mcp.server :as server]
            [autonomous.bridge.schema :as bs]
            [autonomous.bridge.url :as url]
            [autonomous.bridge.http.jdk :as jdk]
            [autonomous.bridge.http.session :as ses]
            [autonomous.bridge.http.channel :as hc]
            [autonomous.cli :as cli]
            [autonomous.config :as config]
            [malli.core :as m]
            [org.httpkit.server :as hk]
            [autonomous.domain.naming :as naming]))

(def ^:private remote-url "https://remote.test/todo")

(def ^:private target
  {:target/kind :http :target/id "todo" :url remote-url :timeout-ms 2000})

(def ^:private leaked
  "A secret someone pasted into a url; it must never be shown again."
  "hunter2")

(def ^:private leaky-url
  (str "https://ops:" leaked "@remote.test/todo?api_key=" leaked "#" leaked))

(def ^:private plain-remote-url
  "Plain http to a host other than this one: no bearer may ride it."
  "http://remote.test/todo")

(def ^:private tokens {"agent-a" "aut_a" "agent-b" "aut_b"})

(def ^:private tools
  "The remote's tools, by the scope each needs."
  [{:name "todo_add" :description "Add" :scopes #{:write} :inputSchema {:type "object"}}
   {:name "todo_list" :description "List" :scopes #{:read} :inputSchema {:type "object"}}])

(defn- bearer-of [req]
  (some-> (get-in req [:headers "authorization"]) (str/split #" ") last))

(defn- actor-of [req]
  (some (fn [[a tok]] (when (= tok (bearer-of req)) a)) tokens))

(defn- json-response [status body]
  {:ok {:status status :headers {} :body (json/write body)}})

(defn- result [msg body] (json-response 200 {:jsonrpc "2.0" :id (:id msg) :result body}))

(defn- visible-tools [scopes]
  (mapv #(dissoc % :scopes) (filter (fn [t] (some (:scopes t) scopes)) tools)))

(defn- on-post
  "Stub answer to one POST of `req` as `actor` over `state`."
  [state actor req]
  (let [msg (json/read-json (:body req))
        sid (get-in req [:headers "mcp-session-id"])]
    (case (:method msg)
      "initialize" (let [new-sid (str "sid-" actor)]
                     (swap! state assoc-in [:sessions new-sid] actor)
                     {:ok {:status 200 :headers {"mcp-session-id" new-sid}
                           :body (json/write {:jsonrpc "2.0" :id (:id msg)
                                              :result {:protocolVersion rpc/protocol-version}})}})
      "notifications/initialized" {:ok {:status 202 :headers {} :body ""}}
      "tools/call" (let [tool (get-in msg [:params :name])]
                     (swap! state update :calls conj {:actor actor :tool tool})
                     (result msg {:structuredContent {:tool tool :by actor
                                                      :args (get-in msg [:params :arguments])}}))
      "resources/list" (result msg {:resources []})
      (if (= actor (get-in @state [:sessions sid]))
        (result msg {:tools (visible-tools (get-in @state [:scopes actor]))})
        (json-response 404 {:error "not your session"})))))

(deftype StubClient [state streams]
  port/IHttpClient
  (-request! [_ req]
    (cond
      (nil? (actor-of req))      (json-response 401 {:error "no token"})
      (= :delete (:method req))  {:ok {:status 200 :headers {} :body ""}}
      :else                      (on-post state (actor-of req) req)))
  (-open-stream! [_ req sink]
    (let [actor (actor-of req)]
      (swap! streams assoc actor sink)
      {:ok {:close! (fn [] (swap! streams dissoc actor))}})))

(defn- open-stub
  "A stub client over fresh state, plus that state and its actor stream cells."
  []
  (let [state   (atom {:sessions {} :calls [] :scopes {"agent-a" #{:read :write} "agent-b" #{:read}}})
        streams (atom {})]
    [(->StubClient state streams) state streams]))

(defn- as
  "The channel's answer as `actor` sends `req` with `scopes`."
  [ch actor scopes req]
  (port/-send ch (assoc req :actor actor :scopes scopes) nil))

(defn- manifest-as [ch actor scopes] (as ch actor scopes {:op :manifest}))

;; -----------------------------------------------------------------------------
;; Pure codec

(deftest a-call-reads-as-the-answer-it-stands-for
  (is (= {:ok {:a 1}} (rpc/answer-of {:result {:structuredContent {:a 1}}})))
  (is (= {:pending "p7"} (rpc/answer-of {:result {:structuredContent {:pending "p7"}}})))
  (is (= :channel/tool-failed
         (get-in (rpc/answer-of {:result {:isError true :content [{:type "text" :text "boom"}]}})
                 [:error :type])))
  (is (= :channel/rpc-error (get-in (rpc/answer-of {:error {:code -32602 :message "bad"}}) [:error :type])))
  (is (= :channel/bad-answer (get-in (rpc/answer-of {}) [:error :type])))
  (testing "a text-only success is still a value"
    (is (= {:ok "done"} (rpc/answer-of {:result {:content [{:type "text" :text "done"}]}})))))

(deftest a-remote-error-text-never-enters-a-refusal
  (let [secret "Bearer aut_a leaked"
        rpc    (rpc/answer-of {:error {:code -32602 :message secret :data {:echo secret}}})
        tool   (rpc/answer-of {:result {:isError true :content [{:type "text" :text secret}]}})
        odd    (rpc/answer-of {:error {:code secret :message "x"}})]
    (is (= {:type :channel/rpc-error :data {:code -32602}} (select-keys (:error rpc) [:type :data])))
    (is (= :channel/tool-failed (get-in tool [:error :type])))
    (is (= {:code nil} (get-in odd [:error :data])) "a non-integer code is not carried")
    (doseq [a [rpc tool odd]]
      (is (not (str/includes? (pr-str a) "aut_a")) (pr-str a)))))

(deftest sse-framing-is-per-message
  (is (= [{:jsonrpc "2.0" :method "notifications/tools/list_changed"}]
         (rpc/read-messages (str ": stream open\n\ndata: {\"jsonrpc\":\"2.0\","
                                 "\"method\":\"notifications/tools/list_changed\"}\n\n"))))
  (is (empty? (rpc/read-messages ": keepalive\n\n")))
  (is (= 1 (count (rpc/read-messages "data: {\"a\":1}\ndata: not json\n\n"))))
  (testing "a POST reply framed as SSE reads as its first message"
    (is (= {:ok {:jsonrpc "2.0" :id 1 :result {}}}
           (rpc/reply-of ": hi\n\ndata: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}\n\n"
                         "text/event-stream" 1)))))

(def ^:private sse-type "text/event-stream; charset=utf-8")

(def ^:private json-type "application/json")

(deftest a-reply-is-the-message-that-carries-the-request-id
  (let [note  (json/write {:jsonrpc "2.0" :method rpc/list-changed})
        reply (json/write {:jsonrpc "2.0" :id 7 :result {:tools [{:name "t"}]}})
        other (json/write {:jsonrpc "2.0" :id 6 :result {}})]
    (is (= {:ok (json/read-json reply)}
           (rpc/reply-of (str "data: " note "\n\ndata: " other "\n\ndata: " reply "\n\n") sse-type 7))
        "a notification, then another reply, then this one: this one answers")
    (is (= {:ok (json/read-json reply)} (rpc/reply-of (str "[" note "," reply "]") json-type 7)) "a batch too")
    (is (= :channel/bad-answer
           (get-in (rpc/reply-of (str "data: " note "\n\n") sse-type 7) [:error :type]))
        "a body with no reply to this id is refused")
    (is (= :channel/bad-answer (get-in (rpc/reply-of "not json" json-type 7) [:error :type])))))

(deftest the-content-type-decides-the-framing
  (let [reply (json/write {:jsonrpc "2.0" :id 3 :result {}})]
    (is (= {:ok (json/read-json reply)} (rpc/reply-of (str "\n\ndata: " reply "\n\n") "TEXT/Event-Stream" 3))
        "an SSE body that does not start with data: is still SSE")
    (is (= :channel/bad-answer
           (get-in (rpc/reply-of (str "data: " reply "\n\n") json-type 3) [:error :type]))
        "an SSE-looking body sent as JSON is not sniffed into SSE")
    (is (true? (rpc/sse-type? sse-type)))
    (is (false? (rpc/sse-type? json-type)))
    (is (false? (rpc/sse-type? nil)))
    (doseq [odd [";" "" " ; charset=x" ";;"]]
      (is (false? (rpc/sse-type? odd)) (pr-str odd)))))

(defn- pumped
  "What pump! hands a recording sink from `text` with line cap `cap`."
  [text cap]
  (let [seen (atom {:text [] :failed [] :closed 0})
        sink {:text!   #(swap! seen update :text conj %)
              :failed! #(swap! seen update :failed conj %)
              :close!  #(swap! seen update :closed inc)}]
    (jdk/pump! (java.io.StringReader. text) sink cap)
    @seen))

(defn- recording-sink
  "A session sink recording the messages and refusals it is handed."
  []
  (let [seen (atom {:messages [] :failed []})]
    [(ses/sink #(swap! seen update :messages conj %) (fn [])
               #(swap! seen update :failed conj (get-in % [:error :type])))
     seen]))

(def ^:private list-changed-event
  (str "data: " (json/write {:jsonrpc "2.0" :method rpc/list-changed}) "\n\n"))

(deftest an-event-without-a-blank-line-is-capped-not-buffered
  (let [[sink seen] (recording-sink)]
    (dotimes [_ (inc ses/max-event-lines)] ((:text! sink) ": keepalive\n"))
    (is (= [:channel/event-overflow] (:failed @seen)) "the overflow is reported once")
    (dotimes [_ 10] ((:text! sink) "data: {}\n"))
    (is (= [] (:messages @seen)) "a dropped event dispatches nothing")
    ((:text! sink) "\n")
    ((:text! sink) list-changed-event)
    (is (= [rpc/list-changed] (map :method (:messages @seen))) "the next event is read whole"))
  (testing "a big event is capped by size"
    (let [[sink seen] (recording-sink)
          line        (str "data: " (apply str (repeat 1000 "x")) "\n")]
      (dotimes [_ (inc (quot ses/max-event-chars 1000))] ((:text! sink) line))
      (is (= [:channel/event-overflow] (:failed @seen)))))
  (testing "the gathered event is held in O(1) appends"
    (is (= {:lines ["a" "b"] :chars 2 :dropped? false}
           (-> ses/empty-event (ses/add-line "a") (ses/add-line "b"))))))

(defn- dispatched-through-pump
  "The methods a session sink dispatches when pump! reads `text`."
  [text]
  (let [[sink seen] (recording-sink)]
    (jdk/pump! (java.io.BufferedReader. (java.io.StringReader. text)) sink)
    (map :method (:messages @seen))))

(def ^:private list-changed-line
  (str "data: " (json/write {:jsonrpc "2.0" :method rpc/list-changed})))

(deftest every-sse-line-end-completes-an-event
  (doseq [[why eol] [["LF" "\n"] ["CRLF" "\r\n"] ["lone CR" "\r"]]]
    (testing why
      (is (= [rpc/list-changed]
             (dispatched-through-pump (str ": open" eol eol list-changed-line eol eol)))))))

(deftest a-reply-body-is-bounded-in-size-and-time
  (is (= {:ok "abc"} (jdk/read-capped (java.io.StringReader. "abc") 10)))
  (let [a (jdk/read-capped (java.io.StringReader. (str "SECRET-BODY" (apply str (repeat 100 "x")))) 10)]
    (is (= :channel/outcome-unknown (get-in a [:error :type])) "an oversized reply came after its headers")
    (is (not (str/includes? (pr-str a) "SECRET")) "no remote text in the refusal"))
  (let [closed (promise)
        a      (jdk/within 100 #(do (Thread/sleep 5000) (answer/ok "late")) #(deliver closed true))]
    (is (= :channel/outcome-unknown (get-in a [:error :type])) "a reply late after its headers")
    (is (true? (deref closed 1000 false)) "a late reply is closed"))
  (is (= {:ok 1} (jdk/within 1000 #(answer/ok 1) (fn [])))))

(deftest a-lone-cr-dispatches-without-waiting-for-the-next-character
  (let [text   (str list-changed-line "\r\r")
        pos    (atom 0)
        hold   (promise)
        open   (proxy [java.io.Reader] []
                 (read ([] (let [i @pos]
                             (if (< i (count text))
                               (do (swap! pos inc) (int (.charAt ^String text i)))
                               (do @hold -1))))
                       ([_cbuf _off _len] -1))
                 (close [] (deliver hold true)))
        [sink seen] (recording-sink)
        pumper (future (jdk/pump! open sink))
        got    (loop [n 0] (let [m (map :method (:messages @seen))]
                             (if (or (seq m) (< 40 n)) m (do (Thread/sleep 25) (recur (inc n))))))]
    (deliver hold true)
    (deref pumper 2000 nil)
    (is (= [rpc/list-changed] got)
        "the event completes at a blank lone-CR line while the stream is still open")))

(defn- held-sse-server
  "An http-kit server on loopback whose POST reply is SSE headers, then
   (when `reply?`) a notification and the reply to the request's id, and
   then nothing: the connection is held open. Answers {:url :stop!}."
  [reply?]
  (let [srv (hk/run-server
             (fn [req]
               (let [id (:id (json/read-json (slurp (:body req))))]
                 (hk/as-channel req
                   {:on-open (fn [chan]
                               (hk/send! chan {:status 200 :headers {"content-type" "text/event-stream"}} false)
                               (when reply?
                                 (hk/send! chan (str list-changed-event "data: "
                                                     (json/write {:jsonrpc "2.0" :id id :result {:ok 1}})
                                                     "\n\n") false)))})))
             {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
    {:url   (str "http://127.0.0.1:" (hk/server-port srv) "/mcp")
     :stop! #(deref (hk/server-stop! srv {:timeout 100}))}))

(defn- post-to
  "The JDK client's answer to a JSON-RPC POST of id 41 to `url`, and the ms it took."
  [url timeout-ms]
  (let [t0 (System/currentTimeMillis)
        a  (port/-request! (jdk/client) {:method :post :url url :rpc-id 41 :timeout-ms timeout-ms
                                         :headers {"content-type" "application/json"}
                                         :body (json/write {:jsonrpc "2.0" :id 41 :method "tools/call"})})]
    [a (- (System/currentTimeMillis) t0)]))

(deftest read-sse-reply-stops-at-the-event-of-its-id
  (let [reply (str "data: " (json/write {:jsonrpc "2.0" :id 5 :result {}}))
        text  (str list-changed-event reply "\r\n\r\ndata: NEVER-READ\n\n")
        a     (jdk/read-sse-reply (java.io.StringReader. text) 10000 5)]
    (is (str/includes? (:ok a) reply))
    (is (not (str/includes? (:ok a) "NEVER-READ")) "nothing after the reply's event is read")
    (is (= :channel/outcome-unknown
           (get-in (jdk/read-sse-reply (java.io.StringReader. text) 20 5) [:error :type])))
    (is (= :channel/outcome-unknown
           (get-in (jdk/read-sse-reply (java.io.StringReader. list-changed-event) 10000 5) [:error :type]))
        "the stream ending before the reply to the id")))

(deftest an-sse-reply-is-read-up-to-its-own-message
  (let [{:keys [url stop!]} (held-sse-server true)]
    (try
      (let [[a ms] (post-to url 3000)]
        (is (= {:ok 1} (:result (:ok (rpc/reply-of (:body (:ok a)) "text/event-stream" 41)))) (pr-str a))
        (is (< ms 2500) "the held-open stream is not waited on"))
      (finally (stop!)))))

(deftest a-reply-that-stops-after-its-headers-has-an-unknown-outcome
  (let [{:keys [url stop!]} (held-sse-server false)]
    (try
      (let [[a _] (post-to url 300)]
        (is (= :channel/outcome-unknown (get-in a [:error :type])) (pr-str a)))
      (finally (stop!))))
  (testing "a request that never connects is a transport failure, not an unknown outcome"
    (let [[a _] (post-to "http://127.0.0.1:9/mcp" 300)]
      (is (= :channel/transport-failed (get-in a [:error :type])) (pr-str a)))))

(defn- scripted-server
  "An http-kit server on loopback whose POST handler runs `script` on the
   channel and the request's JSON-RPC id. Answers {:url :stop!}."
  [script]
  (let [srv (hk/run-server
             (fn [req]
               (let [id (:id (json/read-json (slurp (:body req))))]
                 (hk/as-channel req {:on-open (fn [chan] (script chan id))})))
             {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
    {:url   (str "http://127.0.0.1:" (hk/server-port srv) "/mcp")
     :stop! #(deref (hk/server-stop! srv {:timeout 100}))}))

(defn- outcome-against
  "The error type of a POST to a server running `script`."
  [script timeout-ms]
  (let [{:keys [url stop!]} (scripted-server script)]
    (try (get-in (first (post-to url timeout-ms)) [:error :type])
         (finally (stop!)))))

(def ^:private sse-headers {:status 200 :headers {"content-type" "text/event-stream"}})

(deftest a-notification-never-waits-on-its-reply-body
  (let [{:keys [url stop!]} (scripted-server (fn [chan _] (hk/send! chan sse-headers false)))]
    (try
      (let [t0 (System/currentTimeMillis)
            a  (port/-request! (jdk/client) {:method :post :url url :timeout-ms 3000
                                             :headers {"content-type" "application/json"}
                                             :body (json/write {:jsonrpc "2.0" :method "notifications/initialized"})})]
        (is (= 200 (:status (:ok a))) (pr-str a))
        (is (< (- (System/currentTimeMillis) t0) 2000) "the held-open body was not read"))
      (finally (stop!)))))

(deftest a-failure-after-the-request-is-sent-is-an-unknown-outcome
  (testing "the request is accepted and no headers ever come"
    (is (= :channel/outcome-unknown (outcome-against (fn [_ _]) 300))))
  (testing "a reply larger than the body cap"
    (is (= :channel/outcome-unknown
           (outcome-against (fn [chan _]
                              (hk/send! chan {:status 200 :headers {"content-type" "application/json"}
                                              :body (apply str (repeat (inc jdk/max-body-chars) "x"))}))
                            5000))))
  (testing "the stream ends before the reply to this id"
    (is (= :channel/outcome-unknown
           (outcome-against (fn [chan _] (hk/send! chan sse-headers false)
                              (hk/send! chan list-changed-event true))
                            3000))))
  (testing "a request that never connects stays a safe-to-retry transport failure"
    (is (= :channel/transport-failed (get-in (first (post-to "http://127.0.0.1:9/mcp" 300)) [:error :type])))
    (is (= :channel/transport-failed
           (get-in (first (post-to "http://no-such-host.invalid/mcp" 2000)) [:error :type])))))

(deftest a-stream-line-past-the-cap-closes-the-stream
  (let [ok (pumped "data: a\n\ndata: b\n" 16)]
    (is (= ["data: a\n" "\n" "data: b\n"] (:text ok)))
    (is (empty? (:failed ok)))
    (is (= 1 (:closed ok))))
  (let [over (pumped (str "data: a\n" (apply str (repeat 40 "x")) "\ndata: late\n") 16)]
    (is (= ["data: a\n"] (:text over)) "nothing past the long line is read")
    (is (= [:channel/stream-overflow] (map #(get-in % [:error :type]) (:failed over))))
    (is (= 1 (:closed over)) "the stream is closed once"))
  (is (= (* 1024 1024) jdk/max-line-chars)))

(deftest a-listing-becomes-a-manifest
  (let [m (rpc/manifest-of "todo" "http://r/todo" tools [{:uri "app://db" :mimeType "x"}])]
    (is (= ["todo_add" "todo_list"] (map :name (:tools m))))
    (is (= [{:uri "app://db" :name nil :description nil :mime "x"}] (:resources m)))
    (is (= 1 (:protocol m)))
    (testing "the version moves with the tools"
      (is (not= (:version m) (:version (rpc/manifest-of "todo" "http://r/todo" [] [])))))))

;; -----------------------------------------------------------------------------
;; Contract

(defrecord Environment [values]
  port/ICredentialSource
  (-resolve-token! [_ {:keys [token-env]}] (answer/ok (get values token-env))))

(defn- source []
  (->Environment {"REMOTE_AGENT_A" "aut_a" "REMOTE_AGENT_B" "aut_b"}))

(defn- credential-policy []
  {"agent-a" {:token-env "REMOTE_AGENT_A"}
   "agent-b" {:token-env "REMOTE_AGENT_B"}})

(defn- ch
  "A channel over a fresh stub, plus the stub's state and actor streams."
  []
  (let [[client state streams] (open-stub)]
    [(channel/make (assoc target :credentials (credential-policy)
                          :credential-source (source) :http/client client))
     state streams]))

(deftest the-manifest-is-the-remote's-listing-for-the-agent
  (let [[c state] (ch)]
    (is (= ["todo_add" "todo_list"]
           (mapv :name (:tools (:ok (manifest-as c "agent-a" #{:read :write}))))))
    (testing "a read-only agent is listed only its own tools"
      (is (= ["todo_list"] (mapv :name (:tools (:ok (manifest-as c "agent-b" #{:read})))))))
    (testing "and a call goes over JSON-RPC attributed to that agent"
      (is (= {:ok {:by "agent-a" :tool "todo_add" :args {:text "milk"}}}
             (as c "agent-a" #{:write} {:op :call :tool "todo_add" :args {:text "milk"}})))
      (is (= [{:actor "agent-a" :tool "todo_add"}] (:calls @state))))))

(deftest an-agent-keeps-its-own-remote-session
  (let [[c _] (ch)]
    (manifest-as c "agent-a" #{:read})
    (is (= {:ok {:by "agent-b" :tool "todo_list" :args {}}}
           (as c "agent-b" #{:read} {:op :call :tool "todo_list"}))
        "agent-b's own session, not agent-a's")))

(def ^:private wrong-env "REMOTE_INTRUDER")

(def ^:private wrong-token
  "A token the remote never issued."
  "aut_wrong")

(deftest a-down-remote-refuses-and-hides-only-itself
  (let [[client _ _] (open-stub)
        c     (channel/make (assoc target
                                   :credentials (assoc (credential-policy) "intruder" {:token-env wrong-env})
                                   :credential-source (->Environment {wrong-env wrong-token})
                                   :http/client client))
        dead  (channel/make {:target/kind :http :target/id "dead" :url "http://127.0.0.1:9"})]
    (is (= :channel/remote-refused (get-in (as c "intruder" #{:read} {:op :manifest}) [:error :type]))
        "an unknown token is refused by the remote, never thrown")
    (is (= :channel/transport-failed (get-in (manifest-as dead "nobody" #{:read}) [:error :type])))
    (testing "a call to a down remote is a refusal too"
      (is (= :channel/transport-failed (get-in (as dead "nobody" #{:write} {:op :call :tool "x"})
                                               [:error :type]))))))

(deftest a-listing-cached-before-the-remote-went-down-still-answers
  (let [[stub _ _] (open-stub)
        up?   (atom true)
        down  {:error {:type :channel/transport-failed :message "connection refused"}}
        flaky (reify port/IHttpClient
                (-request! [_ req] (if @up? (port/-request! stub req) down))
                (-open-stream! [_ req sink] (if @up? (port/-open-stream! stub req sink) down)))
        c     (channel/make (assoc target :credentials (credential-policy) :ttl-ms 60000
                                   :credential-source (source) :http/client flaky))
        first-look (manifest-as c "agent-a" #{:read})]
    (is (answer/ok? first-look))
    (reset! up? false)
    (is (= first-look (manifest-as c "agent-a" #{:read})) "within its ttl, the cached listing")
    (is (= :channel/transport-failed (get-in (manifest-as c "agent-b" #{:read}) [:error :type]))
        "an agent with no cached listing sees the remote is down")))

;; -----------------------------------------------------------------------------
;; Credentials are references; urls carry none

(deftest a-url-secret-is-never-shown
  (let [[client _ _] (open-stub)
        t (assoc target :url leaky-url :credentials (credential-policy)
                 :credential-source (source) :http/client client)
        c (channel/make t)
        shown [(http/host-label t) (http/shown-url t) (:url (cli/target-label t))
               (get-in (manifest-as c "agent-a" #{:read}) [:ok :app :description])
               (get-in (port/-runtimes c) [:ok 0 :runtime-label])]]
    (is (every? string? shown))
    (is (not-any? #(str/includes? % leaked) shown) (pr-str shown))
    (is (not-any? #(str/includes? % "ops@") shown))
    (testing "and configuration refuses such a url outright"
      (is (some? (:error (config/promote {:targets [{:app "todo" :channel :http :url leaky-url}]}
                                         {} {} nil {})))))))

(deftest a-bearer-never-rides-plain-http-to-another-host
  (let [[client _ _] (open-stub)
        seen (atom [])
        spy  (reify port/IHttpClient
               (-request! [_ req] (swap! seen conj req) (port/-request! client req))
               (-open-stream! [_ req sink] (swap! seen conj req) (port/-open-stream! client req sink)))
        c    (channel/make (assoc target :url plain-remote-url :credentials (credential-policy)
                                  :credential-source (source) :http/client spy))]
    (is (= :channel/insecure-transport (get-in (manifest-as c "agent-a" #{:read}) [:error :type])))
    (is (empty? @seen) "nothing was sent")
    (is (some? (:error (config/promote {:targets [{:app "todo" :channel :http :url plain-remote-url
                                                   :credentials (credential-policy)}]}
                                       {} {} nil {}))))
    (testing "https anywhere, and plain http to this host, may carry one"
      (is (url/bearer-allowed? remote-url))
      (is (url/bearer-allowed? "http://127.0.0.1:8080/mcp"))
      (is (url/bearer-allowed? "http://localhost/mcp"))
      (is (not (url/bearer-allowed? "http://127.0.0.1.remote.test/mcp")))
      (is (url/bearer-allowed? "http://127.255.255.255/mcp"))
      (is (not (url/bearer-allowed? "http://127.0.0.999/mcp")) "an octet past 255 is no loopback address")
      (is (not (url/bearer-allowed? "http://127.300.0.1/mcp")))
      (doseq [u ["http://[::1].evil.com" "http://[::1]evil.com:80/mcp" "http://127.0.0.1:7400.evil.com/mcp"
                 "http://127.0.0.1:x/mcp" "http://localhost:80:80/mcp"]]
        (is (not (url/loopback? u)) (str u " is not a host and a port"))
        (is (not (url/bearer-allowed? u)) u))
      (is (not (url/bearer-allowed? plain-remote-url))))))

(deftest a-literal-token-fails-validation
  (let [literal {:token-env "REMOTE_AGENT_A" :token leaked}]
    (is (not (m/validate bs/Target (assoc target :token leaked))) "a full Target")
    (is (not (m/validate bs/Target (assoc target :credentials {"agent-a" literal})))
        "a credential reference with its value beside it")
    (is (some? (:error (config/promote {:targets [{:app "todo" :channel :http :url remote-url
                                                   :token leaked}]}
                                       {} {} nil {})))
        "an autonomous.edn app entry")
    (is (m/validate bs/Target (assoc target :credentials (credential-policy))))))

(deftest a-remote-error-body-never-reaches-the-refusal
  (let [[stub _ _] (open-stub)
        listing? #(= "tools/list" (:method (json/read-json (:body %))))
        echo (reify port/IHttpClient
               (-request! [_ req]
                 (if (listing? req)
                   (json-response 403 {:error (str "refused " (get-in req [:headers "authorization"]))})
                   (port/-request! stub req)))
               (-open-stream! [_ req sink] (port/-open-stream! stub req sink)))
        c    (channel/make (assoc target :credentials (credential-policy)
                                  :credential-source (source) :http/client echo))
        a    (manifest-as c "agent-a" #{:read})]
    (is (= {:type :channel/remote-refused :status 403}
           {:type (get-in a [:error :type]) :status (get-in a [:error :data :status])}))
    (is (not (str/includes? (pr-str a) (tokens "agent-a"))) "a body echoing the token is not carried")))

(deftest the-stream-and-cache-intervals-are-validated
  (doseq [k [:stream-retry-ms :ttl-ms]]
    (testing (name k)
      (is (m/validate bs/Target (assoc target k 0)))
      (is (m/validate bs/Target (assoc target k 5000)))
      (is (not (m/validate bs/Target (assoc target k "5000"))) "a string is refused")
      (is (not (m/validate bs/Target (assoc target k -1))) "a negative interval is refused")
      (is (not (m/validate bs/Target (assoc target k 1.5))) "a fraction is refused"))))

(deftest an-http-target-needs-a-url
  (is (not (m/validate bs/Target (dissoc target :url))) "a Target without one")
  (is (not (m/validate bs/Target (assoc target :url ""))) "an empty one")
  (is (some? (:error (config/promote {:targets [{:app "todo" :channel :http}]} {} {} nil {})))
      "an autonomous.edn app entry without one is refused, not promoted to \"\""))

(deftest every-jdk-type-hint-resolves-to-its-class
  (let [jdk-ns (the-ns 'autonomous.bridge.http.jdk)
        tags   (for [v (vals (ns-interns jdk-ns))
                     al (:arglists (meta v))
                     t (cons (:tag (meta al)) (map (comp :tag meta) al))
                     :when (symbol? t)]
                 t)]
    (is (seq tags))
    (is (every? #(class? (ns-resolve jdk-ns %)) tags) (pr-str tags))))

(deftest a-token-rides-a-header-and-never-a-url
  (let [[client _ _] (open-stub)
        seen (atom [])
        spy  (reify port/IHttpClient
               (-request! [_ req] (swap! seen conj req) (port/-request! client req))
               (-open-stream! [_ req sink] (swap! seen conj req) (port/-open-stream! client req sink)))
        c    (channel/make (assoc target :credentials (credential-policy)
                                  :credential-source (source) :http/client spy))]
    (manifest-as c "agent-a" #{:read})
    (is (seq @seen))
    (is (every? #(not (str/includes? (:url %) "aut_")) @seen) "no token in any url")
    (is (every? #(= "Bearer aut_a" (get-in % [:headers "authorization"])) @seen)
        "the remote token rides a header")))

(deftest remote-credentials-belong-to-the-calling-agent
  (let [[client state _] (open-stub)
        seen (atom [])
        spy  (reify port/IHttpClient
               (-request! [_ req] (swap! seen conj req) (port/-request! client req))
               (-open-stream! [_ req sink] (swap! seen conj req) (port/-open-stream! client req sink)))
        c    (channel/make (assoc target :credentials (credential-policy)
                                  :credential-source (source) :http/client spy))
        calls [["agent-a" "aut_a"] ["agent-b" "aut_b"]]]
    (doseq [[actor token] calls]
      (is (= {:ok {:by actor :tool "todo_list" :args {}}}
             (as c actor #{:read :write} {:op :call :tool "todo_list"})))
      (is (every? #(= (str "Bearer " token) (get-in % [:headers "authorization"])) @seen)
          "no bridge or other-agent token crosses this boundary")
      (is (= [{:actor actor :tool "todo_list"}] (:calls @state)))
      (reset! seen [])
      (swap! state assoc :calls []))))

(def ^:private agent-a-env
  "The environment reference agent-a's credential is configured under."
  (get-in (credential-policy) ["agent-a" :token-env]))

(def ^:private newline-token
  "agent-a's token as an env file leaves it: with a trailing newline."
  (str (tokens "agent-a") "\n"))

(def ^:private loopback-url
  "A loopback url nothing listens on: plain http may carry a bearer there."
  "http://127.0.0.1:9")

(deftest a-token-with-a-control-character-is-refused-without-echoing-it
  (let [c (channel/make (assoc target :url loopback-url :credentials (credential-policy)
                               :credential-source (->Environment {agent-a-env newline-token})))
        a (manifest-as c "agent-a" #{:read})]
    (is (= :channel/credential-invalid (get-in a [:error :type])) (pr-str a))
    (is (not (str/includes? (pr-str a) (tokens "agent-a"))) "the token text is never echoed")
    (is (str/includes? (get-in a [:error :message]) agent-a-env) "the refusal names the env var"))
  (testing "the JDK adapter never echoes the header value it refuses"
    (let [a (port/-request! (autonomous.bridge.http.jdk/client)
                            {:method :post :url (str loopback-url "/mcp")
                             :headers (http/bearer-headers newline-token) :body "{}"})]
      (is (= :channel/transport-failed (get-in a [:error :type])))
      (is (not (str/includes? (pr-str a) (tokens "agent-a"))) (pr-str a)))))

(deftest a-configured-credential-that-is-unset-never-goes-anonymous
  (doseq [[why values] [["unset" {}] ["empty" {agent-a-env ""}] ["blank" {agent-a-env "  "}]]]
    (testing why
      (let [[client _ _] (open-stub)
            seen (atom [])
            spy  (reify port/IHttpClient
                   (-request! [_ req] (swap! seen conj req) (port/-request! client req))
                   (-open-stream! [_ req sink] (swap! seen conj req) (port/-open-stream! client req sink)))
            c    (channel/make (assoc target :credentials (credential-policy)
                                      :credential-source (->Environment values) :http/client spy))
            a    (manifest-as c "agent-a" #{:read})]
        (is (= :channel/credential-unset (get-in a [:error :type])) (pr-str a))
        (is (str/includes? (get-in a [:error :message]) agent-a-env) "the refusal names the env var")
        (is (empty? @seen) "nothing was sent")))))

(defn- spied
  "A channel on `t` over a fresh stub, plus the requests it sent."
  [t]
  (let [[client _ _] (open-stub)
        seen (atom [])
        spy  (reify port/IHttpClient
               (-request! [_ req] (swap! seen conj req) (port/-request! client req))
               (-open-stream! [_ req sink] (swap! seen conj req) (port/-open-stream! client req sink)))]
    [(channel/make (assoc t :credential-source (source) :http/client spy)) seen]))

(def ^:private stranger "agent-z")

(deftest an-actor-with-no-credential-entry-never-goes-anonymous
  (let [[c seen] (spied (assoc target :credentials (credential-policy)))
        a        (manifest-as c stranger #{:read})]
    (is (= {:type :channel/credential-missing :data {:actor stranger :target (:target/id target)}}
           (select-keys (:error a) [:type :data]))
        (pr-str a))
    (is (not-any? #(str/includes? (pr-str a) %) (vals tokens)) "no credential value is named")
    (is (empty? @seen) "nothing was sent"))
  (testing "a target with no credential configuration at all stays anonymous"
    (let [[c seen] (spied target)]
      (manifest-as c stranger #{:read})
      (is (seq @seen))
      (is (not-any? #(get-in % [:headers "authorization"]) @seen)))))

(deftest a-refused-actor-leaves-no-channel-state
  (let [[c seen] (spied (assoc target :credentials (credential-policy)))]
    (doseq [i (range 50)]
      (doseq [req [{:op :manifest} {:op :call :tool "todo_list"} {:op :read :uri "app://db"}]]
        (is (= :channel/credential-missing (get-in (as c (str "stranger-" i) #{:read} req) [:error :type])))))
    (is (empty? @(:slots (:ch c))) "no cache slot per refused actor")
    (is (empty? @(:locks (:ch c))) "no lock per refused actor")
    (is (empty? @(:sessions (:ch c))))
    (is (empty? @seen) "nothing was sent")
    (manifest-as c "agent-a" #{:read})
    (is (= #{"agent-a"} (set (keys @(:slots (:ch c))))) "a configured actor still gets its slot")))

(deftest an-empty-credential-policy-never-goes-anonymous
  (let [[c seen] (spied (assoc target :credentials {}))
        a        (manifest-as c "agent-a" #{:read})]
    (is (= :channel/credential-missing (get-in a [:error :type])) (pr-str a))
    (is (empty? @seen) "nothing was sent"))
  (testing "and the schema refuses an empty policy"
    (is (not (m/validate bs/Target (assoc target :credentials {}))))))

(defn- spy-client
  "A stub client that records every request it is handed, plus that record."
  []
  (let [[client _ _] (open-stub)
        seen (atom [])]
    [(reify port/IHttpClient
       (-request! [_ req] (swap! seen conj req) (port/-request! client req))
       (-open-stream! [_ req sink] (swap! seen conj req) (port/-open-stream! client req sink)))
     seen]))

(def ^:private live-session {:id "sid-agent-z" :actor stranger})

(defn- stream-and-close
  "The answers of opening a stream and closing a session as `actor` on `t`
   with credential `values`, plus the requests that went out."
  [t values actor]
  (let [[client seen] (spy-client)
        src           (->Environment values)
        grant         {:actor actor}
        ses           (assoc live-session :actor actor)]
    {:stream (ses/open-stream! client src t grant ses (fn [_]) (fn []))
     :close  (ses/close-session! client src t grant ses)
     :seen   @seen}))

(deftest stream-open-and-session-close-fail-closed
  (testing "an actor with no credential entry"
    (let [{:keys [stream close seen]} (stream-and-close (assoc target :credentials (credential-policy))
                                                        {"REMOTE_AGENT_A" "aut_a"} stranger)]
      (is (= :channel/credential-missing (get-in stream [:error :type])) (pr-str stream))
      (is (= :channel/credential-missing (get-in close [:error :type])) (pr-str close))
      (is (empty? seen) "no stream was opened and no DELETE went out")))
  (testing "a configured credential that is unset"
    (let [{:keys [stream close seen]} (stream-and-close (assoc target :credentials (credential-policy))
                                                        {} "agent-a")]
      (is (= :channel/credential-unset (get-in stream [:error :type])) (pr-str stream))
      (is (= :channel/credential-unset (get-in close [:error :type])) (pr-str close))
      (is (empty? seen))))
  (testing "a bearer refused over plain http to another host"
    (let [{:keys [stream close seen]} (stream-and-close (assoc target :url plain-remote-url
                                                               :credentials (credential-policy))
                                                        {"REMOTE_AGENT_A" "aut_a"} "agent-a")]
      (is (= :channel/insecure-transport (get-in stream [:error :type])) (pr-str stream))
      (is (= :channel/insecure-transport (get-in close [:error :type])) (pr-str close))
      (is (not-any? #(str/includes? (pr-str [stream close]) %) (vals tokens)))
      (is (empty? seen)))))

(deftest a-hostile-actor-is-cut-and-escaped-in-the-refusal
  (let [hostile  (str "evil\n\u001b[31mFAKE LOG LINE\r" (apply str (repeat 200 "y")))
        [c seen] (spied (assoc target :credentials (credential-policy)))
        a        (manifest-as c hostile #{:read})
        msg      (get-in a [:error :message])
        shown    (get-in a [:error :data :actor])]
    (is (= :channel/credential-missing (get-in a [:error :type])) (pr-str a))
    (is (every? #(<= 0x20 (int %) 0x7E) msg) "the message is printable ASCII only")
    (is (= (naming/shown-actor hostile) shown) "the data carries the actor as naming/shown-actor shows it")
    (is (= 64 (count shown)) "the cut counts escaped characters: 64 of them")
    (is (str/starts-with? shown "evil\\u000a\\u001b[31mFAKE LOG LINE\\u000dyyy")
        "a newline, an ESC and a carriage return are escaped, not dropped")
    (is (str/includes? msg (str "\"" shown "\" (+" (- (count (naming/actor-text hostile)) 64) " chars)"))
        "the message quotes the shown actor and says how much was cut")
    (is (not (str/includes? msg (apply str (repeat 100 "y")))))
    (is (empty? @seen) "nothing was sent")))

(defn- refused-actor
  "The :error of a manifest asked as `actor` on a target whose credential
   policy has no entry for it."
  [actor]
  (let [[c _] (spied (assoc target :credentials (credential-policy)))]
    (:error (manifest-as c actor #{:read}))))

(deftest a-refusal-escapes-separators-and-bidi-controls
  (doseq [c [\u2028 \u2029 \u200E \u200F \u202A \u202E \u2066 \u2069 \u061C \u200B \u200C \u200D \uFEFF]]
    (let [e   (refused-actor (str "a" c "b"))
          esc (format "a\\u%04xb" (int c))]
      (is (= esc (get-in e [:data :actor])) (format "U+%04X is escaped, lowercase hex" (int c)))
      (is (str/includes? (:message e) (str "\"" esc "\"")) (format "U+%04X in the message" (int c)))
      (is (every? #(<= 0x20 (int %) 0x7E) (:message e)))))
  (is (= "agent-\\u00e9" (get-in (refused-actor "agent-é") [:data :actor]))
      "a non-ASCII letter is escaped too")
  (is (= "a\\u0022\\u005cb" (get-in (refused-actor "a\"\\b") [:data :actor]))
      "a quote and a backslash are escaped, so the quoted actor has no quote inside")
  (is (str/includes? (:message (refused-actor "ops (+9 chars)")) "agent \"ops (+9 chars)\" on ")
      "an uncut actor named like a cut note has no note after its closing quote"))

(deftest distinct-actors-stay-distinct-in-the-refusal
  (let [actors ["ab" "a\u200bb" "a\u200cb" "a\u202eb" "a\uFEFFb" "a b" "a\u00a0b"
                "agent-é" "agent-e\u0301" "agent-\uD83D\uDE00" "agent-\uD83D\uDE01"
                "agent-\\u00e9" "a\nb" "a\\u000ab"]
        shown  (map #(get-in (refused-actor %) [:data :actor]) actors)
        msgs   (map #(:message (refused-actor %)) actors)]
    (is (= (count actors) (count (set shown))) (pr-str (zipmap actors shown)))
    (is (= (count actors) (count (set msgs))))
    (is (not= (get-in (refused-actor "ab") [:data :actor])
              (get-in (refused-actor "a\u200bb") [:data :actor]))
        "a zero-width space no longer hides: \"a\u200bb\" and \"ab\" show apart")
    (is (= shown (map naming/shown-actor actors)) "one rule: naming/shown-actor")))

(deftest the-cut-keeps-a-surrogate-pair-whole
  (let [emoji "\uD83D\uDE00"
        pair  "\\ud83d\\ude00"]
    (testing "an astral character is shown as its whole pair of escapes"
      (is (= (str "agent-" pair) (get-in (refused-actor (str "agent-" emoji)) [:data :actor]))))
    (testing "a pair that would cross the 64-character cut is left out whole"
      (let [actor (str (apply str (repeat 52 "a")) emoji emoji)
            e     (refused-actor actor)
            shown (get-in e [:data :actor])]
        (is (= (str (apply str (repeat 52 "a")) pair) shown) "52 + 12 = 64; the second pair does not fit")
        (is (= 64 (count shown)))
        (is (not (str/ends-with? shown "\\ud83d")) "no lone high-surrogate escape at the end")
        (is (str/includes? (:message e) (str "\"" shown "\" (+12 chars)"))
            "the message counts the escaped characters cut, after the closing quote")))
    (testing "a pair that does not fit at all is not split either"
      (is (= (apply str (repeat 58 "a"))
             (get-in (refused-actor (str (apply str (repeat 58 "a")) emoji)) [:data :actor]))))))

(deftest every-request-names-its-protocol-and-what-it-accepts
  (let [[c seen] (spied (assoc target :credentials (credential-policy)))]
    (manifest-as c "agent-a" #{:read})
    (is (<= 3 (count @seen)) "initialize, initialized, the stream and tools/list")
    (is (every? #(= rpc/protocol-version (get-in % [:headers "mcp-protocol-version"])) @seen))
    (is (every? #(contains? #{"application/json, text/event-stream" "text/event-stream"}
                            (get-in % [:headers "accept"]))
                @seen))
    (is (some #(= "application/json, text/event-stream" (get-in % [:headers "accept"])) @seen))))

(defn- negotiating
  "A client over a fresh stub whose initialize answers protocolVersion
   `revision`, plus the [JSON-RPC-method-or-kind version-header] of every
   request it was handed."
  [revision]
  (let [[client _ _] (open-stub)
        seen   (atom [])
        method #(:method (json/read-json (str (:body %))))
        note!  (fn [kind req] (swap! seen conj [kind (get-in req [:headers "mcp-protocol-version"])]))]
    [(reify port/IHttpClient
       (-request! [_ req]
         (let [kind (if (= :delete (:method req)) :delete (method req))]
           (note! kind req)
           (cond-> (port/-request! client req)
             (= "initialize" kind)
             (assoc-in [:ok :body] (json/write {:jsonrpc "2.0" :id (:rpc-id req)
                                                :result {:protocolVersion revision}})))))
       (-open-stream! [_ req sink]
         (note! :stream req)
         (port/-open-stream! client req sink)))
     seen]))

(deftest every-later-request-names-the-revision-the-remote-answered
  (let [older        "2025-03-26"
        [client seen] (negotiating older)
        t            (assoc target :credentials (credential-policy)
                            :credential-source (source) :http/client client)
        c            (channel/make t)]
    (is (answer/ok? (manifest-as c "agent-a" #{:read})))
    (is (answer/ok? (as c "agent-a" #{:write} {:op :call :tool "todo_add"})))
    (is (= [["initialize" rpc/protocol-version]
            ["notifications/initialized" older]
            [:stream older]
            ["tools/list" older]
            ["tools/call" older]]
           @seen))
    (testing "closing the session names it too"
      (let [ses (:ok (ses/open-session! client (source) t {:actor "agent-a"} 2000))]
        (ses/close-session! client (source) t {:actor "agent-a"} ses)
        (is (= [:delete older] (peek @seen))))))
  (testing "an answer that is no revision is never sent back: this bridge's own is"
    (doseq [odd [nil "" 20250326 "2025-03-26\r\nx-evil: 1" (apply str (repeat 65 "9"))]]
      (let [[client seen] (negotiating odd)]
        (is (answer/ok? (ses/open-session! client (source) (assoc target :credentials (credential-policy))
                                           {:actor "agent-a"} 2000)))
        (is (= ["notifications/initialized" rpc/protocol-version] (peek @seen)) (pr-str odd))))))

(deftest protocol-headers-take-a-session-or-its-id
  (let [headers #(ses/protocol-headers {"authorization" "x"} "text/event-stream" %)
        bare    {"authorization" "x" "accept" "text/event-stream" "mcp-protocol-version" rpc/protocol-version}]
    (is (= bare (headers nil)))
    (is (= (assoc bare "mcp-session-id" "sid-1") (headers "sid-1") (headers {:id "sid-1"})))
    (is (= (assoc bare "mcp-session-id" "sid-1" "mcp-protocol-version" "2025-03-26")
           (headers {:id "sid-1" :revision "2025-03-26"})))))

(deftest credential-config-promotes-references-only
  (let [entry {:app "todo" :channel :http :url remote-url
               :credentials (credential-policy)}
        cfg (:ok (config/promote {:targets [entry]} {} {} nil {}))]
    (is (= (credential-policy) (get-in cfg [:targets 0 :credentials])))
    (is (= {:target/kind :http :target/id "todo" :url remote-url}
           (cli/target-label (first (:targets cfg)))))))

(deftest list-changed-refreshes-only-the-notified-actor
  (let [[c state streams] (ch)
        names #(mapv :name (:tools (:ok (manifest-as c % #{:read}))))]
    (is (= ["todo_add" "todo_list"] (names "agent-a")))
    (is (= ["todo_list"] (names "agent-b")))
    (is (= #{"agent-a" "agent-b"} (set (keys @streams))))
    (swap! state assoc :scopes {"agent-a" #{:read} "agent-b" #{:read :write}})
    (is (= ["todo_add" "todo_list"] (names "agent-a")) "without an event, the cached listing")
    ((get-in @streams ["agent-a" :text!])
     (str "data: " (json/write {:jsonrpc "2.0" :method rpc/list-changed}) "\n\n"))
    (is (= ["todo_list"] (names "agent-a")) "A's listing is refetched after its list_changed")
    (is (= ["todo_list"] (names "agent-b")) "B was not notified: its cached listing stands")))

(defn- notifying-during-list
  "A client over stub `client` that, the first time it serves a
   tools/list, first pushes a list_changed to that actor's stream."
  [client streams]
  (let [fired? (atom false)]
    (reify port/IHttpClient
      (-request! [_ req]
        (when (and (= "tools/list" (:method (json/read-json (str (:body req)))))
                   (compare-and-set! fired? false true))
          ((get-in @streams [(actor-of req) :text!])
           (str "data: " (json/write {:jsonrpc "2.0" :method rpc/list-changed}) "\n\n")))
        (port/-request! client req))
      (-open-stream! [_ req sink] (port/-open-stream! client req sink)))))

(deftest a-list-changed-during-a-fetch-is-not-lost
  (let [[client state streams] (open-stub)
        c (channel/make (assoc target :credentials (credential-policy) :ttl-ms 60000
                               :credential-source (source)
                               :http/client (notifying-during-list client streams)))
        first-look (manifest-as c "agent-b" #{:read})]
    (is (= ["todo_list"] (mapv :name (:tools (:ok first-look))))
        "the look answers the listing it fetched")
    (swap! state assoc-in [:scopes "agent-b"] #{:read :write})
    (is (= ["todo_add" "todo_list"] (mapv :name (:tools (:ok (manifest-as c "agent-b" #{:read})))))
        "the event that arrived mid-fetch still forces the next look to refetch")))

(defn- slow-initialize
  "A client over stub `client` that counts initializes in `opened` and
   holds each for a moment, widening the open race."
  [client opened]
  (reify port/IHttpClient
    (-request! [_ req]
      (when (= "initialize" (:method (json/read-json (str (:body req)))))
        (swap! opened inc)
        (Thread/sleep 50))
      (port/-request! client req))
    (-open-stream! [_ req sink] (port/-open-stream! client req sink))))

(deftest concurrent-looks-by-one-actor-open-one-session
  (let [[client _ _] (open-stub)
        opened (atom 0)
        c      (channel/make (assoc target :credentials (credential-policy) :credential-source (source)
                                    :http/client (slow-initialize client opened)))
        calls  (doall (repeatedly 8 #(future (as c "agent-a" #{:read} {:op :call :tool "todo_list"}))))]
    (is (every? #(answer/ok? (deref % 5000 nil)) calls))
    (is (= 1 @opened) "one session was opened for the actor")))

(defn- stream-opens-after-a-drop
  "How many stream opens `agent-a` makes on a channel whose retry interval
   is `retry-ms`, when its stream ends between two calls."
  [retry-ms]
  (let [[client _ streams] (open-stub)
        opens (atom 0)
        spy   (reify port/IHttpClient
                (-request! [_ req] (port/-request! client req))
                (-open-stream! [_ req sink] (swap! opens inc) (port/-open-stream! client req sink)))
        c     (channel/make (assoc target :credentials (credential-policy) :credential-source (source)
                                   :stream-retry-ms retry-ms :http/client spy))
        call  #(as c "agent-a" #{:read} {:op :call :tool "todo_list"})]
    (call)
    ((get-in @streams ["agent-a" :close!]))
    (call)
    @opens))

(defn- notification-first
  "A client over stub `client` that answers every POST as SSE, a
   list_changed notification before the stub's own reply."
  [client]
  (reify port/IHttpClient
    (-request! [_ req]
      (answer/let-answer [resp (port/-request! client req)]
        (answer/ok (-> resp
                       (assoc :body (str list-changed-event "data: " (:body resp) "\n\n"))
                       (assoc-in [:headers "content-type"] "text/event-stream")))))
    (-open-stream! [_ req sink] (port/-open-stream! client req sink))))

(deftest a-notification-before-the-reply-never-hides-it
  (let [[client state _] (open-stub)
        c (channel/make (assoc target :credentials (credential-policy) :credential-source (source)
                               :http/client (notification-first client)))]
    (is (= ["todo_list"] (mapv :name (:tools (:ok (manifest-as c "agent-b" #{:read})))))
        "tools/list reads the listing, not the notification")
    (is (= {:ok {:by "agent-a" :tool "todo_add" :args {}}}
           (as c "agent-a" #{:write} {:op :call :tool "todo_add" :args {}})))
    (is (= 1 (count (:calls @state))) "the tool ran once")))

(defn- erring-on
  "A client over stub `client` that answers JSON-RPC `method` with an
   id-matched error reply naming `secret`."
  [client method secret]
  (reify port/IHttpClient
    (-request! [_ req]
      (let [msg (json/read-json (str (:body req)))]
        (if (= method (:method msg))
          (json-response 200 {:jsonrpc "2.0" :id (:id msg) :error {:code -32603 :message secret}})
          (port/-request! client req))))
    (-open-stream! [_ req sink] (port/-open-stream! client req sink))))

(deftest a-2xx-without-a-reply-to-the-request-is-an-unknown-outcome
  (let [[client _ _] (open-stub)
        silent (reify port/IHttpClient
                 (-request! [_ req]
                   (if (= "tools/call" (:method (json/read-json (str (:body req)))))
                     {:ok {:status 200 :headers {"content-type" "text/event-stream"} :body list-changed-event}}
                     (port/-request! client req)))
                 (-open-stream! [_ req sink] (port/-open-stream! client req sink)))
        c (channel/make (assoc target :credentials (credential-policy) :credential-source (source)
                               :http/client silent))]
    (is (= :channel/outcome-unknown
           (get-in (as c "agent-a" #{:write} {:op :call :tool "todo_add"}) [:error :type])))))

(deftest an-error-reply-is-refused-not-taken-as-empty
  (let [[client _ _] (open-stub)
        mk     #(channel/make (assoc target :credentials (credential-policy) :credential-source (source)
                                     :ttl-ms 60000 :http/client (erring-on client % "SECRET-REMOTE-TEXT")))
        listed (manifest-as (mk "tools/list") "agent-a" #{:read})
        read   (as (mk "resources/read") "agent-a" #{:read} {:op :read :uri "app://db"})]
    (is (= {:type :channel/rpc-error :data {:code -32603}} (select-keys (:error listed) [:type :data]))
        "tools/list: an error reply is not a fresh empty listing")
    (is (= :channel/rpc-error (get-in read [:error :type])) "resources/read: an error reply is not Ok nil")
    (is (not-any? #(str/includes? (pr-str %) "SECRET") [listed read])))
  (testing "a reply with no map result"
    (is (= :channel/rpc-error (get-in (rpc/result-of {:id 1 :result "x"}) [:error :type])))
    (is (= {:ok {:tools []}} (rpc/result-of {:id 1 :result {:tools []}})))))

(deftest a-dead-stream-is-reopened-on-the-next-look-rate-limited
  (is (= 2 (stream-opens-after-a-drop 0)) "the next look reopens the ended stream")
  (is (= 1 (stream-opens-after-a-drop 60000)) "not again within the retry interval"))

(deftest an-old-stream-ending-after-a-renewal-keeps-the-new-one
  (let [[client state _] (open-stub)
        sinks (atom [])
        spy   (reify port/IHttpClient
                (-request! [_ req] (port/-request! client req))
                (-open-stream! [_ req sink] (swap! sinks conj sink) (port/-open-stream! client req sink)))
        c     (channel/make (assoc target :credentials (credential-policy) :credential-source (source)
                                   :stream-retry-ms 0 :ttl-ms 0 :http/client spy))
        look  #(manifest-as c "agent-a" #{:read})]
    (look)
    (swap! state update :sessions dissoc "sid-agent-a")
    (is (answer/ok? (look)) "the forgotten session is renewed")
    (is (= 2 (count @sinks)) "the renewal opened a second stream")
    ((:close! (first @sinks)))
    (look)
    (is (= 2 (count @sinks)) "the old stream's end left the new stream held")
    ((:close! (second @sinks)))
    (look)
    (is (= 3 (count @sinks)) "the new stream's own end is still noticed")))

(deftest a-remote-without-a-stream-is-not-asked-again
  (let [[client _ _] (open-stub)
        opens (atom 0)
        spy   (reify port/IHttpClient
                (-request! [_ req] (port/-request! client req))
                (-open-stream! [_ _req _sink]
                  (swap! opens inc)
                  (answer/refusal :channel/stream-refused "the remote stream answered 405" {:status 405})))
        c     (channel/make (assoc target :credentials (credential-policy) :credential-source (source)
                                   :stream-retry-ms 0 :http/client spy))]
    (dotimes [_ 3] (as c "agent-a" #{:read} {:op :call :tool "todo_list"}))
    (is (= 1 @opens) "a 405 is terminal: the stream is never reopened"))
  (testing "the attempt is stamped when it completes, with its outcome"
    (is (= {:listen-at 9 :close! :c} (hc/listened {} {:ok {:close! :c}} 9)))
    (is (= {:listen-at 9} (hc/listened {} (answer/refusal :x "y" {:status 503}) 9)))
    (is (:stream-none? (hc/listened {} (answer/refusal :x "y" {:status 405}) 9)))))

(defn- held-initialize
  "A client over stub `client` whose initialize delivers `entered`, then
   waits for `release`."
  [client entered release]
  (reify port/IHttpClient
    (-request! [_ req]
      (when (= "initialize" (:method (json/read-json (str (:body req)))))
        (deliver entered true)
        (deref release 5000 nil))
      (port/-request! client req))
    (-open-stream! [_ req sink] (port/-open-stream! client req sink))))

(deftest a-live-session-is-used-while-its-lock-is-busy
  (let [[client _ streams] (open-stub)
        opens   (atom 0)
        entered (promise)
        release (promise)
        spy     (reify port/IHttpClient
                  (-request! [_ req] (port/-request! client req))
                  (-open-stream! [_ req sink]
                    (when (< 1 (swap! opens inc)) (deliver entered true) (deref release 5000 nil))
                    (port/-open-stream! client req sink)))
        c       (channel/make (assoc target :credentials (credential-policy) :credential-source (source)
                                     :stream-retry-ms 0 :lock-wait-ms 100 :http/client spy))
        call    #(as c "agent-a" #{:read} {:op :call :tool "todo_list"})]
    (call)
    ((get-in @streams ["agent-a" :close!]))
    (let [reviving (future (call))]
      (is (deref entered 2000 false) "the first look is reopening the stream under the lock")
      (is (answer/ok? (call)) "a look meanwhile uses the live session, never :channel/busy")
      (deliver release true)
      (is (answer/ok? (deref reviving 5000 nil))))))

(deftest a-look-waits-for-the-session-lock-only-so-long
  (let [[client _ _] (open-stub)
        entered (promise)
        release (promise)
        c       (channel/make (assoc target :credentials (credential-policy) :credential-source (source)
                                     :lock-wait-ms 100 :http/client (held-initialize client entered release)))
        call    #(as c "agent-a" #{:read} {:op :call :tool "todo_list"})
        first*  (future (call))]
    (is (deref entered 2000 false) "the first look holds the lock inside initialize")
    (is (= :channel/busy (get-in (call) [:error :type])) "a second look is refused, not parked")
    (deliver release true)
    (is (answer/ok? (deref first* 5000 nil)) "the first look completes")
    (is (answer/ok? (call)) "once the session exists the lock is not needed"))
  (is (= 2000 (hc/lock-wait-ms target)) "the default wait is the target's timeout"))

(deftest the-lock-wait-is-a-positive-integer
  (is (m/validate bs/Target (assoc target :lock-wait-ms 100)))
  (doseq [bad ["100" 0 -1 1.5 nil]]
    (is (not (m/validate bs/Target (assoc target :lock-wait-ms bad))) (pr-str bad))))

(deftest a-stored-listing-is-fresh-only-at-its-own-revision
  (let [sl (assoc hc/empty-slot :revision 3)]
    (is (false? (:stale? (hc/stored sl {:v 1} 10 3))))
    (is (true? (:stale? (hc/stored sl {:v 1} 10 2))) "an event moved the revision meanwhile")
    (is (= {:v 1} (:manifest (hc/stored sl {:v 1} 10 2))) "the fetched listing is still kept")
    (is (= 4 (:revision (hc/mark-stale sl))))))

(deftest fleet-refreshes-the-notified-target-without-crossing-actors
  (let [[c state streams] (ch)
        f   (bf/make [["todo" (client/context {:target target :channel c :drain :inline})]]
                     {:mode :fleet :probe-ms 1000})
        srv (server/fleet-server f)
        a   (s/open-session "a" {:actor "agent-a" :scopes #{:read :write}})
        b   (s/open-session "b" {:actor "agent-b" :scopes #{:read :write}})
        names #(set (map :name (server/list-tools srv %)))]
    (is (contains? (names a) "todo__todo_add"))
    (is (not (contains? (names b) "todo__todo_add")))
    (swap! state assoc-in [:scopes "agent-b"] #{:read :write})
    ((get-in @streams ["agent-b" :text!])
     (str "data: " (json/write {:jsonrpc "2.0" :method rpc/list-changed}) "\n\n"))
    (is (contains? (names b) "todo__todo_add") "B's SSE refresh reaches the fleet")
    (is (contains? (names a) "todo__todo_add"))
    (is (not (contains? (names b) "todo__missing")))
    (is (= {:ok {:by "agent-b" :tool "todo_add" :args {}}}
           (:answer (server/call-tool srv b "todo__todo_add" {}))))))

(deftest a-remote-make-builds-the-channel
  (is (satisfies? port/IRuntimeChannel (channel/make {:target/kind :http :target/id "mk"
                                                      :url "http://127.0.0.1:9"}))))
