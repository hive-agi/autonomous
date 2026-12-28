(ns autonomous.agent.fixture
  "A real autonomous.ring app for the agent tests: a small todo store
   exposed as Ring routes through autonomous.ring/wrap-autonomous, with a
   read-only list, a write add and an :admin wipe hidden from a read/write
   grant."
  (:require [autonomous.mcp.json :as mjson]
            [autonomous.ring :as ar]
            [clojure.string :as str]))

(defn app-routes
  "Routes of the todo app; `db` is an atom holding the todo vector."
  [db]
  [["/todos" {:get  {:summary "List todos"
                     :autonomous {:expose true :id :list}
                     :handler (fn [_] {:status 200
                                       :headers {"Content-Type" "application/json"}
                                       :body (mjson/write {:todos @db})})}
              :post {:summary "Add a todo"
                     :parameters {:body [:map [:text [:string {:min 1}]]]}
                     :autonomous {:expose true :id :add :scope :write}
                     :handler (fn [req]
                                (let [by (or (get-in req [:autonomous/grant :actor]) "human")
                                      text (get-in req [:body-params :text])]
                                  (swap! db conj {:text text :by by})
                                  {:status 201
                                   :headers {"Content-Type" "application/json"}
                                   :body (mjson/write {:added text :by by})}))}}]
   ["/admin/wipe" {:post {:summary "Wipe todos"
                          :autonomous {:expose true :id :wipe :scope :admin}
                          :handler (fn [_] (reset! db []) {:status 200
                                                           :headers {"Content-Type" "application/json"}
                                                           :body (mjson/write {:wiped true})})}}]])

(defn- json-body
  "The body middleware the app mounts: JSON bodies parsed into :body-params."
  [handler]
  (fn [req]
    (handler (if (and (:body req)
                      (some-> (:content-type req)
                              (clojure.string/includes? "json")))
               (let [b (:body req)
                     s (if (string? b) b (slurp b))]
                 (assoc req :body-params (mjson/read-json s)))
               req))))

(defn- dispatch
  "A router-free dispatcher over route data."
  [routes]
  (fn [req]
    (or (some (fn [[path data]]
                (let [re (re-pattern (str "^" (clojure.string/replace path #":[^/]+" "[^/]+") "$"))]
                  (when (re-matches re (:uri req))
                    (when-let [h (get-in data [(:request-method req) :handler])]
                      (h req)))))
              routes)
        {:status 404 :headers {} :body "not found"})))

(defn app
  "The wrapped Ring handler over `db` (an atom) with the anonymous grant
   `grant` (default agent-1 read+write)."
  ([] (app (atom [])))
  ([db] (app db {:actor "agent-1" :scopes #{:read :write}}))
  ([db grant]
   (let [routes (app-routes db)
         base (json-body (dispatch routes))]
     (ar/wrap-autonomous base
                         {:app {:name "todo" :description "A todo list"}
                          :routes routes
                          :anonymous grant}))))
