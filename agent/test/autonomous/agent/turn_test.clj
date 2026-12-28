(ns autonomous.agent.turn-test
  "The turn loop: history discipline, tool calls, bounds, cancellation,
   pictures, trimming, and a generative check (test.check) over random
   scripts of answers, failures, cancels and limits."
  (:require [autonomous.agent :as agent]
            [autonomous.agent.fixture :as fixture]
            [autonomous.agent.mcp :as amcp]
            [autonomous.agent.model :as model]
            [autonomous.agent.scripted :as scripted]
            [autonomous.agent.turn :as turn]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malli.core :as m]
            [propolis.acp.v1.ports :as ports]
            [propolis.acp.v1.schema :as schema]
            [propolis.core.errors :as errors]
            [propolis.mcp.ports :as mcp])
  (:import (java.util.concurrent CountDownLatch TimeUnit)))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- run [model servers limits opts user-blocks]
  (let [emitted (atom [])
        history (atom [])
        res (turn/run-turn (merge {:history history
                                   :model model
                                   :servers servers
                                   :limits (merge turn/default-limits limits)
                                   :context 1000
                                   :system "sys"
                                   :emit! #(swap! emitted conj %)
                                   :cancelled? (constantly false)
                                   :now-ms #(System/currentTimeMillis)}
                                  opts)
                          user-blocks)]
    {:res res :emitted @emitted :history @history}))

(defn- text-blocks [s] [{:content/kind :text :text s}])

(defn- user-msg [s]
  {:role :user :content (text-blocks s)})

