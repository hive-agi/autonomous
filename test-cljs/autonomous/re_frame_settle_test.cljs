(ns autonomous.re-frame-settle-test
  "Event tools that answer after the cascade settles, :stub-fx, and the
   :re-frame/probe dry run on re-frame 1, driven through autonomous.core/rpc
   as a bridge drives them."
  (:require [autonomous.core :as a]
            [autonomous.re-frame :as arf]
            [autonomous.re-frame.kernel :as kernel]
            [cljs.test :refer [async deftest is testing use-fixtures]]
            [re-frame.core :as rf]
            [re-frame.db :as rf-db]))

(def ^:private net-calls (atom 0))

(rf/reg-fx :rf-settle/net (fn [_] (swap! net-calls inc)))

(rf/reg-event-fx :rf-settle/parent
  (fn [{:keys [db]} [_ text]]
    {:db (assoc db :rf-settle/parent text)
     :fx [[:dispatch [:rf-settle/child text]]]}))

(rf/reg-event-db :rf-settle/child
  (fn [db [_ text]] (assoc db :rf-settle/child (str text "/child"))))

(rf/reg-event-db :rf-settle/quiet
  (fn [db _] (assoc db :rf-settle/quiet true)))

(rf/reg-event-fx :rf-settle/fetch
  (fn [{:keys [db]} _]
    {:db (update db :rf-settle/fetches (fnil inc 0))
     :fx [[:rf-settle/net {:uri "/api"}]]}))

(rf/reg-event-fx :rf-settle/probe-me
  (fn [{:keys [db]} [_ n]]
    {:db (assoc db :rf-settle/probed n)
     :fx [[:rf-settle/net {:uri "/api"}]
          [:autonomous/journal {:kind :rf-settle/probed}]
          [:dispatch [:rf-settle/child "probe"]]]}))

(defn- fresh! []
  (a/reset-registry!)
  (reset! net-calls 0)
  (arf/install-dev-tools!)
  (arf/reg-event-tool :rf-settle/parent
                      {:tool-id :settle/parent :description "Parent" :settle true
                       :input [:map [:text :string]]
                       :args->event (fn [{:keys [text]}] [:rf-settle/parent text])
                       :result (fn [db _] (select-keys db [:rf-settle/parent :rf-settle/child]))})
  (arf/reg-event-tool :rf-settle/quiet
                      {:tool-id :settle/timeout :description "Times out"
                       :settle {:timeout-ms 20 :settle-window-ms 400}
                       :result-path [:rf-settle/quiet]})
  (arf/reg-event-tool :rf-settle/fetch
                      {:tool-id :settle/fetch :description "Fetch, stubbed" :stub-fx #{:rf-settle/net}
                       :result-path [:rf-settle/fetches]}))

(use-fixtures :each {:before fresh!})

(def agent {:actor "agent-1" :scopes [:read :write]})

(def admin {:actor "dev" :scopes [:admin]})

(defn- call [grant tool args] (a/rpc (merge grant {:op :call :tool tool :args args})))

(defn- await-settled
  "Poll parked call `id` as `agent`, the caller that started it, every few
   ms until it is no longer pending (or 2 s pass) and hand its answer to `k`."
  [id k]
  (let [deadline (+ (js/Date.now) 2000)]
    ((fn poll []
       (let [a (a/rpc (merge agent {:op :poll :id id}))]
         (if (and (contains? a :pending) (< (js/Date.now) deadline))
           (js/setTimeout poll 10)
           (k a)))))))

(deftest a-settle-tool-answers-pending-then-the-result-after-the-child-ran
  (async done
    (let [a (call agent "settle_parent" {:text "milk"})]
      (is (string? (:pending a)) "the call is parked while the cascade runs")
      (await-settled (:pending a)
                     (fn [settled]
                       (is (= {:ok {:rf-settle/parent "milk" :rf-settle/child "milk/child"}} settled)
                           "the result is read after the child event changed app-db")
                       (done))))))

(deftest a-cascade-that-does-not-settle-in-time-is-refused
  (async done
    (let [a (call agent "settle_timeout" {})]
      (is (string? (:pending a)))
      (await-settled (:pending a)
                     (fn [settled]
                       (is (= :re-frame/settle-timeout (get-in settled [:error :type])))
                       (is (re-find #"rf-settle/quiet" (str (get-in settled [:error :data :event-id])))
                           "the refusal names the event")
                       (is (number? (get-in settled [:error :data :events-seen])))
                       (done))))))

(deftest a-stub-fx-tool-does-not-run-the-stubbed-effect
  (is (= {:ok 1} (call agent "settle_fetch" {})) "the event itself ran")
  (is (zero? @net-calls) "its :rf-settle/net effect was a no-op")
  (rf/dispatch-sync [:rf-settle/fetch])
  (is (= 1 @net-calls) "a human's dispatch of the same event runs it"))

(deftest settle-with-async-is-refused-at-registration
  (let [e (try (arf/reg-event-tool :rf-settle/quiet {:tool-id :settle/bad :description "Bad"
                                                     :settle true :async? true})
               nil
               (catch :default e e))]
    (is (= :invalid-tool (:autonomous/error (ex-data e))))
    (is (re-find #"cannot be combined" (ex-message e))))
  (is (= :invalid-tool (get-in (kernel/option-refusal arf/host {:settle {:timeout-ms "soon"}})
                               [:error :type]))))

(deftest a-host-without-the-capability-refuses-the-option
  (let [bare (assoc arf/host :capabilities #{} :adapter :test/bare)]
    (doseq [[spec option] [[{:settle true} :settle] [{:stub-fx #{:x}} :stub-fx]]]
      (let [r (kernel/option-refusal bare spec)]
        (is (= :re-frame/unsupported (get-in r [:error :type])) (pr-str spec))
        (is (= option (keyword (get-in r [:error :data :option]))))
        (is (re-find #"test/bare" (get-in r [:error :message])) "the refusal names the adapter")))
    (is (nil? (kernel/option-refusal arf/host {:settle true :stub-fx #{:x}}))
        "re-frame 1 has both")))

(deftest the-probe-leaves-app-db-identical-and-names-the-effects
  (rf/dispatch-sync [:todo/init])
  (let [before @rf-db/app-db
        a      (call admin "re-frame_probe" {:event "[:rf-settle/probe-me 7]" :stub-fx "[:rf-settle/net]"})]
    (is (identical? before @rf-db/app-db) "app-db is untouched")
    (is (zero? @net-calls) "the stubbed effect did not run")
    (is (nil? (:rf-settle/child @rf-db/app-db)) "the event it asked to dispatch did not run")
    (is (= {:event-id   :rf-settle/probe-me
            :effects    [:rf-settle/net :autonomous/journal :dispatch]
            :dispatched [:rf-settle/child]
            :db?        true}
           (-> (:ok a) (update :event-id keyword)
               (update :effects #(mapv keyword %))
               (update :dispatched #(mapv keyword %)))))
    (testing "the probe is :admin only and refuses an unknown event"
      (is (= :forbidden (get-in (call agent "re-frame_probe" {:event "[:rf-settle/probe-me 1]"}) [:error :type])))
      (is (= :unregistered-handler (get-in (call admin "re-frame_probe" {:event "[:nope]"}) [:error :type]))))))
