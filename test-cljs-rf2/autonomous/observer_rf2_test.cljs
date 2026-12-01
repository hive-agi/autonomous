(ns autonomous.observer-rf2-test
  "observe-events! against REAL re-frame2: the interceptor
   :autonomous.re-frame/journal, named in a frame's :interceptors,
   journals an agent's event and the event it dispatches as the agent's,
   and the app's own events as the app's."
  (:require [autonomous.core :as core]
            [autonomous.re-frame2 :as adapter]
            [autonomous.runtime.registry :as registry]
            [cljs.test :refer [deftest is testing use-fixtures]]
            [re-frame.core :as rf]
            [re-frame.substrate.plain-atom :as plain-atom]
            [re-frame.test-support :as ts]))

(use-fixtures :each (ts/make-reset-runtime-fixture {:adapter plain-atom/adapter
                                                    :ambient-frame nil}))

(defn- register! [opts]
  ;; the fixture clears the registrar, so each test registers again
  (adapter/install-pillars!)
  (is (= :autonomous.re-frame/journal (adapter/observe-events! opts)))
  (rf/reg-event :o/parent (fn [_ [_ text]] {:fx [[:dispatch [:o/child text]]]}))
  (rf/reg-event :o/child (fn [{:keys [db]} [_ text]] {:db (assoc db :o/child text)}))
  ;; the one line an app adds to its frame
  (rf/make-frame {:id :app/o :interceptors [:autonomous.re-frame/journal]})
  (rf/make-frame {:id :app/quiet}))

(def ^:private agent {:actor "agent-1" :scopes [:read :write]})

(defn- in-runtime [opts f]
  (register! opts)
  (registry/with-instance (registry/make-runtime) f))

(defn- entries [id]
  (filter #(and (= :re-frame/event (:kind %)) (= id (:event-id %)))
          (:entries (:ok (core/rpc {:op :journal :since 0})))))

(defn- tool! [frame]
  (adapter/reg-event-tool :o/parent {:tool-id (keyword "o" (str "parent-" (name frame)))
                                     :description "Start a cascade" :frame frame
                                     :input [:map [:text :string]]
                                     :args->event (fn [{:keys [text]}] [:o/parent text])}))

(deftest a-frame-naming-the-interceptor-journals-the-agents-cascade
  (in-runtime
   {:payloads? true}
   (fn []
     (tool! :app/o)
     (is (contains? (core/rpc (merge agent {:op :call :tool "o_parent-o" :args {:text "hi"}})) :ok))
     (is (= "hi" (:o/child (rf/app-db-value :app/o))) "the child ran in the same drain")
     (let [[p] (entries :o/parent)
           [c] (entries :o/child)]
       (is (= {:origin :agent :actor "agent-1" :payload ["hi"]} (select-keys p [:origin :actor :payload])))
       (is (= {:origin :agent :actor "agent-1"} (select-keys c [:origin :actor]))
           "the child the agent's event dispatched is the agent's")
       (is (some? (:trace-id p)))
       (is (= (:trace-id p) (:trace-id c)) "one correlation for the whole cascade")))))

(deftest the-apps-own-events-are-the-apps
  (in-runtime
   {}
   (fn []
     (rf/dispatch-sync [:o/parent "human"] {:frame :app/o})
     (is (= [{:origin :app}] (map #(select-keys % [:origin :actor :trace-id :payload]) (entries :o/parent))))
     (is (= [{:origin :app}] (map #(select-keys % [:origin :actor :trace-id]) (entries :o/child)))))))

(deftest ignore-and-a-frame-that-does-not-name-it
  (in-runtime
   {:ignore #{:o/parent}}
   (fn []
     (rf/dispatch-sync [:o/parent "x"] {:frame :app/o})
     (is (empty? (entries :o/parent)) "an ignored event is not journaled")
     (is (= 1 (count (entries :o/child))))
     (rf/dispatch-sync [:o/parent "y"] {:frame :app/quiet})
     (is (= 1 (count (entries :o/child))) "a frame without the reference journals nothing"))))

(deftest observing-twice-journals-each-event-once
  (in-runtime
   {}
   (fn []
     (adapter/observe-events! {:payloads? true})
     (rf/dispatch-sync [:o/child "once"] {:frame :app/o})
     (testing "the second registration replaced the first"
       (is (= 1 (count (entries :o/child))))
       (is (= ["once"] (:payload (first (entries :o/child)))))))))
