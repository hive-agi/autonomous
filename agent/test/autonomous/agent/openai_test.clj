(ns autonomous.agent.openai-test
  "The OpenAI adapter against an http-kit stub at port 0: the exact body for
   text, a picture, tools, a tool result with a picture; 429 then 200; a
   cancelled turn sends no second request; the key is in no printed value."
  (:require [autonomous.agent.model :as model]
            [autonomous.agent.openai :as openai]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as hk]))

(defn- stub-server
  "http-kit server on port 0 answering with `respond` (fn [req] -> map).
   Answers {:url :requests (atom []) :stop!}. Each request records
   {:body (parsed JSON) :headers}."
  [respond]
  (let [requests (atom [])
        handler (fn [req]
                  (let [raw (slurp (:body req))
                        parsed (json/read-str raw :key-fn keyword)]
                    (swap! requests conj {:body parsed :headers (:headers req) :raw raw})
                    (respond req parsed)))
        srv (hk/run-server handler {:ip "127.0.0.1" :port 0 :legacy-return-value? false})]
    {:url (str "http://127.0.0.1:" (hk/server-port srv) "/v1/chat/completions")
     :requests requests
     :stop! (fn [] @(hk/server-stop! srv {:timeout 1000}))}))

(defn- ok-body [content finish]
  {:status 200 :headers {"Content-Type" "application/json"}
   :body (json/write-str {:choices [{:message {:role "assistant" :content content}
                                     :finish_reason finish}]
                          :usage {:prompt_tokens 10 :completion_tokens 5}})})

(defn- call [m req]
  (model/answer m (merge {:system "sys" :cancelled? (constantly false)} req)))

(deftest exact-body-for-text
  (let [stub (stub-server (fn [_ _] (ok-body "hello" "stop")))
        m (openai/model {:url (:url stub) :api-key "sk-key" :model "m1" :max-tokens 99 :temperature 0.2})]
    (try
      (let [a (call m {:messages [{:role :user :content [{:content/kind :text :text "hi"}]}]})]
        (is (= {:text "hello" :calls [] :stop :done :usage {:in 10 :out 5}} a))
        (let [{:keys [body headers]} (first @(:requests stub))]
          (is (= "m1" (:model body)))
          (is (= 99 (:max_tokens body)))
          (is (= 0.2 (:temperature body)))
          (is (= [{:role "system" :content "sys"}
                  {:role "user" :content "hi"}] (:messages body)))
          (is (= "Bearer sk-key" (get headers "authorization")))
          (is (nil? (:tools body)))))
      (finally ((:stop! stub))))))

(deftest exact-body-for-a-picture
  (let [stub (stub-server (fn [_ _] (ok-body "a cat" "stop")))
        m (openai/model {:url (:url stub) :api-key "sk" :model "m1"})]
    (try
      (call m {:messages [{:role :user
                           :content [{:content/kind :text :text "what is this"}
                                     {:content/kind :image :bytes "AAAA" :media-type "image/png"}]}]})
      (let [content (get-in @(:requests stub) [0 :body :messages 1 :content])]
        (is (= [{:type "text" :text "what is this"}
                {:type "image_url" :image_url {:url "data:image/png;base64,AAAA"}}] content)))
      (finally ((:stop! stub))))))

