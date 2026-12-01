(ns autonomous.re-frame-declared-test
  "Tools declared at registration on re-frame 1: the mirror namespace
   autonomous.re-frame.core and autonomous.re-frame/install-declared-tools!,
   driven through autonomous.core/rpc as a bridge drives them."
  (:require [autonomous.core :as a]
            [autonomous.re-frame :as arf]
            [autonomous.re-frame.core :as mirror :include-macros true]
            [cljs.test :refer [async deftest is testing use-fixtures]]
            [re-frame.core :as rf]
            [re-frame.db :as rf-db]
            [re-frame.tooling :as tooling]
            [todo.model]))

(def ^:private kept-handlers (atom nil))

(defn- fresh! []
  (a/reset-registry!)
  (reset! kept-handlers @tooling/kind->id->handler)
  (rf/dispatch-sync [:todo/init]))

(defn- restore! []
  ;; A test registers handlers of its own, some with refused declarations;
  ;; put the registrar back so they cannot leak into later tests.
  (reset! tooling/kind->id->handler @kept-handlers))

(use-fixtures :each {:before fresh! :after restore!})

(def agent {:actor "agent-1" :scopes [:read :write]})

(defn- call [tool args] (a/rpc (merge agent {:op :call :tool tool :args args})))

(defn- manifest [] (:tools (:ok (a/rpc {:op :manifest :scopes [:read :write]}))))

(defn- chain [id] (get-in @tooling/kind->id->handler [:event id]))

(deftest the-mirror-covers-every-public-var-of-re-frame-core
  (is (= [] (mirror/uncovered-names))
      "a re-frame release that adds a public var to re-frame.core makes this fail"))

