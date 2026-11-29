(ns autonomous.acceptance.browser-db-receipt-live-test
  "Join real Chromium traffic to a separate PostgreSQL read on a disposable fixture."
  (:require [autonomous.acceptance.browser-receipt-live-test :as live]
            [autonomous.acceptance.browser-witness :as browser]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.wire :as wire]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hive-test.evidence :as evidence])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.util UUID]))

(def ^:private path "/api/groups/group-1")
(def ^:private step-id :case/db.save)
(def ^:private db-check :case/db.save.readback-independent)
(def ^:private route-check :case/db.save.route-answered)

(def ^:private page
  "<button id='save'>Save</button>
   <script>
   document.getElementById('save').onclick = async () => {
     await fetch('/api/unrelated');
     const response = await fetch('/api/groups/group-1', {method: 'PUT'});
     const output = document.createElement('output');
     output.id = 'status';
     output.textContent = String(response.status);
     document.body.append(output);
   };
   </script>")

(defn- docker [& args]
  (let [{:keys [exit out err]} (apply shell/sh "docker" args)]
    (when-not (zero? exit)
      (throw (ex-info "Docker command failed in the disposable database test"
                      {:exit exit :stderr err})))
    out))

(defn- sql [container statement]
  (str/trim
   (docker "exec" container "psql" "-XAt" "-U" "postgres"
           "-v" "ON_ERROR_STOP=1" "-c" statement)))

(defn- wait-for-postgres [container]
  (let [deadline (+ (System/nanoTime) 20000000000)]
    (loop []
      (when-not (zero? (:exit (shell/sh "docker" "exec" container "pg_isready"
                                       "-h" "127.0.0.1" "-U" "postgres")))
        (when (> (System/nanoTime) deadline)
          (throw (ex-info "Disposable PostgreSQL did not become ready" {})))
        (Thread/sleep 100)
        (recur)))))

(defn- start-server [container update! writes]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        reply (live/handler 200 "application/json" "{}")]
    (.createContext server "/" (live/handler 200 "text/html; charset=utf-8" page))
    (.createContext server "/api/unrelated" (live/handler 200 "application/json" "{}"))
    (.createContext server path
                    (reify HttpHandler
                      (^void handle [_ ^HttpExchange exchange]
                        (try
                          (swap! writes conj (.getRequestMethod exchange))
                          (when update! (sql container update!))
                          (.handle ^HttpHandler reply exchange)
                          (finally (.close exchange))))))
    (.start server)
    server))

(defn- plan [origin]
  {:workflow/id :workflow/browser-db-proof :workflow/version "1"
   :workflow/contract {:contract/version "db-fixture-1"}
   :plan/cases
   [{:case/id :case/db
     :case/steps [{:step/id step-id :op/id :op/save :op/case :case/db
                   :op/route {:route/method :put :route/path path}
                   :op/capability :cap/browser}]
     :case/checks [{:check/id route-check :check/step step-id
                    :check/obligation :route-answered :check/expect {:expect/status 200}}
                   {:check/id db-check :check/step step-id
                    :check/obligation :readback-independent
                    :check/readback {:readback/request {:request/method :put
                                                       :request/origin origin
                                                       :request/path path}
                                     :readback/record-id "group-1"
                                     :readback/version 2}
                    :check/expect {:expect/present true :expect/value {:name "after"}}}]}]})

(defn- query-record [container lookup]
  (when-not (= "group-1" (:record/id lookup))
    (throw (ex-info "Unexpected lookup key in the database test" {})))
  (let [row (sql container "SELECT id, version, name FROM groups WHERE id = 'group-1';")
        [id version name] (str/split row #"\|")]
    {:readback/identity lookup
     :readback/record (when-not (str/blank? row)
                        {:record/id id :record/version (parse-long version)
                         :record/value {:name name}})}))

(defn- exercise [container update! expected expected-version]
  (sql container "UPDATE groups SET version = 1, name = 'before' WHERE id = 'group-1';")
  (let [writes (atom [])
        reads (atom [])
        server (start-server container update! writes)
        origin (str "http://localhost:" (.getPort (.getAddress server)))
        adapter (browser/adapter
                 {:obligations [:route-answered]
                  :capture (fn [{:keys [run/id]}]
                             (browser/report-capture
                              id {:route-answered route-check}
                              (live/capture-report server 200 {:method :put :path path
                                                               :witness-id route-check
                                                               :expected-status 200})))})]
    (try
      (let [answer (receipt/run {:diagnosis evidence/diagnose :adapters [adapter]
                                 :readback (fn [lookup]
                                             (swap! reads conj lookup)
                                             (query-record container lookup))}
                                {:plan (plan origin) :run/id (str "live-db-" (name expected))
                                 :run/case :case/db})
            saved (:ok answer)
            [browser db] (:receipt/observations saved)
            replay (receipt/replay {:diagnosis evidence/diagnose}
                                    (wire/read-edn (wire/print-edn saved)) {})]
        (is (= expected (:receipt/verdict saved)) (pr-str answer))
        (is (= [:browser :db] (mapv :evidence/source [browser db])))
        (is (= expected-version (get-in db [:evidence/value :readback/record :record/version])))
        (is (= "group-1" (get-in db [:evidence/value :readback/record :record/id])))
        (is (pos? (get-in browser [:evidence/value :browser/capture :unrelated] 0)))
        (is (= (get-in browser [:evidence/value :browser/request :request/correlation])
               (:evidence/request browser)
               (:evidence/request db)))
        (is (= expected (get-in replay [:ok :replay/verdict])))
        (is (= expected (some #(when (= db-check (:check/id %)) (:check/status %))
                              (get-in replay [:ok :replay/report :report/checks]))))
        (is (= ["PUT"] @writes))
        (is (= 1 (count @reads))))
      (finally (.stop server 0)))))

(deftest chromium-response-joins-independent-postgresql-readback
  (let [container (str/trim
                   (docker "run" "--detach" "--rm" "--network" "none"
                           "--name" (str "autonomous-witness-" (UUID/randomUUID))
                           "--tmpfs" "/var/lib/postgresql/data" "--pull" "never"
                           "-e" "POSTGRES_HOST_AUTH_METHOD=trust" "postgres:16-alpine"))]
    (try
      (wait-for-postgres container)
      (sql container (str "CREATE TABLE groups (id text PRIMARY KEY, version bigint NOT NULL, "
                          "name text NOT NULL); INSERT INTO groups VALUES "
                          "('group-1', 1, 'before'), ('group-2', 2, 'after');"))
      (testing "response and requested record commit"
        (exercise container
                  "UPDATE groups SET version = 2, name = 'after' WHERE id = 'group-1';"
                  :passed 2))
      (testing "response without a write leaves stale persisted evidence"
        (exercise container nil :incomplete 1))
      (testing "response and current revision with the wrong value"
        (exercise container
                  "UPDATE groups SET version = 2, name = 'wrong' WHERE id = 'group-1';"
                  :failed 2))
      (finally (docker "rm" "-f" container)))))
