(ns autonomous.domain.whole-test
  "Which values have a whole wire form, and which cuts say that they are cut."
  (:require [autonomous.domain.journal :as journal]
            [autonomous.domain.whole :as whole]
            [autonomous.domain.wire :as wire]
            [clojure.test :refer [deftest is testing]]))

(def ^:private half (subs "\ud83d\ude00" 0 1))

(defn- nested [n] (nth (iterate vector 1) n))

(deftest a-whole-value-has-no-problem
  (doseq [x [nil 1 1.5 "a" :a/b 'a true {} [] #{} {:a [1 {"b" #{1 2}}]} {1 :a 2 :b}
             #inst "2030-01-02" #uuid "00000000-0000-0000-0000-000000000001"
             "\ud83d\ude00" (vec (range wire/max-items)) (nested wire/max-depth)]]
    (is (nil? (whole/problem x)))))

(deftest a-problem-is-named-with-its-limit
  (doseq [[x want] [[(range (inc wire/max-items))              {:problem :too-many-items :limit wire/max-items}]
                    [[{:a (range)}]                            {:problem :too-many-items :limit wire/max-items}]
                    [(nested (inc wire/max-depth))             {:problem :too-deep :limit wire/max-depth}]
                    [{1 :a "1" :b}                             {:problem :same-text}]
                    [#{{1 :a} {"1" :a}}                        {:problem :same-text}]
                    [[(str "a" half)]                          {:problem :unwritable}]
                    [{(keyword half) 1}                        {:problem :unwritable}]
                    [{[1 2] 1}                                 {:problem :no-data}]
                    [{:a #"b"}                                 {:problem :no-data}]
                    [{:a inc}                                  {:problem :no-data}]]]
    (is (= want (whole/problem x)))
    (is (string? (whole/explain want)))))

#?(:cljs
   (deftest javascript-values-are-looked-into
     (is (nil? (whole/problem #js {:a #js [1 #js {:b "c"}]})))
     (is (= :too-many-items (:problem (whole/problem #js {:a (into-array (range (inc wire/max-items)))}))))
     (is (= :no-data (:problem (whole/problem #js {:a (js/Map.)}))))
     (is (= :no-data (:problem (whole/problem #js [(fn [] 1)]))))))

(deftest a-cut-list-is-shown-with-its-cut
  (let [n    wire/max-items
        long (range (inc n))]
    (is (= (conj (vec (range n)) journal/cut-marker) (journal/shown long)))
    (is (= {:a [(conj (vec (range n)) journal/cut-marker)]} (journal/shown {:a [long]})))
    (is (= (vec (range n)) (journal/shown (range n))) "a list that fits is as it is")
    (testing "a list cut before it reached the journal"
      (let [cut   (wire/->wire (wire/->wire {:rows long}))
            entry (journal/call-entry "t" {} {:actor "a"} {:ok cut} 1 {:answers? true})]
        (is (= n (count (:rows cut))))
        (is (= cut {:rows (vec (range n))}))
        (is (true? (:answer/truncated? entry)))))
    (is (nil? (:answer/truncated? (journal/call-entry "t" {} {:actor "a"} {:ok (vec (range n))} 1 {:answers? true}))))))
