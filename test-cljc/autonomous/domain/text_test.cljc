(ns autonomous.domain.text-test
  "Text that leaves a runtime is whole characters, on every host."
  (:require [autonomous.domain.journal :as journal]
            [autonomous.domain.wire :as wire]
            [autonomous.ws.frame :as frame]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private pair "\ud83d\ude00")
(def ^:private high (subs pair 0 1))
(def ^:private low (subs pair 1))

(def ^:private texts
  "[text, the same in whole characters]"
  [["" ""] ["abc é€" "abc é€"] [pair pair] [(str pair pair) (str pair pair)]
   [high "\ufffd"] [low "\ufffd"] [(str low high) "\ufffd\ufffd"]
   [(str "a" high) "a\ufffd"] [(str high "a") "\ufffda"]
   [(str high pair) (str "\ufffd" pair)] [(str pair low "b") (str pair "\ufffdb")]])

(deftest edn-text-is-whole-characters
  (doseq [[text whole] texts]
    (is (= whole (wire/read-edn (wire/print-edn text))))
    (is (= {:a [whole #{whole}] whole 1} (wire/read-edn (wire/print-edn {:a [text #{text}] text 1})))))
  (testing "two keys that become one still read back"
    (is (= ["\ufffd"] (keys (wire/read-edn (wire/print-edn {high 1 low 2}))))))
  (testing "a name is text too"
    (is (= {"a\ufffd" 1} (wire/read-edn (wire/print-edn {(keyword (str "a" high)) 1}))))
    (is (= {(keyword pair) 1} (wire/read-edn (wire/print-edn {(keyword pair) 1}))))))

(deftest json-data-is-whole-characters
  (doseq [[text whole] texts]
    (is (= {"a" [whole] whole whole} (wire/->json-data {:a [text] text (symbol text)})))))

(deftest a-response-frame-is-whole-characters
  (doseq [[text whole] texts]
    (is (= {:ws/type :response :id 1 :answer whole}
           (wire/read-edn (frame/response-text {:ws/type :response :id 1 :answer text}))))))

(deftest the-journal-cuts-at-a-whole-character
  (let [kept (fn [text]
               (get-in (journal/call-entry "t" {:text text} {:actor "a"} {:ok 1} 1 {:args? true}) [:args :text]))
        room (fn [n] (str/join (repeat n "x")))
        n    journal/max-detail-chars]
    (is (= (str (room (dec n)) journal/cut-marker) (kept (str (room (dec n)) pair "more")))
        "a character that does not fit is left out")
    (is (= (str (room (- n 2)) pair journal/cut-marker) (kept (str (room (- n 2)) pair "more"))))
    (is (= (str (room n) journal/cut-marker) (kept (str (room n) pair))))
    (is (= (str (room (- n 2)) pair) (kept (str (room (- n 2)) pair))) "what fits is not cut")))
