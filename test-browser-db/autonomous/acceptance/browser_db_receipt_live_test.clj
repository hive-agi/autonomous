(ns autonomous.acceptance.browser-db-receipt-live-test
  "Join real Chromium traffic to a separate PostgreSQL read on a disposable fixture."
  (:require [autonomous.acceptance.browser-receipt-live-test :as live]
            [autonomous.acceptance.browser-witness :as browser]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.data.json :as json]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hive.acceptance-replay-preview.addon :as preview]
            [hive-addon.mount.port :as mount]
            [hive-addon.protocol :as addon]
            [hive-test.evidence :as evidence])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Duration Instant]
           [java.util UUID]))

(def ^:private path "/api/groups/group-1")
(def ^:private step-id :case/db.save)
(def ^:private db-check :case/db.save.readback-independent)
(def ^:private route-check :case/db.save.route-answered)

(defn- fixture-page [method path]
  (format "<button id='save'>Save</button>
   <script>
   document.getElementById('save').onclick = async () => {
     await fetch('/api/unrelated');
     const response = await fetch('%s', {method: '%s'});
     await response.text();
     const output = document.createElement('output');
     output.id = 'status';
     output.textContent = String(response.status);
     document.body.append(output);
   };
   </script>"
          path (str/upper-case (name method))))

(defn- docker [& args]
  (let [{:keys [exit out err]} (apply shell/sh "docker" args)]
    (when-not (zero? exit)
      (throw (ex-info "Docker command failed in the disposable database test"
                      {:exit exit :stderr err})))
    out))

(defn- sql [container statement]
  (str/trim
   (docker "exec" container "psql" "-qXAt" "-U" "postgres"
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

(defn- start-server [method path respond! writes]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/" (live/handler 200 "text/html; charset=utf-8"
                                              (fixture-page method path)))
    (.createContext server "/api/unrelated" (live/handler 200 "application/json" "{}"))
    (.createContext server path
                    (reify HttpHandler
                      (^void handle [_ ^HttpExchange exchange]
                        (try
                          (swap! writes conj (.getRequestMethod exchange))
                          (let [[status body] (respond! exchange)
                                reply (live/handler status "application/json" body)]
                            (.handle ^HttpHandler reply exchange))
                          (finally (.close exchange))))))
    (.start server)
    server))

(defn- browser-adapter [server status capture-options]
  (browser/adapter
   {:obligations [:route-answered]
    :capture (fn [{:keys [run/id]}]
               (browser/report-capture
                id {:route-answered route-check}
                (live/capture-report server status
                                     (assoc capture-options :witness-id route-check
                                            :expected-status status))))}))

