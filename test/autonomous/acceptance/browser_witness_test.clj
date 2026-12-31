(ns autonomous.acceptance.browser-witness-test
  "Pure host-port contract for the browser witness adapter. The hive-cljs
   implementation remains an injected host dependency, so these tests never
   start a browser or bind a runtime."
  (:require [clojure.test :refer [deftest is testing]]
            [autonomous.domain.answer :as answer]
            [autonomous.acceptance.browser-witness :as browser]))

(def run-id "run-1")
(def obligation :route-answered)
(def op {:op/id :op/save :step/id :step/save})

(defn- adapter-for [capture]
  (browser/adapter {:capture capture
                    :obligations #{obligation}}))

(defn- invoke [adapter checked]
  ((:adapter/observe adapter) op {:run/id run-id :step/checked checked}))

(deftest run-report-witness-links-to-autonomous-check-through-adapter
  (let [request {:request/method :post :request/origin "https://library.test"
                 :request/path "/api/groups" :request/status 201
                 :request/correlation 51}
        witness {:witness/check-id :check/save
                 :witness/source :browser
                 :witness/capture {:visited 1 :matching 1 :dropped 0}
                 :witness/request request
                 :witness/details {:console-errors []}}
        envelope (browser/report-capture run-id {obligation :check/save}
                                         {:run/steps [{:step/id :step/save
                                                       :step/witness witness}]})
        adapter (adapter-for (fn [_] envelope))
        result (invoke adapter #{obligation})
        observed (first (:ok result))]
    (is (= {:run/id run-id :available? true
            :witnesses {obligation witness}}
           envelope))
    (is (= obligation (:observed/obligation observed)))
    (is (= request (get-in observed [:observed/value :browser/request])))
    (is (= {:console-errors []}
           (get-in envelope [:witnesses obligation :witness/details])))))

(deftest missing-or-duplicated-report-check-id-is-not-an-absence-witness
  (let [witness (fn [check-id]
                  {:witness/check-id check-id
                   :witness/source :browser
                   :witness/capture {:visited 0 :matching 0 :dropped 0}})
        missing (browser/report-capture run-id {obligation :check/save}
                                        {:run/steps [{:step/witness
                                                      (witness :other/check)}]})
        duplicated (browser/report-capture run-id {obligation :check/save}
                                           {:run/steps [{:step/witness
                                                         (witness :check/save)}
                                                        {:step/witness
                                                         (witness :check/save)}]})]
    (is (:available? missing))
    (is (not (contains? (:witnesses missing) obligation)))
    (is (:available? duplicated))
    (is (not (contains? (:witnesses duplicated) obligation)))
    (is (empty? (:ok (invoke (adapter-for (fn [_] duplicated)) #{obligation}))))))

(deftest the-browser-observation-preserves-raw-request-identity
  (let [captured (atom nil)
        request {:request/method :post
                 :request/origin "https://library.test"
                 :request/path "/api/groups"
                 :request/status nil
                 :request/at 44
                 :request/correlation 17}
        adapter (adapter-for
                 (fn [context]
                   (reset! captured context)
                   {:run/id run-id
                    :available? true
                    :witnesses {obligation
                                {:witness/source :browser
                                 :witness/capture {:visited 1 :matching 1 :dropped 0}
                                 :witness/request request}}}))
        result (invoke adapter #{obligation})
        observed (first (:ok result))
        value (:observed/value observed)]
    (is (= {:run/id run-id :step/id :step/save :op/id :op/save} @captured))
    (is (= run-id (:observed/run observed)))
    (is (= :browser (:observed/source observed)))
    (is (= obligation (:observed/obligation observed)))
    (is (not (contains? value :expect/present)))
    (is (not (contains? value :expect/status)))
    (is (= 17 (:browser/correlation value)))
    (is (= request (:browser/request value)))))

(deftest a-precomputed-verdict-is-not-forwarded-as-the-observation
  (let [request {:request/status 201 :request/correlation 2}
        snapshot {:run/id run-id :available? true
                  :witnesses {obligation
                              {:witness/source :browser
                               :witness/observed :fail
                               :witness/capture {:visited 1 :matching 1 :dropped 0}
                               :witness/request request}}}
        adapter (adapter-for (fn [_] snapshot))
        observed (first (:ok (invoke adapter #{obligation})))]
    (is (= {:expect/present true
            :browser/capture {:visited 1 :matching 1 :dropped 0}
            :expect/status 201
            :browser/request request
            :browser/correlation 2
            :browser/at nil}
           (:observed/value observed)))
    (is (not (contains? (:observed/value observed) :browser/observed)))))

(deftest foreign-run-capture-is-refused
  (let [adapter (adapter-for (fn [_] {:run/id "other-run"
                                      :available? true
                                      :witnesses {}}))
        result (invoke adapter #{obligation})]
    (is (= :browser/foreign-run (get-in result [:error :type])))))

(deftest unavailable-or-incomplete-capture-produces-no-observation
  (testing "unavailable instrument remains incomplete, not observed absence"
    (let [adapter (adapter-for (fn [_] {:run/id run-id :available? false}))]
      (is (empty? (:ok (invoke adapter #{obligation}))))))
  (testing "a report without completed browser capture is not a witness"
    (let [adapter (adapter-for
                   (fn [_]
                     {:run/id run-id :available? true
                      :witnesses {obligation
                                  {:witness/source :browser
                                   :witness/observed :unavailable}}}))]
      (is (empty? (:ok (invoke adapter #{obligation}))))))
  (testing "a complete browser capture can establish absence"
    (let [adapter (adapter-for
                   (fn [_]
                     {:run/id run-id :available? true
                      :witnesses {obligation
                                  {:witness/source :browser
                                   :witness/capture {:visited 0 :matching 0 :dropped 0}}}}))
          observed (first (:ok (invoke adapter #{obligation})))]
      (is (= false (get-in observed [:observed/value :expect/present])))))
  (testing "overflowed capture cannot prove absence"
    (let [adapter (adapter-for
                   (fn [_]
                     {:run/id run-id :available? true
                      :witnesses {obligation
                                  {:witness/source :browser
                                   :witness/capture {:visited 10 :matching 0 :dropped 2}}}}))]
      (is (empty? (:ok (invoke adapter #{obligation})))))))

(deftest browser-network-cannot-answer-dom-or-persistence-checks-even-when-requested
  (let [record {:witness/source :browser
                :witness/capture {:visited 0 :matching 0 :dropped 0}}
        adapter (browser/adapter
                 {:capture (fn [_]
                             {:run/id run-id :available? true
                              :witnesses {obligation record
                                          :rendered record
                                          :persistence record}})
                  :obligations #{obligation :rendered :persistence}})
        result (invoke adapter #{obligation :rendered :persistence})]
    (is (= [obligation] (mapv :observed/obligation (:ok result))))))
