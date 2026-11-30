(ns autonomous.settle-rf2-test
  "Event tools with :settle and :stub-fx, and the :re-frame/probe refusal,
   against REAL re-frame2: :settle is satisfied by dispatch-sync, which
   drains the synchronous cascade; :stub-fx rides the envelope's
   :fx-overrides; the probe is refused, since re-frame2 cannot stub :db."
  (:require [autonomous.core :as core]
            [autonomous.re-frame2 :as adapter]
            [autonomous.runtime.registry :as registry]
            [cljs.test :refer [async deftest is use-fixtures]]
            [re-frame.core :as rf]
            [re-frame.substrate.plain-atom :as plain-atom]
            [re-frame.test-support :as ts]))

(use-fixtures :each (ts/make-reset-runtime-fixture {:adapter plain-atom/adapter
                                                    :ambient-frame nil
                                                    :async? true}))

(def ^:private net-calls (atom 0))

(defn- register-handlers! []
  (reset! net-calls 0)
  (adapter/install-pillars!)
  (rf/reg-fx :s/net (fn [_ctx _v] (swap! net-calls inc)))
  (rf/reg-event :s/parent (fn [{:keys [db]} [_ text]]
                            {:db (assoc db :parent text)
                             :fx [[:dispatch [:s/child text]]]}))
  (rf/reg-event :s/child (fn [{:keys [db]} [_ text]] {:db (assoc db :child (str text "/child"))}))
  (rf/reg-event :s/fetch (fn [{:keys [db]} _]
                           {:db (update db :fetches (fnil inc 0))
                            :fx [[:s/net {:uri "/api"}]]}))
  (rf/make-frame {:id :app/s}))

(def ^:private agent {:actor "agent-1" :scopes [:read :write]})

(defn- call [tool args] (core/rpc (merge agent {:op :call :tool tool :args args})))

(defn- await-settled [id k]
  (let [deadline (+ (js/Date.now) 2000)]
    ((fn poll []
       (let [a (core/rpc (merge agent {:op :poll :id id}))]
         (if (and (contains? a :pending) (< (js/Date.now) deadline))
           (js/setTimeout poll 10)
           (k a)))))))

(deftest settle-is-satisfied-by-dispatch-sync
  (async done
    (register-handlers!)
    ;; The default runtime, not registry/with-instance: the call settles on
    ;; a later tick, after a dynamic binding would have been unwound.
    (core/reset-registry!)
    (adapter/reg-event-tool :s/parent {:tool-id :s/parent :description "Parent" :frame :app/s :settle true
                                       :input [:map [:text :string]]
                                       :args->event (fn [{:keys [text]}] [:s/parent text])
                                       :result (fn [db _] (select-keys db [:parent :child]))})
    (let [a (call "s_parent" {:text "milk"})]
      (is (string? (:pending a)) "the thenable parks the call")
      (await-settled (:pending a)
                     (fn [settled]
                       (is (= {:ok {:parent "milk" :child "milk/child"}} settled)
                           "the child ran within the same drain")
                       (done))))))

(deftest stub-fx-rides-the-envelope-fx-overrides
  (register-handlers!)
  (registry/with-instance (registry/make-runtime)
    (fn []
      (adapter/reg-event-tool :s/fetch {:tool-id :s/fetch :description "Fetch" :frame :app/s
                                        :stub-fx #{:s/net} :result-path [:fetches]})
      (is (= {:ok 1} (call "s_fetch" {})))
      (is (zero? @net-calls) "the stubbed effect did not run")
      (rf/dispatch-sync [:s/fetch] {:frame :app/s})
      (is (= 1 @net-calls) "the app's own dispatch runs it"))))

(deftest the-probe-is-refused-on-re-frame2
  (register-handlers!)
  (let [r (adapter/probe [:s/parent "x"] #{} agent)]
    (is (= :re-frame/unsupported (get-in r [:error :type])))
    (is (re-find #"autonomous.re-frame2" (get-in r [:error :message])) "it names the adapter")
    (is (re-find #"re-frame/probe" (get-in r [:error :message])) "and the option")
    (is (nil? (:parent (rf/app-db-value :app/s))) "nothing was dispatched")))
