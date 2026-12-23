(ns autonomous.start-rf2-test
  "autonomous.re-frame2/start! against REAL re-frame2: one call, one frame
   named once."
  (:require [autonomous.core :as core]
            [autonomous.re-frame2 :as adapter]
            [cljs.test :refer [deftest is testing use-fixtures]]
            [re-frame.core :as rf]
            [re-frame.substrate.plain-atom :as plain-atom]
            [re-frame.test-support :as ts]))

(use-fixtures :each (ts/make-reset-runtime-fixture {:adapter plain-atom/adapter
                                                    :ambient-frame nil}))

(def ^:private agent {:actor "agent-1" :scopes [:read :write]})

(defn- rpc [req] (core/rpc (merge agent req)))

(defn- register-handlers! []
  (core/reset-registry!)
  (adapter/install-pillars!)
  (rf/reg-event :s/add (fn [{:keys [db]} [_ text]] {:db (update db :todos (fnil conj []) text)}))
  (rf/reg-sub :s/all (fn [db _] (:todos db))))

(def ^:private todo
  {:app   {:name "todo" :description "A todo list"}
   :frame :app/s
   :tools {:events {:s/add {:description "Add a todo" :input [:map [:text :string]]
                            :event-args [:text] :result-sub [:s/all]}}
           :subs   {:s/all {:description "Every todo"}}}
   :db    {:paths [[:todos]]}})

(deftest one-call-then-the-frame
  (register-handlers!)
  (is (= {:tools ["s_add" "s_all"] :bridge nil} (adapter/start! todo)))
  (rf/make-frame {:id :app/s :interceptors [adapter/journal-interceptor-id]})
  (is (= {:ok ["milk"]} (rpc {:op :call :tool "s_add" :args {:text "milk"}})))
  (is (= {:ok ["milk"]} (rpc {:op :call :tool "s_all" :args {}})))
  (is (re-find #"milk" (pr-str (rpc {:op :read :uri "re-frame://app-db"}))) "the frame's app-db")
  (testing "the frame's events are journaled with their origin"
    (rf/dispatch-sync [:s/add "eggs"] {:frame :app/s})
    (let [origins (set (map :origin (:entries (:ok (rpc {:op :journal})))))]
      (is (contains? origins :app))
      (is (contains? origins :agent)))))

(deftest what-this-adapter-lacks-is-refused
  (register-handlers!)
  (doseq [option [:trace :dev?]]
    (let [e (try (adapter/start! (assoc todo option true)) nil (catch :default e e))]
      (is (= :re-frame/unsupported (:autonomous/error (ex-data e))))
      (is (re-find (re-pattern (str option)) (ex-message e)))))
  (is (empty? (:tools (:ok (rpc {:op :manifest})))))
  (is (:tools (adapter/start! (assoc todo :trace false :dev? false))) "off is no request"))
