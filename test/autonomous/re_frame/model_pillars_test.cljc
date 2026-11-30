(ns autonomous.re-frame.model-pillars-test
  "The pure half of the :autonomous/journal effect and the :autonomous/actor
   coeffect, on the JVM with no re-frame loaded."
  (:require [autonomous.re-frame.model :as model]
            [clojure.test :refer [deftest is testing]]))

(deftest a-journal-effect-is-a-map-with-a-keyword-kind
  (testing "a map with a keyword :kind is the entry itself"
    (is (= {:ok {:kind :todo/added :id 7}} (model/journal-effect {:kind :todo/added :id 7})))
    (is (= {:ok {:kind :x}} (model/journal-effect {:kind :x}))))
  (testing "anything else is refused, and the refusal says why"
    (doseq [[bad why] [[nil #"got nil"]
                       [{:id 7} #"a map without :kind"]
                       [{:kind "todo/added"} #":kind is not a keyword"]
                       ["milk" #"a string"]
                       [:todo/added #"a keyword"]
                       [7 #"a number"]]]
      (let [a (model/journal-effect bad)]
        (is (= :re-frame/invalid-journal-entry (get-in a [:error :type])) (pr-str bad))
        (is (re-find why (get-in a [:error :message])) (pr-str bad)))))
  (testing "a refusal never repeats the value, which may hold what the human typed"
    (let [a (model/journal-effect {:kind "s3cr3t" :text "s3cr3t"})]
      (is (not (re-find #"s3cr3t" (pr-str a)))))))

(deftest a-sequential-journal-effect-journals-each-entry
  (is (= [{:ok {:kind :a}} {:ok {:kind :b}}]
         (model/journal-effects [{:kind :a} {:kind :b}])))
  (is (= [{:ok {:kind :a}}] (model/journal-effects '({:kind :a}))))
  (is (= [{:ok {:kind :a}}] (model/journal-effects {:kind :a})) "one map is one entry")
  (testing "a bad element is refused on its own; the good ones still stand"
    (let [[a b] (model/journal-effects [{:kind :a} {:no :kind}])]
      (is (= {:ok {:kind :a}} a))
      (is (= :re-frame/invalid-journal-entry (get-in b [:error :type])))))
  (is (= [] (model/journal-effects [])) "an empty sequence journals nothing"))

(deftest the-actor-of-an-event-rides-its-metadata
  (is (= "agent-1" (model/actor-of (model/with-actor [:todo/add "x"] "agent-1"))))
  (is (nil? (model/actor-of [:todo/add "x"])) "an event the app dispatched has no actor")
  (is (nil? (model/actor-of (model/with-actor [:todo/add] nil))))
  (is (= "agent-1" (model/actor-of (model/tag-event [:todo/add] {:actor "agent-1"})))
      "tag-event and with-actor agree")
  (is (= [:todo/add "x"] (model/with-actor [:todo/add "x"] "agent-1"))
      "the actor changes the event's metadata, never its value"))
