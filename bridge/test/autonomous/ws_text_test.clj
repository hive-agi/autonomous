(ns autonomous.ws-text-test
  "An answer of any text over a real socket: it reaches its caller, and the
   calls beside it are answered."
  (:require [autonomous.bridge.auth :as auth]
            [autonomous.bridge.channel :as channel]
            [autonomous.bridge.port :as port]
            [autonomous.runtime.registry :as registry]
            [autonomous.ws :as rt]
            [autonomous.ws.ring :as ws-ring]
            [autonomous.ws.server :as ws-server]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private token "aut_runtime_text")

(defn- wait-until [ms f]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) deadline) (Thread/sleep 20) (recur))))))

(def ^:private smile "\ud83d\ude00")

(defn- cut-inside
  "A text of `n` letters and one unit of a character of two."
  [n]
  (str (str/join (repeat n "x")) (subs smile 0 1)))

(def ^:private tools
  {:text/cut  {:description "Answer a cut text" :read-only? true :input [:map [:n :int]]
               :handler (fn [{:keys [n]} _] (cut-inside n))}
   :text/slow {:description "Answer a moment later" :read-only? true
               :handler (fn [_ _] (Thread/sleep 300) :done)}})

(defn- with-runtime
  "(f ask statuses) with a runtime of `tools` linked over a real socket. `ask`
   calls one of them, `statuses` is an atom of what the link reported."
  [f]
  (let [target {:target/kind :ws :target/id "text" :timeout-ms 5000}
        ch     (channel/make target)
        h      (:ok (ws-server/start! {:bind "127.0.0.1" :port 0 :tokens [(auth/token-entry token "text" [:runtime])]}))
        seen   (atom [])]
    (run! (fn [[id spec]] (registry/add-tool! id spec)) tools)
    (try
      (let [conn (rt/connect! {:url (str "ws://127.0.0.1:" (:port h) ws-ring/default-path) :token token
                               :runtime-id "r" :on-status (fn [status _] (swap! seen conj status))})]
        (try
          (is (wait-until 5000 #(= :open ((:status conn)))))
          (f (fn [tool args] (port/-send ch {:op :call :tool tool :args args :scopes #{:read}} "r")) seen)
          (finally (rt/disconnect! conn))))
      (finally
        (run! registry/remove-tool! (keys tools))
        ((:stop! h))))))

(deftest an-answer-cut-inside-a-character-arrives-and-harms-nobody
  (with-runtime
    (fn [ask seen]
      (doseq [n [10 8000 16383 20000 100000]]
        (testing (str n " letters")
          (let [beside (future (ask "text_slow" {}))]
            (Thread/sleep 50)
            (is (= {:ok (str (str/join (repeat n "x")) "\ufffd")} (deref (future (ask "text_cut" {:n n})) 6000 :late)))
            (is (= {:ok :done} (deref beside 6000 :late))))))
      (is (= [:connecting :hello :open] @seen) "one connection throughout"))))