(defn- assistant-valid?
  "Every assistant call has exactly one tool result right after it (or the
   assistant is followed by another assistant/user only when it made no
   calls), roles alternate legally, and a user turn starts with a user
   message."
  [messages]
  (and (seq messages)
       (= :user (:role (first messages)))
       (every? (fn [m] (#{:user :assistant :tool} (:role m))) messages)
       (loop [ms (seq messages)]
         (if-not ms
           true
           (let [m (first ms)]
             (if (= :assistant (:role m))
               (let [calls (:calls m)
                     ids (mapv :id calls)
                     following (take (count ids) (drop-while #(not= :tool (:role %)) (next ms)))]
                 (if (empty? ids)
                   (recur (next ms))
                   (and (= (count ids) (count following))
                        (= ids (mapv :id following))
                        (every? #(= :tool (:role %)) following)
                        (recur (drop (count ids) (next ms))))))
               (recur (next ms))))))))

(defn- stop-of [res]
  (if (errors/error? res) :error (:stopReason res)))

;; ---------------------------------------------------------------------------
;; Basics

(deftest a-simple-answer-emits-text-and-usage
  (let [{:keys [res emitted history]}
        (run (scripted/model {:text "hello" :calls [] :stop :done :usage {:in 5 :out 2}})
             [] {} {} (text-blocks "hi"))]
    (is (= "end_turn" (:stopReason res)))
    (is (= {"usage" {"in" 5 "out" 2}} (:_meta res)))
    (is (= 2 (count emitted)))
    (let [chunk (some #(when (= "agent_message_chunk" (:sessionUpdate %)) %) emitted)
          usage (some #(when (= "usage_update" (:sessionUpdate %)) %) emitted)]
      (is (= {:type "text" :text "hello"} (:content chunk)))
      (is (= {:sessionUpdate "usage_update" :used 7 :size 1000} usage)))
    (is (m/validate schema/PromptResponse res))
    (is (every? #(m/validate schema/SessionUpdate %) emitted))
    (is (= 2 (count history)))
    (is (assistant-valid? history))))

(deftest text-given-to-on-text-is-not-emitted-again
  (let [m (reify model/IModel
            (answer [_ req]
              (do ((:on-text req) "hel")
                  ((:on-text req) "lo")
                  {:text "hello" :calls [] :stop :done :usage {:in 1 :out 1}})))
        {:keys [res emitted]} (run m [] {} {} (text-blocks "hi"))
        chunks (filter #(= "agent_message_chunk" (:sessionUpdate %)) emitted)]
    (is (= "end_turn" (:stopReason res)))
    (is (= ["hel" "lo"] (mapv #(get-in % [:content :text]) chunks))
        "text already emitted through on-text is not repeated at the end")))

(deftest text-without-on-text-is-emitted-once
  (let [m (reify model/IModel
            (answer [_ _] {:text "all at once" :calls [] :stop :done :usage {:in 1 :out 1}}))
        {:keys [emitted]} (run m [] {} {} (text-blocks "hi"))
        chunks (filter #(= "agent_message_chunk" (:sessionUpdate %)) emitted)]
    (is (= ["all at once"] (mapv #(get-in % [:content :text]) chunks)))))

(deftest a-model-reads-letters-and-not-their-escapes
  (let [srv (amcp/over-ring {:handler (fixture/app (atom []))})
        m (scripted/model {:text "" :calls [{:id "c1" :name "add" :arguments {:text "pão 1/2"}}]
                           :stop :done :usage {:in 3 :out 1}}
                          {:text "done" :calls [] :stop :done :usage {:in 4 :out 2}})
        {:keys [history]} (run m [srv] {} {} (text-blocks "add"))]
    (is (= ["{\"added\":\"pão 1/2\",\"by\":\"agent-1\"}"]
           (for [msg history :when (= :tool (:role msg)), b (:content msg)] (:text b))))))

(deftest a-text-that-says-more-than-the-structured-content-stays
  (let [answering (fn [result]
                    (:blocks (turn/call-payload
                              {:real "t" :server (reify mcp/IMcpToolCaller
                                                   (call-tool [_ _] result))}
                              {})))
        text (fn [s] [{:type "text" :text s}])]
    (is (= ["{\"a\":\"é\"}"] (map :text (answering {:content (text "{\"a\": \"\\u00e9\"}") :structuredContent {:a "é"}}))))
    (is (= ["{\"result\":[1]}"] (map :text (answering {:content (text "[1]") :structuredContent {:result [1]}}))))
    (is (= ["still running"] (map :text (answering {:content (text "still running") :structuredContent {:pending "p1"}}))))
    (is (= ["{\"a\":2}"] (map :text (answering {:content (text "{\"a\":2}") :structuredContent {:a 1}}))))
    (is (= ["{\"a\":1}" "more"]
           (map :text (answering {:content (into (text "{\"a\":1}") (text "more")) :structuredContent {:a 1}}))))))

(deftest a-tool-call-round-trip
  (let [db (atom [])
        srv (amcp/over-ring {:handler (fixture/app db)})
        m (scripted/model {:text "" :calls [{:id "c1" :name "add" :arguments {:text "milk"}}]
                           :stop :done :usage {:in 3 :out 1}}
                          {:text "done" :calls [] :stop :done :usage {:in 4 :out 2}})
        {:keys [res emitted history]} (run m [srv] {} {} (text-blocks "add milk"))]
    (is (= "end_turn" (:stopReason res)))
    (is (= [{:text "milk" :by "agent-1"}] @db))
    (is (= {"usage" {"in" 7 "out" 3}} (:_meta res)))
    (let [tc (some #(when (= "tool_call" (:sessionUpdate %)) %) emitted)
          tu (some #(when (= "tool_call_update" (:sessionUpdate %)) %) emitted)]
      (is (= {:sessionUpdate "tool_call" :toolCallId "c1" :title "add" :name "add"
              :kind "edit" :status "in_progress" :rawInput {:text "milk"}} tc))
      (is (= "completed" (:status tu)))
      (is (= "c1" (:toolCallId tu)))
      (is (= "content" (get-in tu [:content 0 :type]))))
    (is (= ["tool_call" "tool_call_update"] (mapv :sessionUpdate (filter #(#{"tool_call" "tool_call_update"} (:sessionUpdate %)) emitted))))
    (is (assistant-valid? history))
    (let [tool-msg (first (filter #(= :tool (:role %)) history))]
      (is (= "c1" (:id tool-msg)))
      (is (= "add" (:name tool-msg))))))

(deftest tool-kind-follows-mcp-annotations
  (is (= "read" (turn/tool-kind {:annotations {:readOnlyHint true}})))
  (is (= "delete" (turn/tool-kind {:annotations {:destructiveHint true}})))
  (is (= "edit" (turn/tool-kind {:annotations {:idempotentHint true}})))
  (is (= "edit" (turn/tool-kind {})))
  (is (= "My Title" (turn/tool-title {:name "x" :title "My Title"})))
  (is (= "x" (turn/tool-title {:name "x"}))))

;; ---------------------------------------------------------------------------
;; Failure paths

(deftest unknown-tool-is-a-failed-update-and-the-loop-goes-on
  (let [m (scripted/model {:text "" :calls [{:id "c1" :name "nope" :arguments {}}] :stop :done}
                          {:text "recovered" :calls [] :stop :done})
        {:keys [res emitted history]} (run m [] {} {} (text-blocks "hi"))
        tc (some #(when (= "tool_call" (:sessionUpdate %)) %) emitted)
        tu (some #(when (= "tool_call_update" (:sessionUpdate %)) %) emitted)
        tool-msg (first (filter #(= :tool (:role %)) history))]
    (is (= "end_turn" (:stopReason res)))
    (is (= "failed" (:status tu)))
    (is (= "other" (:kind tc)))
    (is (re-find #"Unknown tool" (get-in tool-msg [:content 0 :text])))
    (is (= "recovered" (:text (last history))))
    (is (assistant-valid? history))))

(deftest unreadable-arguments-are-explained-to-the-model
  (let [m (scripted/model {:text "" :calls [{:id "c1" :name "add" :unreadable "{not json"}]
                           :stop :done}
                          {:text "ok" :calls [] :stop :done})
        db (atom [])
        srv (amcp/over-ring {:handler (fixture/app db)})
        {:keys [res emitted history]} (run m [srv] {} {} (text-blocks "hi"))
        tu (some #(when (= "tool_call_update" (:sessionUpdate %)) %) emitted)
        tool-msg (first (filter #(= :tool (:role %)) history))]
    (is (= "end_turn" (:stopReason res)))
    (is (= "failed" (:status tu)))
    (is (empty? @db))
    (is (re-find #"not valid JSON" (get-in tool-msg [:content 0 :text])))))

(deftest a-tool-error-and-an-exception-are-failed-updates
  (let [failing (reify
                  mcp/IMcpToolCatalog
                  (list-tools [_ _] {:tools [{:name "boom" :description "throws" :inputSchema {:type "object"}}
                                             {:name "bad" :description "wrong args" :inputSchema {:type "object"}}]})
                  mcp/IMcpToolCaller
                  (call-tool [_ req]
                    (case (:name req)
                      "boom" (throw (ex-info "kaboom" {}))
                      "bad" (errors/error :jsonrpc/invalid-params {:message "no such arg"})
                      {})))
        m (scripted/model {:text "" :calls [{:id "c1" :name "boom" :arguments {}}
                                            {:id "c2" :name "bad" :arguments {}}]
                           :stop :done}
                          {:text "end" :calls [] :stop :done})
        {:keys [res emitted history]} (run m [failing] {} {} (text-blocks "hi"))
        updates (filter #(= "tool_call_update" (:sessionUpdate %)) emitted)
        tools (filter #(= :tool (:role %)) history)]
    (is (= "end_turn" (:stopReason res)))
    (is (= ["failed" "failed"] (mapv :status updates)))
    (is (= 2 (count tools)))
    (is (re-find #"kaboom" (get-in (first tools) [:content 0 :text])))
    (is (re-find #"no such arg" (get-in (second tools) [:content 0 :text])))
    (is (assistant-valid? history))))

(deftest a-server-listing-failure-leaves-no-tools
  (let [broken (reify
                 mcp/IMcpToolCatalog
                 (list-tools [_ _] (throw (ex-info "down" {})))
                 mcp/IMcpToolCaller
                 (call-tool [_ _] (throw (ex-info "down" {}))))
        reg (turn/registry [broken])]
    (is (= [] (:defs reg)))
    (is (= {} (:by-wire reg)))))

;; ---------------------------------------------------------------------------
;; Stop reasons and limits

(deftest stop-reasons-follow-the-model
  (is (= "max_tokens"
         (stop-of (:res (run (scripted/model {:text "x" :calls [] :stop :length}) [] {} {} (text-blocks "hi"))))))
  (is (= "refusal"
         (stop-of (:res (run (scripted/model {:text "no" :calls [] :stop :refused}) [] {} {} (text-blocks "hi"))))))
  (let [db (atom [])
        srv (amcp/over-ring {:handler (fixture/app db)})
        ;; always asks for a tool call
        m (scripted/model {:text "" :calls [{:id "c" :name "list" :arguments {}}] :stop :done}
                          {:text "" :calls [{:id "c" :name "list" :arguments {}}] :stop :done}
                          {:text "" :calls [{:id "c" :name "list" :arguments {}}] :stop :done})
        {:keys [res history]} (run m [srv] {:steps 2} {} (text-blocks "go"))]
    (is (= "max_turn_requests" (:stopReason res)))
    (is (assistant-valid? history))
    (is (= 2 (count (filter #(= :assistant (:role %)) history))))))

(deftest past-turn-ms-returns-an-error-and-keeps-calls-valid
  (let [now (atom 1000)
        m (scripted/model {:text "" :calls [{:id "c1" :name "list" :arguments {}}] :stop :done}
                          {:text "never" :calls [] :stop :done})
        call-count (atom 0)
        srv (reify
              mcp/IMcpToolCatalog
              (list-tools [_ _] {:tools [{:name "list" :description "l" :inputSchema {:type "object"}}]})
              mcp/IMcpToolCaller
              (call-tool [_ _]
                (swap! call-count inc)
                (reset! now 5000) ; the clock passes the deadline during the tool call
                {:content [{:type "text" :text "ok"}]}))
        {:keys [res emitted history]}
        (run m [srv] {:turn-ms 100} {:now-ms #(long @now)} (text-blocks "go"))]
    (is (errors/error? res))
    (is (re-find #"time limit" (:message res)))
    (is (assistant-valid? history))
    (testing "the call that ran has its result"
      (is (= "ok" (get-in (first (filter #(= :tool (:role %)) history)) [:content 0 :text]))))))

(deftest past-turn-ms-before-a-call-skips-it-with-a-result
  (let [now (atom 1000)
        m (reify model/IModel
            (answer [_ _]
              ;; the clock passes the deadline while the model answers
              (reset! now 5000)
              {:text "" :calls [{:id "c1" :name "list" :arguments {}}] :stop :done}))
        called (atom false)
        srv (reify
              mcp/IMcpToolCatalog
              (list-tools [_ _] {:tools [{:name "list" :description "l" :inputSchema {:type "object"}}]})
              mcp/IMcpToolCaller
              (call-tool [_ _] (reset! called true) {:content [{:type "text" :text "ok"}]}))
        {:keys [res history]}
        (run m [srv] {:turn-ms 100} {:now-ms #(long @now)} (text-blocks "go"))]
    (is (errors/error? res))
    (is (re-find #"time limit" (:message res)))
    (is (false? @called) "no call runs after the deadline")
    (is (assistant-valid? history))
    (is (= "The turn ran out of time before this call ran."
           (get-in (last history) [:content 0 :text])))))

(deftest cancel-between-calls-skips-the-rest-with-results
  (let [flag (atom false)
        m (scripted/model {:text "" :calls [{:id "c1" :name "list" :arguments {}}
                                            {:id "c2" :name "list" :arguments {}}]
                           :stop :done})
        calls (atom 0)
        srv (reify
              mcp/IMcpToolCatalog
              (list-tools [_ _] {:tools [{:name "list" :description "l" :inputSchema {:type "object"}}]})
              mcp/IMcpToolCaller
              (call-tool [_ _]
                (swap! calls inc)
                (reset! flag true) ; cancelled after the first call
                {:content [{:type "text" :text "ok"}]}))
        {:keys [res history]} (run m [srv] {:steps 5} {:cancelled? #(boolean @flag)} (text-blocks "go"))]
    (is (= "cancelled" (:stopReason res)))
    (is (= 1 @calls))
    (is (assistant-valid? history))
    (is (= ["ok" "The person stopped this turn before this call ran."]
           (mapv #(get-in % [:content 0 :text]) (filter #(= :tool (:role %)) history))))))

(deftest cancel-during-a-model-call
  (let [flag (atom false)
        m (reify model/IModel
            (answer [_ _]
              (reset! flag true)
              {:text "ignored" :calls [{:id "c1" :name "list" :arguments {}}] :stop :done}))
        db (atom [])
        srv (amcp/over-ring {:handler (fixture/app db)})
        {:keys [res history]} (run m [srv] {} {:cancelled? #(boolean @flag)} (text-blocks "go"))]
    (is (= "cancelled" (:stopReason res)))
    (is (assistant-valid? history))
    (is (every? #(= "The person stopped this turn before this call ran."
                    (get-in % [:content 0 :text]))
                (filter #(= :tool (:role %)) history)))))

(deftest a-second-prompt-is-refused-while-a-turn-runs
  (let [started (CountDownLatch. 1)
        release (CountDownLatch. 1)
        m (reify model/IModel
            (answer [_ _]
              (.countDown started)
              (.await release 5 TimeUnit/SECONDS)
              {:text "done" :calls [] :stop :done}))
        a (agent/agent {:model m :tools [] :new-id (constantly "s1")})
        sid (:sessionId (ports/new-session a {:cwd "/tmp" :mcpServers []}))
        first-result (future (ports/prompt a {:sessionId sid :prompt [{:type "text" :text "one"}]} identity))]
    (is (.await started 5 TimeUnit/SECONDS))
    (let [second (ports/prompt a {:sessionId sid :prompt [{:type "text" :text "two"}]} identity)]
      (is (errors/error? second))
      (is (= :jsonrpc/invalid-request (:propolis/error second))))
    (.countDown release)
    (is (= "end_turn" (:stopReason @first-result)))
    (testing "after the turn the next prompt works"
      (is (= "end_turn"
             (:stopReason (ports/prompt a {:sessionId sid :prompt [{:type "text" :text "three"}]} identity)))))))

(deftest after-an-error-cancel-or-limit-the-next-prompt-works
  (let [flag (atom false)
        steps (atom [{:text "first" :calls [] :stop :done}
                     :error-answer
                     {:text "" :calls [{:id "c" :name "list" :arguments {}}] :stop :done}
                     {:text "last" :calls [] :stop :done}])
        m (reify model/IModel
            (answer [_ _]
              (let [step (first @steps)]
                (swap! steps (fn [s] (subvec (vec s) 1)))
                (cond
                  (= step :error-answer) (errors/error :jsonrpc/internal-error {:message "boom"})
                  (map? step) step
                  :else {:text "fallback" :calls [] :stop :done}))))
        db (atom [])
        srv (amcp/over-ring {:handler (fixture/app db)})
        a (agent/agent {:model m :tools [srv] :limits {:steps 1} :new-id (constantly "s1")})
        sid (:sessionId (ports/new-session a {:cwd "/tmp" :mcpServers []}))]
    (is (= "end_turn" (:stopReason (ports/prompt a {:sessionId sid :prompt [{:type "text" :text "1"}]} identity))))
    (let [r (ports/prompt a {:sessionId sid :prompt [{:type "text" :text "2"}]} identity)]
      (is (errors/error? r)))
    (let [r (ports/prompt a {:sessionId sid :prompt [{:type "text" :text "3"}]} identity)]
      (is (= "max_turn_requests" (:stopReason r))))
    (let [r (ports/prompt a {:sessionId sid :prompt [{:type "text" :text "4"}]} identity)]
      (is (= "end_turn" (:stopReason r))))))

;; ---------------------------------------------------------------------------
;; History trimming, pictures, result cutting

(deftest history-drops-whole-old-turns-only
  (let [turn-of (fn [i] [(user-msg (apply str (repeat 50 (str i))))
                         {:role :assistant :text (apply str (repeat 50 (str i)))}])
        msgs (vec (mapcat turn-of (range 1 5))) ; 4 turns, ~100 chars each
        trimmed (turn/trim-history msgs 250)]
    (is (< (reduce + (map turn/message-chars trimmed)) 260))
    (is (= 2 (count (turn/split-turns trimmed))) "two whole turns kept")
    (is (= (text-blocks (apply str (repeat 50 "3"))) (:content (first trimmed)))
        "the oldest kept turn is whole")
    (is (= "44444444444444444444444444444444444444444444444444"
           (:text (last trimmed)))
        "the newest turn stays")
    (is (assistant-valid? trimmed)))
  (testing "the newest turn always stays even past the limit"
    (let [big (user-msg (apply str (repeat 500 "x")))
          trimmed (turn/trim-history [big {:role :assistant :text "y"}] 10)]
      (is (= 2 (count trimmed))))))

(deftest only-the-newest-pictures-are-sent
  (let [pic {:content/kind :image :bytes "AAAA" :media-type "image/png"}
        msgs [{:role :user :content [pic pic pic]}
              {:role :assistant :text "a"}
              {:role :tool :id "c" :name "t" :content [pic pic]}]
        limited (turn/limit-pictures msgs 2)]
    (is (= ["[picture]" "[picture]" "[picture]"]
           (mapv (fn [b] (if (= :image (:content/kind b)) b (:text b))) (:content (first limited))))
        "older pictures beyond the newest two become placeholders")
    (is (= [pic pic] (:content (last limited)))
        "the newest pictures are kept")))

(deftest tool-results-are-cut-and-say-how-much
  (let [[blocks cut] (turn/cut-result (text-blocks "abcdefghij") 4)]
    (is (= 4 (count (get-in blocks [0 :text]))))
    (is (= 6 cut))
    (is (= "[result cut: 6 characters omitted]" (get-in blocks [1 :text]))))
  (let [db (atom [])
        big (apply str (repeat 500 "z"))
        srv (reify
              mcp/IMcpToolCatalog
              (list-tools [_ _] {:tools [{:name "big" :description "b" :inputSchema {:type "object"}}]})
              mcp/IMcpToolCaller
              (call-tool [_ _] {:content [{:type "text" :text big}]}))
        m (scripted/model {:text "" :calls [{:id "c1" :name "big" :arguments {}}] :stop :done}
                          {:text "ok" :calls [] :stop :done})
        {:keys [history]} (run m [srv] {:result-chars 40} {} (text-blocks "go"))
        tool-msg (first (filter #(= :tool (:role %)) history))]
    (is (= 40 (count (get-in (first (:content tool-msg)) [:text]))))
    (is (= "[result cut: 460 characters omitted]" (get-in (last (:content tool-msg)) [:text])))))

(deftest wire-names-are-safe-and-mapped-back
  (let [db (atom [])
        weird (reify
                mcp/IMcpToolCatalog
                (list-tools [_ _] {:tools [{:name "my weird/name!" :description "w" :inputSchema {:type "object"}}
                                           {:name "my weird/name?" :description "w2" :inputSchema {:type "object"}}]})
                mcp/IMcpToolCaller
                (call-tool [_ req]
                  (is (= "my weird/name!" (:name req)) "the real name reaches the server")
                  {:content [{:type "text" :text "called"}]}))
        m (scripted/model (fn [req]
                            (let [names (mapv :name (:tools req))]
                              (is (every? turn/safe-name? names))
                              (is (= (count names) (count (distinct names))))
                              {:text "" :calls [{:id "c1" :name (first names) :arguments {}}]
                               :stop :done}))
                          {:text "ok" :calls [] :stop :done})
        {:keys [res emitted]} (run m [weird] {} {} (text-blocks "go"))
        tc (some #(when (= "tool_call" (:sessionUpdate %)) %) emitted)]
    (is (= "end_turn" (:stopReason res)))
    (is (= "my weird/name!" (:name tc)) "the ACP name is the real tool name")
    (is (= "completed" (:status (some #(when (= "tool_call_update" (:sessionUpdate %)) %) emitted))))))

(deftest tool-lists-are-refreshed-every-turn
  (let [calls (atom 0)
        srv (reify
              mcp/IMcpToolCatalog
              (list-tools [_ _]
                (swap! calls inc)
                {:tools [{:name "t" :description "d" :inputSchema {:type "object"}}]})
              mcp/IMcpToolCaller
              (call-tool [_ _] {:content [{:type "text" :text "ok"}]}))
        m (scripted/model {:text "one" :calls [] :stop :done}
                          {:text "two" :calls [] :stop :done}
                          {:text "three" :calls [] :stop :done})]
    (run m [srv] {} {} (text-blocks "a"))
    (run m [srv] {} {} (text-blocks "b"))
    (is (>= @calls 2) "tools are listed again at the start of every turn")))

(deftest generated-call-ids-are-unique-within-a-session
  (testing "normalize-call keeps a model's own id and generates a fresh one when absent"
    (is (= "c1" (:id (turn/normalize-call {:id "c1" :name "t" :arguments {}} 0))))
    (is (= "7" (:id (turn/normalize-call {:id 7 :name "t" :arguments {}} 0)))
        "a non-string model id is kept as its string")
    (let [a (turn/normalize-call {:name "t" :arguments {}} 0)
          b (turn/normalize-call {:name "t" :arguments {}} 0)]
      (is (string? (:id a)))
      (is (not= (:id a) (:id b)) "a generated id is never reused, even at the same index")))
  (testing "two steps and two turns of one session generate distinct ids"
    (let [db (atom [])
          srv (amcp/over-ring {:handler (fixture/app db)})
          model (scripted/model
                 ;; no ids: every call is generated; two calls per turn, two turns
                 {:text "" :calls [{:name "list" :arguments {}}] :stop :done}
                 {:text "" :calls [{:name "list" :arguments {}}] :stop :done}
                 {:text "t1 done" :calls [] :stop :done}
                 {:text "" :calls [{:name "list" :arguments {}}] :stop :done}
                 {:text "" :calls [{:name "list" :arguments {}}] :stop :done}
                 {:text "t2 done" :calls [] :stop :done})
          a (agent/agent {:model model :tools [srv] :new-id (constantly "s1")})
          sid (:sessionId (ports/new-session a {:cwd "/tmp" :mcpServers []}))
          updates (atom [])]
      (ports/prompt a {:sessionId sid :prompt [{:type "text" :text "one"}]} #(swap! updates conj %))
      (ports/prompt a {:sessionId sid :prompt [{:type "text" :text "two"}]} #(swap! updates conj %))
      (let [ids (->> @updates
                     (map :update)
                     (filter #(= "tool_call" (:sessionUpdate %)))
                     (mapv :toolCallId))
            hist @(:history (get @(:sessions a) sid))
            call-ids (vec (mapcat #(map :id (:calls %)) (filter #(= :assistant (:role %)) hist)))]
        (is (= 4 (count ids)))
        (is (= (count ids) (count (distinct ids)))
            "a host keying rows by toolCallId never overwrites an older row")
        (is (= ids call-ids) "history carries the same generated ids the updates carried")))))

;; ---------------------------------------------------------------------------
;; Generative: random scripts of answers, failures, cancels and limits

(def ^:private gen-answer
  "Random answer generator: text and optional calls with valid, unknown or
   unreadable arguments, errors, and the length/refused stop reasons."
  (gen/one-of
   [(gen/fmap (fn [t] {:text t :calls [] :stop :done :usage {:in 1 :out 1}}) gen/string-alphanumeric)
    (gen/fmap (fn [[t n]]
                {:text t
                 :calls (vec (for [i (range n)]
                               (condp = (mod i 4)
                                 0 {:id (str "c" i) :name "list" :arguments {}}
                                 1 {:id (str "c" i) :name "add" :arguments {:text "x"}}
                                 2 {:id (str "c" i) :name "nope" :arguments {}}
                                 {:id (str "c" i) :name "add" :unreadable "{bad"})))
                 :stop :done
                 :usage {:in 1 :out 0}})
              (gen/tuple gen/string-alphanumeric (gen/choose 1 3)))
    (gen/fmap (fn [m] {:error (errors/error :jsonrpc/internal-error {:message m})})
              gen/string-alphanumeric)
    (gen/elements [{:text "x" :calls [] :stop :length}
                   {:text "no" :calls [] :stop :refused}])]))

(defn- scripted-from-gen
  "A model answering `answers` in order; a {:error e} answer returns an
   error value; past the last answer it answers empty text."
  [answers]
  (let [steps (atom (vec answers))]
    (reify model/IModel
      (answer [_ _]
        (let [a (first @steps)]
          (swap! steps (fn [s] (if (seq s) (subvec (vec s) 1) [])))
          (if (and (map? a) (:error a))
            (:error a)
            (or a {:text "tail" :calls [] :stop :done})))))))

(defspec random-scripts-keep-history-valid-and-a-legal-stop 40
  (prop/for-all [answers (gen/vector gen-answer 1 4)
                 limits (gen/hash-map :steps (gen/choose 1 4)
                                      :turn-ms (gen/choose 5 100000)
                                      :result-chars (gen/choose 5 100)
                                      :history-chars (gen/choose 5 400)
                                      :pictures (gen/choose 0 3))
                 cancel-after (gen/choose 0 5)
                 turn-ms (gen/choose 5000 100000)]
    (let [db (atom [])
          srv (amcp/over-ring {:handler (fixture/app db)})
          ticks (atom 0)
          cancel? #(= cancel-after 0)
          history (atom [])
          res (turn/run-turn {:history history
                              :model (scripted-from-gen answers)
                              :servers [srv]
                              :limits (assoc limits :turn-ms turn-ms)
                              :context 1000
                              :system "sys"
                              :emit! (fn [_] nil)
                              :cancelled? cancel?
                              :now-ms (fn [] (swap! ticks inc) (* @ticks 100))}
                             (text-blocks "go"))]
      (and (if (errors/error? res)
             (string? (:message res))
             (contains? #{"end_turn" "max_tokens" "refusal" "max_turn_requests" "cancelled"}
                        (:stopReason res)))
           (assistant-valid? @history)
           (or (empty? @history)
               (string? (or (:text (last @history)) "")))))))
