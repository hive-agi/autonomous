(ns autonomous.re-frame-pillars-test
  "The :autonomous/journal effect and the :autonomous/actor coeffect on
   re-frame 1, registered by loading autonomous.re-frame and driven through
   autonomous.core/rpc as a bridge drives them."
  (:require [autonomous.core :as a]
            [autonomous.re-frame :as arf]
            [cljs.test :refer [deftest is testing use-fixtures]]
            [re-frame.core :as rf]
            [re-frame.loggers :as loggers]
            [todo.agentic :as agentic]
            [todo.model]))

(def ^:private seen-actors (atom []))

(rf/reg-event-fx ::journal-one
  (fn [_ [_ id]] {:fx [[:autonomous/journal {:kind ::noted :id id}]]}))

(rf/reg-event-fx ::journal-many
  (fn [_ _] {:fx [[:autonomous/journal [{:kind ::first} {:kind ::second}]]]}))

(rf/reg-event-fx ::journal-bad
  (fn [_ _] {:fx [[:autonomous/journal {:text "no kind here"}]
                  [:autonomous/journal {:kind ::after-bad}]]}))

(rf/reg-event-fx ::who
  [rf/trim-v (rf/inject-cofx :autonomous/actor)]
  (fn [{actor :autonomous/actor} [text]]
    (swap! seen-actors conj [text actor])
    {}))

(defn- fresh! []
  (a/reset-registry!)
  (reset! seen-actors [])
  (rf/dispatch-sync [:todo/init])
  (agentic/install! false)
  (arf/reg-event-tool ::who {:tool-id :pillars/who :description "Who am I"
                             :input [:map [:text :string]]
                             :args->event (fn [{:keys [text]}] [::who text])})
  (arf/reg-event-tool ::journal-one {:tool-id :pillars/note :description "Note"
                                     :input [:map [:id :int]]
                                     :args->event (fn [{:keys [id]}] [::journal-one id])}))

(use-fixtures :each {:before fresh!})

(def agent {:actor "agent-1" :scopes [:read :write]})

(defn- journal [] (:entries (:ok (a/rpc {:op :journal :since 0}))))

(defn- kinds [] (set (map :kind (journal))))

(deftest an-event-handler-tells-the-agent-through-the-journal-effect
  (testing "a human's event"
    (rf/dispatch-sync [::journal-one 7])
    (is (some #(= {:kind ::noted :id 7} (select-keys % [:kind :id])) (journal))
        "the entry the handler returned is in the journal agents read"))
  (testing "an agent's call"
    (is (contains? (a/rpc (merge agent {:op :call :tool "pillars_note" :args {:id 8}})) :ok))
    (is (some #(= {:kind ::noted :id 8} (select-keys % [:kind :id])) (journal))))
  (testing "a sequential value journals each entry, in order"
    (rf/dispatch-sync [::journal-many])
    (is (= [::first ::second]
           (filter #{::first ::second} (map :kind (journal)))))))

(deftest a-journal-value-that-is-not-an-entry-is-warned-and-not-journaled
  (let [warned (atom [])
        before (loggers/get-loggers)]
    (loggers/set-loggers! {:warn (fn [& args] (swap! warned conj (apply str args)))})
    (try
      (rf/dispatch-sync [::journal-bad])
      (finally (loggers/set-loggers! before)))
    (is (not-any? #(= "no kind here" (:text %)) (journal)) "the bad value is not journaled")
    (is (contains? (kinds) ::after-bad) "the next effect of the same event still runs")
    (is (some #(re-find #"needs a map with a keyword :kind" %) @warned)
        "re-frame's console says why")
    (is (not-any? #(re-find #"no kind here" %) @warned) "without repeating the value")))

(deftest the-actor-coeffect-names-the-agent-and-is-nil-for-the-human
  (a/rpc (merge agent {:op :call :tool "pillars_who" :args {:text "from agent"}}))
  (rf/dispatch-sync [::who "from human"])
  (is (= [["from agent" "agent-1"] ["from human" nil]] @seen-actors)
      "trim-v before the cofx does not hide the actor: it is read from :original-event"))

(deftest the-todo-example-journals-through-the-effect
  (rf/dispatch-sync [:todo/add "milk"])
  (is (= {:ok {:total 0 :done 0}} (a/rpc (merge agent {:op :call :tool "todo_remove" :args {:id 1}}))))
  (is (some #(= {:kind :todo/removed :id 1 :text "milk"} (select-keys % [:kind :id :text])) (journal))
      "todo.model's :todo/remove returns the effect"))