(deftest a-registration-without-a-tool-behaves-as-re-frame's-own
  (rf/reg-event-db :decl/plain (fn [db [_ n]] (assoc db :decl/plain n)))
  (mirror/reg-event-db :decl/mirrored (fn [db [_ n]] (assoc db :decl/mirrored n)))
  (is (= (map :id (chain :decl/plain)) (map :id (chain :decl/mirrored)))
      "the same interceptor chain")
  (is (nil? (:autonomous/tool (meta (chain :decl/mirrored)))))
  (mirror/dispatch-sync [:decl/mirrored 7])
  (rf/dispatch-sync [:decl/plain 7])
  (is (= 7 (:decl/mirrored @rf-db/app-db) (:decl/plain @rf-db/app-db)))
  (testing "an interceptor chain after the id is a chain, not metadata"
    (mirror/reg-event-db :decl/with-ic [(rf/->interceptor :id :decl/ic :before identity)]
                         (fn [db _] (assoc db :decl/ic true)))
    (mirror/dispatch-sync [:decl/with-ic])
    (is (:decl/ic @rf-db/app-db))
    (is (nil? (:autonomous/tool (meta (chain :decl/with-ic))))))
  (testing "nothing is declared, so nothing is installed"
    (is (not-any? #{":decl/mirrored"} (map (comp str :id) (manifest))))))

(deftest a-declared-event-and-sub-become-tools
  (mirror/reg-event-db :decl/inc
    {:autonomous/tool {:description "Add n" :input [:map [:n :int]] :event-args [:n]
                       :result-sub [:decl/count]}}
    [rf/trim-v]
    (fn [db [n]] (update db :decl/count (fnil + 0) n)))
  (mirror/reg-sub :decl/count
    {:autonomous/tool {:description "The count"}}
    (fn [db _] (:decl/count db 0)))
  (is (= {:autonomous/tool {:description "Add n" :input [:map [:n :int]] :event-args [:n]
                            :result-sub [:decl/count]}}
         (select-keys (meta (chain :decl/inc)) [:autonomous/tool]))
      "the metadata map is kept on the registered chain")
  (is (:ok (arf/install-declared-tools!)))
  (is (= {:ok 2} (call "decl_inc" {:n "2"})) ":event-args builds [:decl/inc 2]")
  (is (= {:ok 2} (call "decl_count" {})))
  (is (true? (get-in (first (filter #(= "decl_count" (:name %)) (manifest))) [:annotations :readOnlyHint]))
      "a declared subscription is a read-only tool"))

(deftest installing-twice-leaves-one-tool
  (mirror/reg-sub :decl/once {:autonomous/tool {:description "Once"}} (fn [_ _] 1))
  (arf/install-declared-tools!)
  (mirror/reg-sub :decl/once {:autonomous/tool {:description "Once, reloaded"}} (fn [_ _] 2))
  (arf/install-declared-tools!)
  (let [tools (filter #(= "decl_once" (:name %)) (manifest))]
    (is (= 1 (count tools)))
    (is (= "Once, reloaded" (:description (first tools))))
    (is (= {:ok 2} (call "decl_once" {})))))

(deftest a-bad-declaration-is-refused-as-reg-event-tool-refuses-it
  (mirror/reg-event-fx :decl/bad
    {:autonomous/tool {:description "Bad" :settle true :async? true}}
    (fn [_ _] {}))
  (let [declared (arf/install-declared-tools!)
        explicit (try (arf/reg-event-tool :decl/bad {:description "Bad" :settle true :async? true})
                      nil
                      (catch :default e e))]
    (is (= :invalid-tool (get-in declared [:error :type])))
    (is (= (ex-message explicit) (get-in declared [:error :message])) "the same refusal")
    (is (= ":decl/bad" (get-in declared [:error :data :tool])))
    (is (empty? (manifest)) "all or nothing: no tool was installed"))
  (testing "a declaration with an MCP key name is refused"
    (mirror/reg-event-fx :decl/bad {:autonomous/tool {:description "MCP" :annotations {}}} (fn [_ _] {}))
    (is (re-find #"protocol-neutral" (get-in (arf/install-declared-tools!) [:error :message])))))

(deftest a-declared-settle-tool-answers-after-the-cascade
  (async done
    (mirror/reg-event-fx :decl/parent
      {:autonomous/tool {:description "Parent" :settle true :event-args [:text]
                         :result (fn [db _] (select-keys db [:decl/parent :decl/child]))}}
      (fn [{:keys [db]} [_ text]]
        {:db (assoc db :decl/parent text) :fx [[:dispatch [:decl/child text]]]}))
    (mirror/reg-event-db :decl/child (fn [db [_ text]] (assoc db :decl/child (str text "/child"))))
    (arf/install-declared-tools!)
    (let [a        (call "decl_parent" {:text "milk"})
          deadline (+ (js/Date.now) 2000)]
      (is (string? (:pending a)))
      ((fn poll []
         (let [r (a/rpc (merge agent {:op :poll :id (:pending a)}))]
           (if (and (contains? r :pending) (< (js/Date.now) deadline))
             (js/setTimeout poll 10)
             (do (is (= {:ok {:decl/parent "milk" :decl/child "milk/child"}} r))
                 (done)))))))))

(defn- explicit-todo-tools!
  "The todo app's tools as todo.agentic declared them before step 5, in
   the explicit style."
  []
  (arf/reg-event-tool :todo/add {:description "Add a todo item. Answers the visible todos."
                                 :input [:map [:text [:string {:min 1 :max 200}]]]
                                 :args->event (fn [{:keys [text]}] [:todo/add text])
                                 :result-sub [:todos/visible]})
  (arf/reg-event-tool :todo/toggle {:description "Mark a todo done, or not done again."
                                    :input [:map [:id :int]]
                                    :args->event (fn [{:keys [id]}] [:todo/toggle id])
                                    :result-sub [:todos/stats]})
  (arf/reg-event-tool :todo/remove {:description "Delete a todo item."
                                    :input [:map [:id :int]]
                                    :annotations {:destructiveHint true}
                                    :args->event (fn [{:keys [id]}] [:todo/remove id])
                                    :result-sub [:todos/stats]})
  (arf/reg-event-tool :todo/set-filter {:description "Choose which todos are visible."
                                        :input [:map [:filter [:enum :all :active :done]]]
                                        :args->event (fn [{:keys [filter]}] [:todo/set-filter filter])
                                        :result-sub [:todos/visible]})
  (arf/reg-sub-tool :todos/visible {:description "The todos currently visible under the active filter."
                                    :output [:map [:result [:vector todo.model/Todo]]]})
  (arf/reg-sub-tool :todos/stats {:description "How many todos exist and how many are done."}))

(deftest both-declaration-styles-give-the-same-manifest
  (is (:ok (arf/install-declared-tools!)))
  (let [declared (manifest)]
    (a/reset-registry!)
    (explicit-todo-tools!)
    (is (= 6 (count declared)))
    (is (= (manifest) declared))))
