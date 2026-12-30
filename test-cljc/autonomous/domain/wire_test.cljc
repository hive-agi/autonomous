(ns autonomous.domain.wire-test
  "print-edn: whatever goes in, one value comes out, on every host."
  (:require [autonomous.domain.wire :as wire]
            [autonomous.runtime.registry :as registry]
            [autonomous.runtime.rpc :as rpc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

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