(defn- plan [origin method path status record-target]
  (let [denial? (= :before-action (:readback/record-source record-target))]
    {:workflow/id :workflow/browser-db-proof :workflow/version "1"
     :workflow/contract {:contract/version "db-fixture-1"}
     :plan/cases
     [{:case/id :case/db
       :case/steps [{:step/id step-id :op/id :op/save :op/case :case/db
                     :op/route {:route/method method :route/path path}
                     :op/capability (if denial? :cap/service :cap/browser)}]
       :case/checks [{:check/id route-check :check/step step-id
                      :check/obligation :route-answered :check/expect {:expect/status status}}
                     {:check/id db-check :check/step step-id
                      :check/obligation :readback-independent
                      :check/readback (assoc record-target :readback/request
                                             {:request/method method :request/origin origin
                                              :request/path path})
                      :check/expect (if denial?
                                      {:expect/present true :expect/unchanged true}
                                      {:expect/present true :expect/value {:name "after"}})}]}]}))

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
        server (start-server :put path (fn [_]
                                        (when update! (sql container update!))
                                        [200 "{}"]) writes)
        origin (str "http://localhost:" (.getPort (.getAddress server)))
        adapter (browser-adapter server 200 {:method :put :path path})]
    (try
      (let [answer (receipt/run {:diagnosis evidence/diagnose :adapters [adapter]
                                 :readback (fn [lookup]
                                             (swap! reads conj lookup)
                                             (query-record container lookup))}
                                {:plan (plan origin :put path 200
                                             {:readback/record-id "group-1" :readback/version 2})
                                 :run/id (str "live-db-" (name expected))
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

(def ^:private record-json
  "json_build_object('id', id, 'updated_at', updated_at, 'name', name)")

(defn- query-generated-record [container lookup]
  (let [id (UUID/fromString (:record/id lookup))
        row (sql container (str "SELECT " record-json " FROM created_groups WHERE id = '" id "';"))]
    {:readback/identity lookup
     :readback/record (when-not (str/blank? row)
                        (let [data (json/read-str row)]
                          {:record/id (get data "id")
                           :record/version (str (Instant/parse (get data "updated_at")))
                           :record/value {:name (get data "name")}}))}))

(defn- verify-preview-replay [plan saved expected]
  (let [host (mount/atom-mount-host)
        instance (preview/make-addon {:diagnosis evidence/diagnose})
        id (addon/addon-id instance)]
    (mount/register! host instance)
    (try
      (is (true? (:success? (mount/init! host id {}))))
      (let [handler (:handler (first (addon/tools (mount/registered host id))))
            result (handler {"command" "replay" "plan" plan "run_id" (:receipt/run saved)
                             "receipt" (wire/read-edn (wire/print-edn saved))})
            replay (-> result :content first :text wire/read-edn :ok)]
        (is (not (:isError result)) (pr-str result))
        (is (= expected (:replay/verdict replay)))
        (is (true? (:replay/agrees? replay)))
        (is (zero? @(-> instance :state deref :calls))))
      (finally
        (mount/shutdown! host id)
        (mount/unregister! host id)))))

(defn- exercise-generated-record [container submicrosecond?]
  (let [path "/api/groups"
        previous-count (parse-long (sql container "SELECT count(*) FROM created_groups;"))
        writes (atom [])
        reads (atom [])
        create! (fn [_]
                  (let [body (sql container (str "INSERT INTO created_groups (name) VALUES ('after')"
                                                 " RETURNING " record-json ";"))]
                    [201 (if submicrosecond?
                           (-> (json/read-str body)
                               (update "updated_at" #(str (.plusNanos (Instant/parse %) 789)))
                               json/write-str)
                           body)]))
        server (start-server :post path create! writes)
        origin (str "http://localhost:" (.getPort (.getAddress server)))
        adapter (browser-adapter server 201 {:method :post :path path
                                            :response-record {:id-field "id"
                                                              :version-field "updated_at"}})]
    (try
      (let [target (cond-> {:readback/record-source :browser-response}
                     submicrosecond? (assoc :readback/version-precision :microseconds))
            declared (plan origin :post path 201 target)
            answer (receipt/run {:diagnosis evidence/diagnose :adapters [adapter]
                                 :readback (fn [lookup]
                                             (swap! reads conj lookup)
                                             (query-generated-record container lookup))}
                                {:plan declared
                                 :run/id (if submicrosecond? "live-microseconds-db" "live-generated-db")
                                 :run/case :case/db})
            saved (:ok answer)
            [browser db] (:receipt/observations saved)
            projected (get-in browser [:evidence/value :browser/request :response/record])
            stored (get-in db [:evidence/value :readback/record])
            replay (receipt/replay {:diagnosis evidence/diagnose}
                                    (wire/read-edn (wire/print-edn saved)) {})]
        (is (= :passed (:receipt/verdict saved)) (pr-str answer))
        (is (= #{:record/id :record/version} (set (keys projected))))
        (is (= (:record/id projected) (:record/id stored)))
        (is (= (str (.plusNanos (Instant/parse (:record/version stored))
                               (if submicrosecond? 789 0)))
               (:record/version projected)))
        (is (= [(:record/id projected)] (mapv :record/id @reads)))
        (is (not (contains? (first @reads) :record/version)))
        (is (= :passed (get-in replay [:ok :replay/verdict])))
        (verify-preview-replay declared saved :passed)
        (is (= ["POST"] @writes))
        (is (= (inc previous-count)
               (parse-long (sql container "SELECT count(*) FROM created_groups;")))))
      (finally (.stop server 0)))))

(defn- exercise-addressed-edit [container response-id expected]
  (let [id "197ccb26-8598-480e-956d-2eac004db994"
        path (str "/api/reference/groups/" id)
        writes (atom [])
        reads (atom [])
        respond! (fn [_]
                   (let [by-id (str " WHERE id = '" response-id "'")]
                     [200 (sql container
                               (if (= id response-id)
                                 (str "UPDATE created_groups SET name = 'after', updated_at = clock_timestamp()"
                                      by-id " RETURNING " record-json ";")
                                 (str "SELECT " record-json " FROM created_groups" by-id ";")))]))
        server (start-server :put path respond! writes)
        origin (str "http://localhost:" (.getPort (.getAddress server)))
        adapter (browser-adapter server 200 {:method :put :path path
                                            :response-record {:id-field "id"
                                                              :version-field "updated_at"}})
        declared (plan origin :put path 200 {:readback/record-source :browser-response
                                             :readback/record-id id})]
    (try
      (let [answer (receipt/run {:diagnosis evidence/diagnose :adapters [adapter]
                                 :readback (fn [lookup]
                                             (swap! reads conj (:record/id lookup))
                                             (query-generated-record container lookup))}
                                {:plan declared :run/id (str "addressed-edit-" (name expected))
                                 :run/case :case/db})
            saved (:ok answer)
            replay (receipt/replay {:diagnosis evidence/diagnose}
                                    (wire/read-edn (wire/print-edn saved))
                                    {:pin (receipt/pin declared)})]
        (is (= expected (:receipt/verdict saved)) (pr-str answer))
        (is (= response-id (get-in saved [:receipt/observations 0 :evidence/value
                                        :browser/request :response/record :record/id])))
        (is (= (if (= response-id id) [id] []) @reads))
        (is (= expected (get-in replay [:ok :replay/verdict])))
        (is (= ["PUT"] @writes)))
      (finally (.stop server 0)))))

(defn- direct-service-adapter [origin timeline]
  (let [client (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 5)) .build)]
    {:adapter/id :fixture/http :adapter/capability :cap/service
     :adapter/observe
     (fn [op {:keys [run/id]}]
       (let [{:route/keys [method path]} (:op/route op)
             actor (or (some-> op :op/authority :authority/persona name) "agent")
             body (json/write-str (dissoc (:op/args op) :id))
             outbound (-> (HttpRequest/newBuilder (URI/create (str origin path)))
                          (.timeout (Duration/ofSeconds 5))
                          (.header "X-Fixture-Role" actor)
                          (.header "X-Request-Id" id)
                          (.header "Content-Type" "application/json")
                          (.method (str/upper-case (name method))
                                   (HttpRequest$BodyPublishers/ofString body))
                          .build)]
         (swap! timeline conj :dispatch)
         (let [response (.send client outbound (HttpResponse$BodyHandlers/ofString))
               actual (.request response)
               uri (.uri actual)
               status (.statusCode response)
               correlation (some-> (.headers response) (.firstValue "X-Request-Id") (.orElse nil))
               refusal (get (json/read-str (.body response)) "reason")]
           (answer/ok
            [{:observed/obligation :route-answered
              :observed/source :api
              :observed/request id
              :observed/value
              {:expect/status status
               :api/request
               (cond-> {:request/method (keyword (str/lower-case (.method actual)))
                        :request/origin (str (.getScheme uri) "://" (.getAuthority uri))
                        :request/path (.getRawPath uri)
                        :request/correlation correlation
                        :request/status status}
                 (string? refusal) (assoc :response/refusal refusal))}}]))))}))

(defn- protected-id [id]
  (if (and (string? id)
           (or (= "group-1" id) (re-matches #"[0-9a-f-]{36}" id)))
    id
    (throw (ex-info "Unexpected protected record key" {}))))

(defn prepare-protected-record! [container id]
  (sql container (str "CREATE TABLE groups (id text PRIMARY KEY, version bigint NOT NULL, "
                      "name text NOT NULL); CREATE TABLE denial_effects (group_id text NOT NULL); "
                      "INSERT INTO groups VALUES ('" (protected-id id) "', 1, 'before');")))

(defn- query-protected-record [container record-id lookup]
  (when-not (= record-id (:record/id lookup))
    (throw (ex-info "Unexpected protected record key" {})))
  (let [row (sql container (str "SELECT g.id, g.version, g.name, "
                               "(SELECT count(*) FROM denial_effects WHERE group_id = g.id) "
                               "FROM groups g WHERE g.id = '" (protected-id record-id) "';"))
        [id version name effects] (str/split row #"\|")]
    {:readback/identity lookup
     :readback/record (when-not (str/blank? row)
                        {:record/id id :record/version (parse-long version)
                         :record/value {:name name :effect-count (parse-long effects)}})}))

(defn run-direct-denial!
  "Run a service-only case over a loopback refusal and independent PostgreSQL readback."
  [container {:keys [path record-id plan-for-origin case-id run-id actor refusal emit-effect?]
              :or {actor "agent"}}]
  (sql container "DELETE FROM denial_effects;")
  (let [writes (atom [])
        timeline (atom [])
        deny! (fn [^HttpExchange exchange]
                (let [headers (.getRequestHeaders exchange)]
                  (if (= actor (.getFirst headers "X-Fixture-Role"))
                    (do
                      (when emit-effect?
                        (sql container (str "INSERT INTO denial_effects VALUES ('"
                                            (protected-id record-id) "');")))
                      (.set (.getResponseHeaders exchange) "X-Request-Id"
                            (.getFirst headers "X-Request-Id"))
                      [403 (json/write-str (if refusal
                                            {:error "forbidden" :reason refusal}
                                            {}))])
                    [401 "{}"])))
        server (start-server :put path deny! writes)
        origin (str "http://127.0.0.1:" (.getPort (.getAddress server)))]
    (try
      (let [declared (plan-for-origin origin)
            result (receipt/run {:diagnosis evidence/diagnose
                                 :adapters [(direct-service-adapter origin timeline)]
                                 :readback (fn [lookup]
                                             (swap! timeline conj (:readback/phase lookup))
                                             (query-protected-record container record-id lookup))}
                                {:plan declared :run/id run-id :run/case case-id})]
        {:result result :plan declared :writes @writes :timeline @timeline})
      (finally (.stop server 0)))))

(defn- exercise-denial [container emit-effect? expected]
  (let [run-id (str "direct-denial-" (name expected))
        {:keys [result plan timeline writes]}
        (run-direct-denial!
         container
         {:path path :record-id "group-1" :case-id :case/db :run-id run-id
          :emit-effect? emit-effect?
          :plan-for-origin (fn [origin]
                            (plan origin :put path 403 {:readback/record-id "group-1"
                                                         :readback/record-source :before-action}))})
        saved (:ok result)
        [api db] (:receipt/observations saved)
        readback (:evidence/value db)
        replay (receipt/replay {:diagnosis evidence/diagnose}
                               (wire/read-edn (wire/print-edn saved))
                               {:pin (receipt/pin plan)})]
    (is (= expected (:receipt/verdict saved)) (pr-str result))
    (is (= [:api :db] (mapv :evidence/source [api db])))
    (is (= 403 (get-in api [:evidence/value :api/request :request/status])))
    (is (= run-id (:evidence/request api) (:evidence/request db)))
    (is (= 0 (get-in readback [:readback/before :readback/record :record/value :effect-count])))
    (is (= (if emit-effect? 1 0)
           (get-in readback [:readback/record :record/value :effect-count])))
    (is (= expected (get-in replay [:ok :replay/verdict])))
    (is (= expected (some #(when (= db-check (:check/id %)) (:check/status %))
                          (get-in replay [:ok :replay/report :report/checks]))))
    (verify-preview-replay plan saved expected)
    (is (= ["PUT"] writes))
    (is (= [:before :dispatch :after] timeline))))

(defn with-postgres
  "Run a fixture with its own PostgreSQL container and no network attachment."
  [f]
  (let [container (str/trim
                   (docker "run" "--detach" "--rm" "--network" "none"
                           "--name" (str "autonomous-witness-" (UUID/randomUUID))
                           "--tmpfs" "/var/lib/postgresql/data" "--pull" "never"
                           "-e" "POSTGRES_HOST_AUTH_METHOD=trust" "postgres:16-alpine"))]
    (try
      (wait-for-postgres container)
      (f container)
      (finally (docker "rm" "-f" container)))))

(deftest chromium-response-joins-independent-postgresql-readback
  (with-postgres
    (fn [container]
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
      (testing "the PostgreSQL-assigned UUID and update time come from the actual POST"
        (sql container (str "CREATE TABLE created_groups (id uuid PRIMARY KEY DEFAULT gen_random_uuid(), "
                            "updated_at timestamptz NOT NULL DEFAULT clock_timestamp(), name text NOT NULL); "
                            "INSERT INTO created_groups (name) VALUES ('unrelated');"))
        (exercise-generated-record container false)
        (exercise-generated-record container true))
      (testing "a real browser edit cannot borrow a different persisted UUID"
        (sql container (str "INSERT INTO created_groups (id, name) VALUES "
                            "('197ccb26-8598-480e-956d-2eac004db994', 'before'), "
                            "('831452c3-3d30-4944-b23f-4333dd31c989', 'after');"))
        (exercise-addressed-edit container "831452c3-3d30-4944-b23f-4333dd31c989" :incomplete)
        (exercise-addressed-edit container "197ccb26-8598-480e-956d-2eac004db994" :passed))
      (testing "actual service-only 403 with independent before and after SQL"
        (sql container "CREATE TABLE denial_effects (group_id text NOT NULL);")
        (exercise-denial container false :passed)
        (exercise-denial container true :failed)))))