(deftest exact-body-for-tools-and-a-tool-result
  (let [stub (stub-server (fn [_ _] (ok-body nil "tool_calls"))) ;
        ;; first answer: a tool call; second: final text
        stub2 (stub-server (fn [_ _] (ok-body "done" "stop")))
        m (openai/model {:url (:url stub2) :api-key "sk" :model "m1"})]
    (try
      (let [a (call m {:messages [{:role :user :content [{:content/kind :text :text "add"}]}]
                       :tools [{:name "add" :description "Add a todo" :input-schema {:type "object" :properties {:text {:type "string"}}}}]})]
        (is (= "done" (:text a)))
        (let [body (get-in @(:requests stub2) [0 :body])]
          (is (= [{:type "function" :function {:name "add" :description "Add a todo"
                                               :parameters {:type "object" :properties {:text {:type "string"}}}}}] (:tools body)))))
      (finally ((:stop! stub2)))))
  (testing "a tool result with a picture: tool message text, then one user message with the pictures"
    (let [stub (stub-server (fn [_ _] (ok-body "seen" "stop")))
          m (openai/model {:url (:url stub) :api-key "sk" :model "m1"})]
      (try
        (call m {:messages [{:role :user :content [{:content/kind :text :text "look"}]}
                            {:role :assistant :text "" :calls [{:id "c1" :name "shot" :arguments {}}]}
                            {:role :tool :id "c1" :name "shot"
                             :content [{:content/kind :text :text "here is the shot"}
                                       {:content/kind :image :bytes "BBBB" :media-type "image/jpeg"}]}]})
        (let [msgs (get-in @(:requests stub) [0 :body :messages])]
          (is (= ["system" "user" "assistant" "tool" "user"] (mapv :role msgs)))
          (let [tool (nth msgs 3)
                pic-user (nth msgs 4)]
            (is (= "c1" (:tool_call_id tool)))
            (is (= "here is the shot" (:content tool)))
            (is (string? (:content tool)) "tool message holds text only")
            (is (some #(= "image_url" (:type %)) (:content pic-user)))
            (is (= [{:url "data:image/jpeg;base64,BBBB"}]
                   (mapv :image_url (filter #(= "image_url" (:type %)) (:content pic-user)))))))
        (finally ((:stop! stub))))))
  (testing "assistant tool_calls go out in wire shape"
    (let [stub (stub-server (fn [_ _] (ok-body "ok" "stop")))
          m (openai/model {:url (:url stub) :api-key "sk" :model "m1"})]
      (try
        (call m {:messages [{:role :user :content [{:content/kind :text :text "go"}]}
                            {:role :assistant :text nil :calls [{:id "c1" :name "add" :arguments {:text "milk"}}]}
                            {:role :tool :id "c1" :name "add" :content [{:content/kind :text :text "ok"}]}]})
        (let [amsg (nth (get-in @(:requests stub) [0 :body :messages]) 2)]
          (is (= [{:id "c1" :type "function"
                   :function {:name "add" :arguments "{\"text\":\"milk\"}"}}] (:tool_calls amsg))))
        (finally ((:stop! stub)))))))

(deftest a-429-then-200-is-retried
  (let [n (atom 0)
        stub (stub-server (fn [_ _]
                            (if (= 1 (swap! n inc))
                              {:status 429 :headers {"Retry-After" "0"}
                               :body "{\"error\":\"rate limited\"}"}
                              (ok-body "recovered" "stop"))))
        m (openai/model {:url (:url stub) :api-key "sk" :model "m1"
                         :retry {:max-retries 3 :initial-ms 1 :max-ms 10}})]
    (try
      (let [a (call m {:messages [{:role :user :content [{:content/kind :text :text "hi"}]}]})]
        (is (= "recovered" (:text a)))
        (is (= 2 (count @(:requests stub))) "one retry after 429"))
      (finally ((:stop! stub))))))

(deftest a-cancelled-turn-sends-no-second-request
  (testing "cancelled while the first request is in flight: the 429 retry sends nothing"
    (let [cancelled? (atom false)
          stub (stub-server (fn [_ _]
                              (reset! cancelled? true)
                              {:status 429 :headers {} :body "{\"error\":\"rate limited\"}"}))
          m (openai/model {:url (:url stub) :api-key "sk" :model "m1"
                           :retry {:max-retries 5 :initial-ms 1 :max-ms 10}})]
      (try
        (let [a (call m {:messages [{:role :user :content [{:content/kind :text :text "hi"}]}]
                         :cancelled? #(boolean @cancelled?)})]
          (is (map? a))
          (is (= 1 (count @(:requests stub))) "no retry after the cancel"))
        (finally ((:stop! stub))))))
  (testing "cancelled before the request starts: nothing is sent"
    (let [stub (stub-server (fn [_ _] (ok-body "never" "stop")))
          m (openai/model {:url (:url stub) :api-key "sk" :model "m1"})]
      (try
        (call m {:messages [{:role :user :content [{:content/kind :text :text "hi"}]}]
                 :cancelled? (constantly true)})
        (is (empty? @(:requests stub)))
        (finally ((:stop! stub)))))))

(deftest the-key-is-in-no-printed-value
  (let [secret "sk-TOPSECRET-123"
        m (openai/model {:url "http://127.0.0.1:1/v1/chat/completions" :api-key secret :model "m1"})]
    (is (not (str/includes? (pr-str m) secret)))
    (is (not (str/includes? (str m) secret)))
    (is (not (str/includes? (pr-str m) (str "api-key " (pr-str secret)))))
    (is (str/includes? (pr-str m) "<hidden>"))
    (is (not (str/includes? (pr-str [m]) secret)))

    (testing "an error message is scrubbed of the key"
      (let [handlers {:http/request (fn [_] {:status 401 :body (str "bad key " secret)})}
            m2 (openai/model {:url "http://127.0.0.1:1/v1/chat/completions" :api-key secret :model "m1" :handlers handlers})
            r (call m2 {:messages [{:role :user :content [{:content/kind :text :text "hi"}]}]})]
        (is (map? r))
        (is (contains? r :propolis/error))
        (is (not (str/includes? (pr-str r) secret)))
        (is (not (str/includes? (:message r) secret)))))
    (testing "an exception carrying the key is scrubbed too"
      (let [handlers {:http/request (fn [_] (throw (ex-info (str "boom " secret) {})))}
            m3 (openai/model {:url "http://127.0.0.1:1/v1/chat/completions" :api-key secret :model "m1" :handlers handlers})
            r (call m3 {:messages [{:role :user :content [{:content/kind :text :text "hi"}]}]})]
        (is (contains? r :propolis/error))
        (is (not (str/includes? (pr-str r) secret)))))))

(deftest answer-maps-the-openai-wire-to-the-model-answer
  (let [stub (stub-server (fn [_ _]
                            {:status 200 :headers {"Content-Type" "application/json"}
                             :body (json/write-str
                                    {:choices [{:message {:role "assistant" :content nil
                                                          :tool_calls [{:id "c1" :type "function"
                                                                        :function {:name "add" :arguments "{\"text\":\"milk\"}"}}
                                                                       {:id "c2" :type "function"
                                                                        :function {:name "bad" :arguments "not json"}}]}
                                                 :finish_reason "tool_calls"}]
                                     :usage {:prompt_tokens 7 :completion_tokens 3}})}))
        m (openai/model {:url (:url stub) :api-key "sk" :model "m1"})]
    (try
      (let [a (call m {:messages [{:role :user :content [{:content/kind :text :text "hi"}]}]})]
        (is (= :done (:stop a)))
        (is (= {:in 7 :out 3} (:usage a)))
        (is (= [{:id "c1" :name "add" :arguments {:text "milk"}}
                {:id "c2" :name "bad" :unreadable "not json"}] (:calls a))))
      (finally ((:stop! stub))))))

(deftest an-http-401-is-an-error-value-with-no-key
  (let [stub (stub-server (fn [_ _] {:status 401 :headers {} :body "{\"error\":\"unauthorized\"}"}))
        m (openai/model {:url (:url stub) :api-key "sk-secret" :model "m1" :retry {:max-retries 0}})]
    (try
      (let [r (call m {:messages [{:role :user :content [{:content/kind :text :text "hi"}]}]})]
        (is (contains? r :propolis/error))
        (is (re-find #"401" (:message r)))
        (is (not (str/includes? (:message r) "sk-secret"))))
      (finally ((:stop! stub))))))
