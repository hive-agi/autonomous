(ns todo.agentic
  "The todo app's agent surface. Which events and subscriptions an agent
   may use is declared where each is registered, in todo.model under
   :autonomous/tool; what stays here is what has no registration site:
   the app's description, the app-db resource, the observer, tracing and
   the dev tools."
  (:require [autonomous.core :as a]
            [autonomous.domain.answer :as answer]
            [autonomous.re-frame :as arf]))

(defn install!
  "Register the agent surface. `dev?` adds the generic :admin dev tools.
   Throws when a declaration in todo.model is refused."
  [dev?]
  (a/set-app-info!
   {:name "todo"
    :description (str "A todo list. Add items with todo_add, mark them with todo_toggle, "
                      "remove them with todo_remove, and read todos_visible or todos_stats. "
                      "Ids come from todos_visible.")})
  (let [installed (arf/install-declared-tools!)]
    (when (answer/refused? installed)
      (throw (ex-info (get-in installed [:error :message]) (:error installed)))))
  (arf/expose-db! {:paths [[:todos] [:filter]]})
  (arf/observe-events! {:payloads? true})
  (arf/install-tracing! {:payloads? dev?})
  (when dev? (arf/install-dev-tools!)))
