(ns autonomous.re-frame-observer-test
  "observe-events! on re-frame 1 as the global interceptor
   :autonomous.re-frame/journal: an event an agent's event dispatches is
   journaled as the agent's, with the parent's id as its :cause, with and
   without tracing, in either install order; the app's own cascade stays
   the app's; :ignore and a second install behave. Driven through
   autonomous.core/rpc as a bridge drives it."
  (:require [autonomous.core :as a]
            [autonomous.re-frame :as arf]
            [autonomous.re-frame.trace :as rf-trace]
            [autonomous.runtime.trace :as trace]
            [cljs.test :refer [async deftest is use-fixtures]]
            [re-frame.core :as rf]
            [re-frame.trace]
            [todo.agentic :as agentic]
            [todo.model]))

(def ^:private child-meta (atom {}))

(rf/reg-event-fx ::parent
  (fn [_ _] {:fx [[:dispatch [::child :fx]]
                  [:dispatch-later {:ms 0 :dispatch [::child :later]}]]
             :dispatch-n [[::child :n]]}))

(rf/reg-event-fx ::child
  (fn [{:keys [event]} [_ how]]
    (swap! child-meta assoc how (meta event))
    {}))

(defn- fresh! []
  (a/reset-registry!)
  (reset! child-meta {})
  (rf/dispatch-sync [:todo/init])
  (agentic/install! true)
  (arf/reg-event-tool ::parent {:tool-id :obs/parent :description "Start a cascade"
                                :args->event (fn [_] [::parent])}))

(use-fixtures :each {:before fresh!})

(def agent {:actor "agent-1" :scopes [:read :write]})

(defn- entries [id]
  (filter #(and (= :re-frame/event (:kind %)) (= id (:event-id %)))
          (:entries (:ok (a/rpc {:op :journal :since 0})))))

(defn- provenance [id]
  (map #(select-keys % [:origin :actor :cause]) (entries id)))

(defn- after-cascade
  "Run `f` once the cascade, :dispatch-later included, has run; then `done`."
  [f done]
  (js/setTimeout (fn [] (try (f) (finally (done)))) 50))

(def ^:private agents-child {:origin :agent :actor "agent-1" :cause ::parent})

(deftest an-agents-child-event-is-the-agents-with-tracing-off
  (async done
    (trace/disable!)
    (is (not (re-frame.trace/is-trace-enabled?)) "re-frame's own tracing is off too")
    (is (contains? (a/rpc (merge agent {:op :call :tool "obs_parent" :args {}})) :ok))
    (after-cascade
     (fn []
       (is (= [{:origin :agent :actor "agent-1"}] (provenance ::parent)))
       (is (= [agents-child agents-child agents-child] (provenance ::child))
           ":dispatch, :dispatch-n and :dispatch-later children keep the actor and name their cause")
       (is (= #{:fx :n :later} (set (keys @child-meta))))
       (is (every? #(nil? (:autonomous/trace %)) (vals @child-meta)) "no trace context without tracing"))
     done)))

(defn- check-traced-cascade
  "An agent's cascade with tracing on: every child is journaled as the
   agent's and carries one actor, the cause and the trace context."
  [done]
  (is (trace/enabled?))
  (a/rpc (merge agent {:op :call :tool "obs_parent" :args {}}))
  (after-cascade
   (fn []
     (is (= [agents-child agents-child agents-child] (provenance ::child)))
     (is (= #{:fx :n :later} (set (keys @child-meta))))
     (doseq [[how m] @child-meta]
       (is (= "agent-1" (:autonomous/actor m)) (str how " carries one actor"))
       (is (= ::parent (:autonomous/cause m)) (str how " carries the cause"))
       (is (some? (:autonomous/trace m)) (str how " carries the trace context"))))
   done))

(deftest an-agents-child-event-is-the-agents-with-tracing-on-journal-registered-last
  (async done
    (rf/clear-global-interceptor :autonomous.re-frame/journal)
    (arf/observe-events! {:payloads? true})
    (check-traced-cascade done)))

(deftest an-agents-child-event-is-the-agents-with-tracing-on-trace-registered-last
  (async done
    (rf/clear-global-interceptor :autonomous.re-frame.trace/trace)
    ;; a reinstall with other opts registers the trace interceptor again, now last
    (rf-trace/install! {:payloads? false})
    (check-traced-cascade done)))

(deftest a-humans-child-event-is-the-apps
  (async done
    (rf/dispatch-sync [::parent])
    (after-cascade
     (fn []
       (is (= [{:origin :app}] (provenance ::parent)))
       (is (= (repeat 3 {:origin :app :cause ::parent}) (provenance ::child))
           "no actor, and the cause is still named"))
     done)))

(deftest ignored-events-are-not-journaled-but-still-hand-on-provenance
  (async done
    (arf/observe-events! {:ignore #{::parent}})
    (a/rpc (merge agent {:op :call :tool "obs_parent" :args {}}))
    (after-cascade
     (fn []
       (is (empty? (entries ::parent)))
       (is (= [agents-child agents-child agents-child] (provenance ::child))))
     done)))

(deftest observing-twice-journals-each-event-once
  (arf/observe-events! {:payloads? true})
  (arf/observe-events! {:payloads? false})
  (rf/dispatch-sync [:todo/add "once"])
  (is (= 1 (count (entries :todo/add))) "a second install replaces the first")
  (is (nil? (:payload (first (entries :todo/add)))) "with the opts of the last install"))
