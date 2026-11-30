(ns autonomous.pillars-rf2-test
  "The :autonomous/journal effect and the :autonomous/actor coeffect against
   REAL re-frame2: one journal handler written in the kernel, registered
   through re-frame2's binary reg-fx; the actor supplied per dispatch
   through the envelope's :rf.cofx and asked for with :rf.cofx/requires."
  (:require [autonomous.core :as core]
            [autonomous.re-frame2 :as adapter]
            [autonomous.runtime.registry :as registry]
            [cljs.test :refer [deftest is testing use-fixtures]]
            [re-frame.core :as rf]
            [re-frame.substrate.plain-atom :as plain-atom]
            [re-frame.test-support :as ts]))

(use-fixtures :each (ts/make-reset-runtime-fixture {:adapter plain-atom/adapter
                                                    :ambient-frame nil}))

(def ^:private seen (atom []))

(defn- register-handlers! []
  (reset! seen [])
  (adapter/install-pillars!)
  (rf/reg-event :p/note (fn [_ [_ id]] {:fx [[:autonomous/journal {:kind :p/noted :id id}]]}))
  (rf/reg-event :p/many (fn [_ _] {:fx [[:autonomous/journal [{:kind :p/first} {:kind :p/second}]]]}))
  (rf/reg-event :p/bad (fn [_ _] {:fx [[:autonomous/journal {:text "no kind"}]
                                       [:autonomous/journal {:kind :p/after-bad}]]}))
  (rf/reg-event :p/who
                {:rf.cofx/requires [:autonomous/actor]}
                (fn [cofx [_ text]]
                  (swap! seen conj [text (:autonomous/actor cofx)])
                  {:fx [[:dispatch [:p/child text]]]}))
  (rf/reg-event :p/child
                {:rf.cofx/requires [:autonomous/actor]}
                (fn [cofx [_ text]]
                  (swap! seen conj [(str text "/child") (:autonomous/actor cofx)])
                  {}))
  (rf/make-frame {:id :app/a}))

(def ^:private agent {:actor "agent-1" :scopes [:read :write]})

(defn- in-runtime [f]
  (register-handlers!)
  (registry/with-instance (registry/make-runtime) f))

(defn- journal [] (:entries (:ok (core/rpc {:op :journal :since 0}))))

(defn- tool! [event-id tool-id]
  (adapter/reg-event-tool event-id {:tool-id tool-id :description (name event-id) :frame :app/a
                                    :input [:map [:text {:optional true} :string]]
                                    :args->event (fn [{:keys [text]}] [event-id (or text "x")])}))

(deftest an-event-handler-tells-the-agent-through-the-journal-effect
  (in-runtime
   (fn []
     (rf/dispatch-sync [:p/note 7] {:frame :app/a})
     (is (some #(= {:kind :p/noted :id 7} (select-keys % [:kind :id])) (journal)))
     (rf/dispatch-sync [:p/many] {:frame :app/a})
     (is (= [:p/first :p/second] (filter #{:p/first :p/second} (map :kind (journal))))
         "a sequential value journals each entry"))))

(deftest a-journal-value-that-is-not-an-entry-is-not-journaled
  (in-runtime
   (fn []
     (rf/dispatch-sync [:p/bad] {:frame :app/a})
     (is (not-any? #(= "no kind" (:text %)) (journal)))
     (is (some #(= :p/after-bad (:kind %)) (journal)) "the next effect still runs"))))

(deftest the-actor-coeffect-names-the-agent-and-is-nil-for-the-app
  (in-runtime
   (fn []
     (tool! :p/who :a/who)
     (is (contains? (core/rpc (merge agent {:op :call :tool "a_who" :args {:text "agent"}})) :ok))
     (rf/dispatch-sync [:p/who "app"] {:frame :app/a})
     (is (= ["agent" "agent-1"] (first @seen)) "the agent's call supplies its actor")
     (is (some #{["app" nil]} @seen) "the app's own dispatch has none")
     (testing "the coeffect is not inherited by an event the agent's event dispatches"
       (is (some #{["agent/child" nil]} @seen))))))
