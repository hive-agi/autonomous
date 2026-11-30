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

(deftest a-child-event-carries-the-actor-and-the-cause-of-its-parent
  (let [child (model/tag-origin [:todo/saved 1] "agent-1" :todo/add)]
    (is (= [:todo/saved 1] child) "only the metadata changes")
    (is (= {:autonomous/actor "agent-1" :autonomous/cause :todo/add} (meta child))))
  (testing "the app's own event adds the cause and no actor"
    (is (= {:autonomous/cause :todo/add} (meta (model/tag-origin [:x] nil :todo/add)))))
  (testing "an actor or a cause the child already carries is never overwritten"
    (let [mine (with-meta [:x] {:autonomous/actor "agent-2" :autonomous/cause :other})]
      (is (= {:autonomous/actor "agent-2" :autonomous/cause :other}
             (meta (model/tag-origin mine "agent-1" :todo/add))))))
  (testing "other metadata survives, the trace context of autonomous.re-frame.trace included"
    (let [ctx    {:trace-id "t" :span-id "s"}
          both   (model/tag-origin (model/tag-cause [:x] ctx "agent-1") "agent-1" :todo/add)
          other  (model/tag-cause (model/tag-origin [:x] "agent-1" :todo/add) ctx "agent-1")]
      (is (= {:autonomous/trace ctx :autonomous/actor "agent-1" :autonomous/cause :todo/add}
             (meta both)))
      (is (= (meta both) (meta other))
          "either order gives the same child: one actor, the trace context and the cause")))
  (testing "applied to every dispatch an effects map asks for"
    (let [fx     (model/map-dispatches
                  {:dispatch       [:a]
                   :dispatch-later [{:ms 5 :dispatch [:d]}]
                   :fx             [[:dispatch [:b]] [:dispatch-later {:ms 5 :dispatch [:c]}]]}
                  #(model/tag-origin % "agent-1" :p))
          causes (map (comp :autonomous/cause meta)
                      [(:dispatch fx) (get-in fx [:dispatch-later 0 :dispatch])
                       (get-in fx [:fx 0 1]) (get-in fx [:fx 1 1 :dispatch])])]
      (is (= "agent-1" (:autonomous/actor (meta (:dispatch fx)))))
      (is (= [:p :p :p :p] causes)
          ":dispatch-later is re-frame 1's {:ms :dispatch} shape"))))

(deftest the-journal-entry-names-the-cause
  (is (= {:kind :re-frame/event :event-id :todo/saved :origin :agent :actor "agent-1" :cause :todo/add}
         (model/event-entry [:todo/saved 1] {:autonomous/actor "agent-1" :autonomous/cause :todo/add} false)))
  (is (= {:kind :re-frame/event :event-id :todo/saved :origin :app :cause :todo/add}
         (model/event-entry [:todo/saved 1] {:autonomous/cause :todo/add} false))
      "a child of the app's own event is the app's")
  (is (= {:kind :re-frame/event :event-id :todo/add :origin :app}
         (model/event-entry [:todo/add "x"] nil false))
      "a root event has no :cause"))

(deftest one-journal-entry-shape-for-both-generations
  (is (= (model/event-entry [:e 1] {:autonomous/actor "a" :autonomous/cause :p} true)
         (model/journal-entry [:e 1] {:actor "a" :cause :p} true)))
  (is (= {:kind :re-frame/event :event-id :e :origin :agent :actor "a" :trace-id "d1"}
         (model/journal-entry [:e 1] (model/trace-id-provenance (model/agent-trace-id "a" "d1")) false))
      "re-frame2: the actor and the correlation ride the envelope's :trace-id")
  (is (= {:kind :re-frame/event :event-id :e :origin :app :trace-id "app-trace"}
         (model/journal-entry [:e] (model/trace-id-provenance "app-trace") false))
      "a trace id the app chose itself names no actor")
  (is (= {} (model/trace-id-provenance nil)))
  (is (= {} (model/trace-id-provenance 42))))
