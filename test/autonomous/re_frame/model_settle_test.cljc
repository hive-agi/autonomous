(ns autonomous.re-frame.model-settle-test
  "The pure half of settling event tools and dry-run dispatch, on the JVM
   with no re-frame loaded."
  (:require [autonomous.re-frame.model :as model]
            [clojure.test :refer [deftest is testing]]))

(deftest a-settled-cascade-is-settled
  (is (= {:ok :settled} (model/settle-outcome :todo/add {:ok? true :root-epoch {:event [:todo/add "x"]}
                                                         :cascaded-epochs [{:event [:todo/saved]}]}))))

(deftest a-cascade-that-times-out-is-refused-without-payloads
  (let [a (model/settle-outcome :todo/add {:ok? false :reason :timeout :event [:todo/add "s3cr3t"]
                                           :captured-epochs [{:event [:todo/saved "s3cr3t"]}
                                                             {:event [:todo/synced "s3cr3t"]}]})]
    (is (= :re-frame/settle-timeout (get-in a [:error :type])))
    (is (= {:event-id :todo/add :events-seen 2} (get-in a [:error :data])))
    (is (re-find #":todo/add" (get-in a [:error :message])) "the message names the event id")
    (is (re-find #"2 cascaded events" (get-in a [:error :message])))
    (is (not (re-find #"s3cr3t" (pr-str a))) "never a payload"))
  (testing "re-frame's trace-off path captures no epochs: zero seen"
    (is (= 0 (get-in (model/settle-outcome :e {:ok? false :reason :timeout :captured-epochs []})
                     [:error :data :events-seen]))))
  (testing "any other failure is a refusal too"
    (is (= :re-frame/settle-failed (get-in (model/settle-outcome :e {:ok? false}) [:error :type])))
    (is (= :re-frame/settle-failed (get-in (model/settle-outcome :e nil) [:error :type])))))

(deftest settle-and-stub-fx-options-are-checked
  (doseq [ok [{} {:settle true} {:settle {:timeout-ms 50}} {:settle {:timeout-ms 50 :settle-window-ms 5}}
              {:stub-fx #{:http-xhrio}} {:async? true :stub-fx #{:x}}]]
    (is (nil? (model/event-spec-problem ok)) (pr-str ok)))
  (doseq [[bad why] [[{:settle false} #":settle is true or a map"]
                     [{:settle {:timeout-ms -1}} #"positive integer"]
                     [{:settle {:retries 3}} #":timeout-ms and :settle-window-ms"]
                     [{:stub-fx [:http-xhrio]} #"a set of fx ids"]
                     [{:stub-fx #{"http"}} #"a set of fx ids"]
                     [{:settle true :async? true} #"cannot be combined"]]]
    (is (re-find why (str (model/event-spec-problem bad))) (pr-str bad))))

(deftest the-capability-each-option-needs
  (is (nil? (model/missing-capability #{:settle :fx-overrides} {:settle true :stub-fx #{:x}})))
  (is (nil? (model/missing-capability #{} {})) "a spec that asks for nothing needs nothing")
  (is (= {:option :settle :capability :settle}
         (model/missing-capability #{:fx-overrides} {:settle true :stub-fx #{:x}})))
  (is (= {:option :stub-fx :capability :fx-overrides}
         (model/missing-capability #{:settle} {:settle true :stub-fx #{:x}})))
  (is (nil? (model/missing-capability #{} {:settle nil :stub-fx nil})) "nil asks for nothing"))

(deftest stubs-are-no-ops-for-either-generation
  (let [stubs (model/fx-stubs #{:http-xhrio :db})]
    (is (= #{:http-xhrio :db} (set (keys stubs))))
    (is (nil? ((:http-xhrio stubs) {:uri "x"})) "re-frame 1 passes the value")
    (is (nil? ((:db stubs) {} {:a 1})) "re-frame2 passes ctx and value"))
  (is (nil? (model/fx-stubs #{})))
  (is (nil? (model/fx-stubs nil)))
  (is (= (into model/probe-stubbed #{:http-xhrio}) (set (keys (model/probe-overrides #{:http-xhrio}))))
      "a probe stubs :db and the dispatch effects besides what it is asked to"))

(deftest a-probe-reports-ids-only
  (is (= {:event-id :todo/add :effects [:http-xhrio :dispatch-n :autonomous/journal :dispatch]
          :dispatched [:todo/synced :todo/saved] :db? true}
         (model/probe-report :todo/add (array-map :db {:secret "s3cr3t"}
                                                  :http-xhrio {:uri "/s3cr3t"}
                                                  :dispatch-n [[:todo/synced]]
                                                  :fx [[:autonomous/journal {:kind :k}]
                                                       [:dispatch [:todo/saved "s3cr3t"]]]))))
  (is (= {:event-id :e :effects [] :dispatched [] :db? false} (model/probe-report :e {}))))
