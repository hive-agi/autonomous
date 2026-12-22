(ns autonomous.domain.message-test
  "The JSON form of requests, answers and frames: what is written, what is
   read back, and what is never reinterpreted. Runs on the JVM, babashka and
   ClojureScript."
  (:require [autonomous.domain.affordance :as affordance]
            [autonomous.domain.message :as message]
            [autonomous.domain.scope :as scope]
            [autonomous.domain.wire :as wire]
            [autonomous.runtime.registry :as registry]
            [autonomous.runtime.rpc :as rpc]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(deftest requests-read-as-the-runtime-takes-them
  (doseq [[json req]
          [[{"op" "call" "tool" "cart_add" "args" {"sku" "a/b" "n" 1} "actor" "ada" "scopes" ["read" "shop/refund"]}
            {:op :call :tool "cart_add" :args {:sku "a/b" :n 1} :actor "ada" :scopes #{:read :shop/refund}}]
           [{"op" "lease" "ttl-ms" 5} {:op :lease :ttl-ms 5}]
           [{"op" "call" "tool" "t" "caller" {"run/task-id" "c1" "chat-point" {"run-id" "r" "seq" 1 "turn" 2}}}
            {:op :call :tool "t" :caller {:run/task-id "c1" :chat-point {:run-id "r" :seq 1 :turn 2}}}]
           [{"op" 7} {:op 7}]
           [["op"] ["op"]]
           [nil nil]]]
    (is (= req (message/read-request json)) (pr-str json))))

(deftest a-key-that-is-not-keyword-text-stays-a-string
  (is (= {:ok {"a b" 1 "1" 2 "a/" 3 "/a" 4 "" 5 "a/b/c" 6 ":a" 7 "é" 8 "-1" 9 :a.b/c-d 10 :- 11}}
         (message/read-answer :call {"ok" {"a b" 1 "1" 2 "a/" 3 "/a" 4 "" 5 "a/b/c" 6 ":a" 7 "é" 8
                                           "-1" 9 "a.b/c-d" 10 "-" 11}}))))

(deftest answers-read-by-the-op-they-answer
  (testing "an app's own strings are never keywords"
    (is (= {:ok {:kind "x" :entries [{:kind "y"}]}}
           (message/read-answer :call {"ok" {"kind" "x" "entries" [{"kind" "y"}]}}))))
  (testing "a journal's are, where a journal has them"
    (is (= {:ok {:seq 1 :entries [{:kind :autonomous/call :outcome :invalid-args :tool "t"
                                   :error {:type :invalid-args :message "m"}
                                   :approval {:decision :approved :approver "ada"}}]}}
           (message/read-answer :journal
                                {"ok" {"seq" 1
                                       "entries" [{"kind" "autonomous/call" "outcome" "invalid-args" "tool" "t"
                                                   "error" {"type" "invalid-args" "message" "m"}
                                                   "approval" {"decision" "approved" "approver" "ada"}}]}}))))
  (is (= {:error {:type :shop/closed :message "closed" :data {:type "x"}}}
         (message/read-answer :call {"error" {"type" "shop/closed" "message" "closed" "data" {"type" "x"}}})))
  (is (= {:ok nil} (message/read-answer :call {"ok" nil}))))

(deftest what-is-not-an-answer-is-refused
  (doseq [json [nil 1 "ok" [] {} {"ok" 1 "error" {"type" "t" "message" "m"}} {"pending" 7} {"error" "no"}
                {"error" {"type" "t"}} {"answer" 1}]]
    (is (= :channel/bad-answer (get-in (message/read-answer :call json) [:error :type])) (pr-str json))))

(deftest frames-name-their-type-and-keep-their-content-as-data
  (is (= {:ws/type :response :id 1 :answer {"ok" {"a" 1}}}
         (message/read-frame {"ws/type" "response" "id" 1 "answer" {"ok" {"a" 1}}})))
  (is (= {:ws/type :hello :runtime/id "r" :runtime/kind :browser :token "t"}
         (message/read-frame {"ws/type" "hello" "runtime/id" "r" "runtime/kind" "browser" "token" "t"})))
  (doseq [json [nil [] {} {"ws/type" 1} {"type" "hello"} {"ws/type" "not a keyword"}]]
    (is (nil? (message/read-frame json)) (pr-str json))))

(def ^:private gen-name
  "Names the protocol carries as keywords: a leading dot and a colon, which
   Clojure tolerates in a keyword, are not among them."
  (gen/fmap (fn [[c cs]] (apply str c cs))
            (gen/tuple (gen/elements "aZ_*+!?$<>=-") (gen/vector (gen/elements "aZ_*+!?$<>=.-x") 0 4))))

(def ^:private gen-key
  (gen/one-of [(gen/fmap keyword gen-name) (gen/fmap (fn [[n s]] (keyword n s)) (gen/tuple gen-name gen-name))]))

(def ^:private gen-value
  (gen/recursive-gen (fn [inner] (gen/one-of [(gen/vector inner 0 3) (gen/map gen-key inner {:max-elements 3})]))
                     (gen/one-of [gen/small-integer gen/string gen/boolean (gen/return nil)])))

(def ^:private gen-answer
  (gen/one-of [(gen/fmap (fn [v] {:ok v}) gen-value)
               (gen/fmap (fn [s] {:pending s}) gen/string)
               (gen/fmap (fn [[t m d]] {:error {:type t :message m :data d}})
                         (gen/tuple gen-key gen/string gen-value))]))

(deftest what-is-written-reads-back
  (is (:pass? (tc/quick-check 200 (prop/for-all [a gen-answer]
                                    (= a (message/read-answer :call (message/write a)))))))
  (testing "and reading twice changes nothing"
    (is (:pass? (tc/quick-check 200 (prop/for-all [a gen-answer]
                                      (let [once (message/read-answer :call (message/write a))]
                                        (= once (message/read-answer :call once)))))))))

(deftest writing-is-total-over-what-json-cannot-hold
  (is (= {"k" "a/b" "s" ["x"]} (message/write {:k :a/b :s #{:x}})))
  (is (= ["NaN" "Infinity" "-Infinity" 1.5] (message/write [##NaN ##Inf ##-Inf 1.5])))
  (is (= {"re" "^a+$"} (message/write {:re #"^a+$"}))))

(deftest rpc-json-answers-json-whatever-it-is-given
  (registry/with-instance (registry/instance)
    (fn []
      (is (= {"pong" true "protocol" 1} (dissoc (get (rpc/rpc-json {"op" "ping"}) "ok") "version")))
      (doseq [[json type] [[nil "bad-request"] [[1] "bad-request"] ["x" "bad-request"] [{} "unknown-op"]
                           [{"op" "eval"} "unknown-op"] [{"op" "call"} "bad-request"]
                           [{"op" "call" "tool" "nope"} "unknown-tool"]]]
        (is (= type (get-in (rpc/rpc-json json) ["error" "type"])) (pr-str json))))))

(deftest a-regex-in-a-schema-crosses-as-its-pattern
  (let [described (affordance/->tool :shop/find {:description "Find" :input [:map [:sku [:re #"^[a-z]+$"]]]
                                                 :handler (fn [_ _] nil)})
        schema    (:json-schema (or (:ok described) described))]
    (is (= "^[a-z]+$" (get-in schema [:properties :sku :pattern])))
    (is (= schema (wire/read-edn (wire/print-edn schema))) "the manifest reads back as EDN")))

(deftest scope-names-are-the-scopes-again
  (is (= ["admin" "kit/danger" "read"] (scope/names #{:read :admin :kit/danger})))
  (is (= #{:read :kit/danger} (scope/normalize (scope/names #{:read :kit/danger})))))
