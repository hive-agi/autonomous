(ns todo.model
  "An ordinary re-frame todo app. It requires autonomous.re-frame.core in
   place of re-frame.core, so a registration can say, next to its handler,
   that agents may use it: the :autonomous/tool map in its metadata is
   plain data, read by todo.agentic's install-declared-tools! call. Remove
   the metadata maps and swap the alias back and it is the same app. The
   :todo/remove handler returns an :autonomous/journal effect, also plain
   data."
  (:require [autonomous.re-frame.core :as rf]))

(def initial-db {:todos {} :next-id 1 :filter :all})

(def Todo [:map [:id :int] [:text :string] [:done? :boolean]])

(rf/reg-event-db :todo/init (fn [_ _] initial-db))

(rf/reg-event-db :todo/add
  {:autonomous/tool {:description "Add a todo item. Answers the visible todos."
                     :input [:map [:text [:string {:min 1 :max 200}]]]
                     :event-args [:text]
                     :result-sub [:todos/visible]}}
  (fn [db [_ text]]
    (let [id (:next-id db)]
      (-> db
          (assoc-in [:todos id] {:id id :text text :done? false})
          (update :next-id inc)))))

(rf/reg-event-db :todo/toggle
  {:autonomous/tool {:description "Mark a todo done, or not done again."
                     :input [:map [:id :int]]
                     :event-args [:id]
                     :result-sub [:todos/stats]}}
  (fn [db [_ id]] (update-in db [:todos id :done?] not)))

;; Removing a todo tells whoever reads the app's journal (an agent) what
;; went, through the :autonomous/journal effect that autonomous.re-frame
;; registers when it loads. The handler stays pure: it only returns data.
(rf/reg-event-fx :todo/remove
  {:autonomous/tool {:description "Delete a todo item."
                     :input [:map [:id :int]]
                     :destructive? true
                     :event-args [:id]
                     :result-sub [:todos/stats]}}
  (fn [{:keys [db]} [_ id]]
    (let [todo (get-in db [:todos id])]
      (cond-> {:db (update db :todos dissoc id)}
        todo (assoc :fx [[:autonomous/journal {:kind :todo/removed :id id :text (:text todo)}]])))))

(rf/reg-event-db :todo/set-filter
  {:autonomous/tool {:description "Choose which todos are visible."
                     :input [:map [:filter [:enum :all :active :done]]]
                     :event-args [:filter]
                     :result-sub [:todos/visible]}}
  (fn [db [_ f]] (assoc db :filter f)))

(rf/reg-sub :todos/all (fn [db _] (sort-by :id (vals (:todos db)))))

(rf/reg-sub :todos/filter (fn [db _] (:filter db)))

(rf/reg-sub :todos/visible
  {:autonomous/tool {:description "The todos currently visible under the active filter."
                     :output [:map [:result [:vector Todo]]]}}
  :<- [:todos/all] :<- [:todos/filter]
  (fn [[todos f] _]
    (vec (case f
           :active (remove :done? todos)
           :done   (filter :done? todos)
           todos))))

(rf/reg-sub :todos/stats
  {:autonomous/tool {:description "How many todos exist and how many are done."}}
  :<- [:todos/all]
  (fn [todos _]
    {:total (count todos) :done (count (filter :done? todos))}))
