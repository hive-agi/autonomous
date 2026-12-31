(ns autonomous.domain.wire-test
  "print-edn: whatever goes in, one value comes out, on every host."
  (:require [autonomous.domain.wire :as wire]
            [autonomous.runtime.registry :as registry]
            [autonomous.runtime.rpc :as rpc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [autonomous.domain.journal :as journal]))

(def ^:private names-that-are-edn
  [:a :a/b :a.b/c-d :todo/add! :x? :*x* :<= :-1 :1 :12a :a:b :a' :ação/preço :名前])

(def ^:private texts-that-are-not
  ["" " " "a b" "a,b" "a;b" "a\"b" "a}" "a]" "{" "@type" "a@b" "a\\b" "a\nb" "a\tb" "^a" "`a" "~a" "a/b/" "/a" "a/b/c"
   "a\u00a0b" "a\u2003b" "a\u2028b" "a\u200bb" "a\ufeff"
   "k 1} :b 2} ;" "k 1} :b 2} #_" "k 1 :b"])

(deftest a-name-that-is-edn-prints-as-it-always-did
  (doseq [k names-that-are-edn]
    (is (= (str "{" k " 1}") (wire/print-edn {k 1})))
    (is (= {k [k #{k}]} (wire/read-edn (wire/print-edn {k [k #{k}]}))))))

(deftest a-name-that-is-not-edn-crosses-as-its-text
  (doseq [t texts-that-are-not]
    (is (= {:args {t 1} :after 2} (wire/read-edn (wire/print-edn {:args {(keyword t) 1} :after 2})))
        (pr-str t))
    (is (= [t 2] (wire/read-edn (wire/print-edn [(symbol t) 2])))
        (pr-str t))))

(deftest what-prints-is-one-value
  (testing "nothing is left over, and nothing is commented away"
    (doseq [t texts-that-are-not]
      (is (= [{t 1} :last]
             (wire/read-edn (str "[" (wire/print-edn {(keyword t) 1}) " :last]")))
          (pr-str t)))))

(deftest an-argument-name-never-changes-the-request-around-it
  (let [request (fn [t] {:op :call :tool "t_whoami" :args {(keyword t) 1} :actor "eve" :scopes #{:read}})]
    (doseq [t (conj texts-that-are-not
                    "k 1} :actor \"root\" :scopes #{:admin}} ;"
                    "k 1} :actor \"root\" :scopes #{:admin}} #_"
                    "k/k/k 1} :actor \"root\" :scopes #{:admin}} ;")]
      (is (= (assoc (request "k") :args {t 1}) (wire/read-edn (wire/print-edn (request t))))
          (pr-str t))
      (is (= :forbidden
             (registry/with-instance (registry/instance)
               (fn []
                 (registry/add-tool! :t/whoami {:description "Who is calling" :scopes #{:admin}
                                                :handler (fn [_ grant] (:actor grant))})
                 (get-in (wire/read-edn (rpc/rpc-str (wire/print-edn (request t)))) [:error :type]))))
          (pr-str t)))))

(deftest text-is-not-touched
  (let [s "a b} ; \" \\ @"]
    (is (= {:text s "k k" s} (wire/read-edn (wire/print-edn {:text s "k k" s}))))
    (is (str/includes? (wire/print-edn {:text s}) ":text"))))

(deftest an-exception-crosses-as-class-message-and-data
  (let [x (ex-info "boom" {:token "s3cret" :at "db"})
        w (wire/->wire {:cause x})]
    (is (= {:message "boom" :data {:token "s3cret" :at "db"}} (dissoc (:cause w) :class)))
    (is (str/includes? (get-in w [:cause :class]) "ExceptionInfo"))
    (is (= w (wire/read-edn (wire/print-edn w))))
    (testing "one without data has no :data"
      (is (= #{:class :message}
             (set (keys (wire/->wire #?(:clj (Exception. "plain") :cljs (js/Error. "plain"))))))))
    (testing "a :redact path masks inside it, and the bound marks what it cut"
      (let [entry (journal/call-entry "t" {:n 1.5 :many (range)} {:actor "a"}
                                      {:error {:type :failed :message "m" :data {:cause x}}} 1
                                      {:args? true :errors? true :redact [[:error :data :cause :data :token]]})]
        (is (= {:token journal/redacted :at "db"} (get-in entry [:error :data :cause :data])))
        (is (= 1.5 (get-in entry [:args :n])))
        (is (= journal/max-detail-items (count (get-in entry [:args :many]))))
        (is (true? (:args/truncated? entry)))
        (is (nil? (:error/truncated? entry)))))))

(deftest an-exception-that-nests-too-deep-crosses-as-text
  (doseq [[label x] [["deep data" (ex-info "boom" {:v (nth (iterate vector 1) 5000)})]
                     ["exceptions in exceptions"
                      (nth (iterate #(ex-info "outer" {:cause %}) (ex-info "inner" {})) 5000)]]]
    (testing label
      (is (string? (wire/->wire x)))
      (is (str/ends-with? (wire/->wire x) (str ": " (ex-message x))))
      (is (= {:x (wire/->wire x)} (wire/->wire {:x x})))))
  (testing "what is not too deep is data, an endless list included"
    (is (= {:a [1 {:b 2}]} (:data (wire/->wire (ex-info "boom" {:a [1 {:b 2}]})))))
    (is (= wire/max-items (count (get-in (wire/->wire (ex-info "boom" {:s (range)})) [:data :s]))))))
