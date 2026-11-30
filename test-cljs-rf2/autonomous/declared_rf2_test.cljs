(ns autonomous.declared-rf2-test
  "Tools declared at registration against REAL re-frame2: the app keeps
   plain re-frame.core, whose reg-event and reg-sub already take a
   metadata map, and autonomous.re-frame2/install-declared-tools! reads the
   :autonomous/tool key through rf/registrations."
  (:require [autonomous.core :as core]
            [autonomous.re-frame2 :as adapter]
            [cljs.test :refer [async deftest is testing use-fixtures]]
            [re-frame.core :as rf]
            [re-frame.substrate.plain-atom :as plain-atom]
            [re-frame.test-support :as ts]))

(use-fixtures :each (ts/make-reset-runtime-fixture {:adapter plain-atom/adapter
                                                    :ambient-frame nil
                                                    :async? true}))

(def ^:private agent {:actor "agent-1" :scopes [:read :write]})

(defn- call [tool args] (core/rpc (merge agent {:op :call :tool tool :args args})))

(defn- manifest [] (:tools (:ok (core/rpc {:op :manifest :scopes [:read :write]}))))

(defn- register-handlers! []
  (core/reset-registry!)
  (adapter/install-pillars!)
  (rf/reg-event :d/add
                {:autonomous/tool {:description "Add a todo" :input [:map [:text :string]]
                                   :event-args [:text] :frame :app/d :result-sub [:d/count]}}
                (fn [{:keys [db]} [_ text]] {:db (update db :todos (fnil conj []) text)}))
  (rf/reg-event :d/parent
                {:autonomous/tool {:description "Parent" :frame :app/d :settle true :event-args [:text]
                                   :result (fn [db _] (select-keys db [:parent :child]))}}
                (fn [{:keys [db]} [_ text]] {:db (assoc db :parent text) :fx [[:dispatch [:d/child text]]]}))
  (rf/reg-event :d/child (fn [{:keys [db]} [_ text]] {:db (assoc db :child (str text "/child"))}))
  (rf/reg-sub :d/count
              {:autonomous/tool {:description "How many todos" :frame :app/d}}
              (fn [db _] (count (:todos db))))
  (rf/reg-event :d/plain (fn [{:keys [db]} _] {:db db}))
  (rf/make-frame {:id :app/d}))

(deftest registration-metadata-becomes-a-tool
  (register-handlers!)
  (let [names (:ok (adapter/install-declared-tools!))]
    (is (= ["d_add" "d_count" "d_parent"] names) "the plain registration is not a tool"))
  (is (= {:ok 1} (call "d_add" {:text "milk"})))
  (is (= {:ok 1} (call "d_count" {})))
  (testing "installing again (hot reload) leaves one tool per declaration"
    (adapter/install-declared-tools!)
    (is (= ["d_add" "d_count" "d_parent"] (sort (map :name (manifest)))))))

(deftest a-bad-declaration-is-refused-as-reg-event-tool-refuses-it
  (register-handlers!)
  (rf/reg-event :d/bad {:autonomous/tool {:description "Bad" :frame "not-a-keyword"}}
                (fn [_ _] {}))
  (let [declared (adapter/install-declared-tools!)
        explicit (try (adapter/reg-event-tool :d/bad {:description "Bad" :frame "not-a-keyword"})
                      nil
                      (catch :default e e))]
    (is (= :invalid-tool (get-in declared [:error :type])))
    (is (= (ex-message explicit) (get-in declared [:error :message])))
    (is (empty? (manifest)) "nothing was installed")))

(deftest a-declared-settle-tool-answers-after-the-synchronous-cascade
  (async done
    (register-handlers!)
    (adapter/install-declared-tools!)
    (let [a        (call "d_parent" {:text "milk"})
          deadline (+ (js/Date.now) 2000)]
      (is (string? (:pending a)))
      ((fn poll []
         (let [r (core/rpc (merge agent {:op :poll :id (:pending a)}))]
           (if (and (contains? r :pending) (< (js/Date.now) deadline))
             (js/setTimeout poll 10)
             (do (is (= {:ok {:parent "milk" :child "milk/child"}} r))
                 (done)))))))))
