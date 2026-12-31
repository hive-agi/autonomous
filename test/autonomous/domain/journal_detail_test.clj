(ns autonomous.domain.journal-detail-test
  "What a journal entry may keep of a call: every copy of a secret that a
   :redact path names is masked, and no shape of value passes the size bound."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.journal :as journal]
            [clojure.test :refer [deftest is testing]]))

(defn- refused-entries
  "The call entry and the settled entry that keep refusal `error` under CallDetail `detail`."
  [error detail]
  [(journal/call-entry "t" {} {:actor "a"} {:error error} 1 detail)
   (journal/settled-entry "p1" {:error error} detail)])

(deftest a-redact-path-reaches-every-copy-of-the-secret-it-names
  (testing "an exception kept as data is its class, message and data, so a path masks inside it"
    (let [error (:error (answer/refusal :t/failed "no" {:cause (ex-info "boom" {:token "s3cret" :at "db"})}))]
      (doseq [e (refused-entries error {:errors? true :redact [[:error :data :cause :data :token]]})]
        (is (= "boom" (get-in e [:error :data :cause :message])))
        (is (string? (get-in e [:error :data :cause :class])))
        (is (= {:token journal/redacted :at "db"} (get-in e [:error :data :cause :data])))
        (is (not (re-find #"s3cret" (pr-str e)))))))
  (testing "keys are compared by name: a keyword path masks a string, symbol or qualified key"
    (doseq [k ["token" :token 'token :user/token]]
      (doseq [e (refused-entries {:type :t/failed :message "no" :data {k "s3cret" "user" "u"}}
                                 {:errors? true :redact [[:error :data :token]]})]
        (is (not (re-find #"s3cret" (pr-str e))) (pr-str k))
        (is (= "u" (get-in e [:error :data "user"])))))
    (is (= {:a/token journal/redacted :b/token 1 :token 2}
           (journal/redact-paths {:a/token 0 :b/token 1 :token 2} [[:a/token]]))
        "a qualified step names one key only")
    (is (= {"1" journal/redacted} (journal/redact-paths {"1" "s"} [[1]]))
        "a number key is a string in wire form"))
  (testing "an args path masks the args where a refusal or an answer echoes them"
    (let [detail {:args? true :answers? true :errors? true :redact [[:password] [:card :pan]]}
          args   {:password "s3cret" :card {:pan "s3cret" :name "n"} :user "u"}
          masked {:password journal/redacted :card {:pan journal/redacted :name "n"} :user "u"}]
      (doseq [k [:input :args "input"]
              e (refused-entries {:type :t/failed :message "no" :data {k args :before {:user "x"}}} detail)]
        (is (= masked (get-in e [:error :data k])))
        (is (= {:user "x"} (get-in e [:error :data :before]))))
      (doseq [e [(journal/call-entry "t" args {:actor "a"} {:ok {:input args}} 1 detail)
                 (journal/settled-entry "p1" {:ok {:input args}} detail)]]
        (is (= masked (get-in e [:answer :input])))
        (is (not (re-find #"s3cret" (pr-str e))))))))

(deftest no-shape-of-value-passes-the-size-bound
  (let [long-text (apply str (repeat 50000 "k"))
        shapes    {:string-key   {long-text 1}
                   :keyword-key  {(keyword long-text) 1}
                   :keyword      {:a (keyword long-text)}
                   :entries      (into {} (map (fn [i] [i i])) (range 100000))
                   :vectors      (vec (repeat 60 (vec (range 9999))))
                   :strings      (vec (repeat 9000 (apply str (repeat 900 "x"))))
                   :nested-maps  (vec (repeat 3000 {:a {:b {:c [1 2 3]}}}))
                   :big-number   {:n (bigint (apply str (repeat 5000 "9")))}
                   :endless      {:s (range)}
                   :deep         (nth (iterate vector 1) 1000)}]
    (doseq [[shape v] shapes
            [e k flag] [[(journal/call-entry "t" {:v v} {:actor "a"} {:ok 1} 1 {:args? true}) :args :args/truncated?]
                        [(journal/call-entry "t" {} {:actor "a"} {:ok v} 1 {:answers? true}) :answer :answer/truncated?]
                        [(journal/settled-entry "p" {:error {:type :x :message "m" :data v}} {:errors? true})
                         :error :error/truncated?]]]
      (testing (str shape " in " k)
        (is (true? (get e flag)))
        (is (> 200000 (count (pr-str (get e k)))))))
    (testing "what fits is kept whole and unmarked"
      (let [v {:rows (vec (range 9000)) "k" {:a #{1 2} :b nil :c false}}
            e (journal/call-entry "t" v {:actor "a"} {:ok v} 1 {:args? true :answers? true})]
        (is (= v (:args e) (:answer e)))
        (is (not-any? #(contains? e %) [:args/truncated? :answer/truncated?]))))))
