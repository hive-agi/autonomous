(ns autonomous.acceptance.denial-fixture
  "Isolated HTTP and PostgreSQL fixtures for service-only and browser acceptance tests."
  (:require [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [clojure.data.json :as json]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [hive-test.evidence :as evidence])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.time Duration]
           [java.util UUID]))

(defn- docker [& args]
  (let [{:keys [exit out err]} (apply shell/sh "docker" args)]
    (when-not (zero? exit)
      (throw (ex-info "Docker command failed in the disposable database test"
                      {:exit exit :stderr err})))
    out))

(defn sql [container statement]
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

(defn start-server!
  "Serve the fixture operation on a kernel-allocated loopback port."
  ([path respond! writes] (start-server! path respond! writes {}))
  ([path respond! writes contexts]
   (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
     (doseq [[context handler] contexts]
       (.createContext server context ^HttpHandler handler))
     (.createContext server path
                     (reify HttpHandler
                       (^void handle [_ ^HttpExchange exchange]
                         (try
                           (swap! writes conj (.getRequestMethod exchange))
                           (let [[status body] (respond! exchange)
                                 bytes (.getBytes ^String body StandardCharsets/UTF_8)]
                             (.set (.getResponseHeaders exchange) "Content-Type" "application/json")
                             (.sendResponseHeaders exchange status (alength bytes))
                             (with-open [out (.getResponseBody exchange)]
                               (.write out bytes)))
                           (finally (.close exchange))))))
     (.start server)
     server)))

(defn- direct-service-adapter [origin timeline summary-refusal explicit-request-id]
  (let [client (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 5)) .build)]
    {:adapter/id :fixture/http :adapter/capability :cap/service
     :adapter/observe
     (fn [op {:keys [run/id]}]
       (let [{:route/keys [method path]} (:op/route op)
             actor (or (some-> op :op/authority :authority/persona name) "agent")
             request-id (or explicit-request-id id)
             body (json/write-str (dissoc (:op/args op) :id))
             outbound (-> (HttpRequest/newBuilder (URI/create (str origin path)))
                          (.timeout (Duration/ofSeconds 5))
                          (.header "X-Fixture-Role" actor)
                          (.header "X-Fixture-Run" id)
                          (.header "X-Request-Id" request-id)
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
              :observed/request request-id
              :observed/value
              (cond-> {:expect/status status
                       :api/request
                       (cond-> {:request/method (keyword (str/lower-case (.method actual)))
                                :request/origin (str (.getScheme uri) "://" (.getAuthority uri))
                                :request/path (.getRawPath uri)
                                :request/correlation correlation
                                :request/status status}
                         (string? refusal) (assoc :response/refusal refusal))}
                summary-refusal (assoc :expect/refusal summary-refusal))}]))))}))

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
  [container {:keys [path record-id plan-for-origin case-id run-id actor refusal
                     emit-effect? summary-refusal response-correlation request-id record-http! execute]
              :or {actor "agent" execute receipt/run}}]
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
                      (when record-http!
                        (record-http! {:run/id (.getFirst headers "X-Fixture-Run")
                                       :request/id (.getFirst headers "X-Request-Id")}))
                      (.set (.getResponseHeaders exchange) "X-Request-Id"
                            (or response-correlation (.getFirst headers "X-Request-Id")))
                      [403 (json/write-str (if refusal
                                            {:error "forbidden" :reason refusal}
                                            {}))])
                    [401 "{}"])))
        server (start-server! path deny! writes)
        origin (str "http://127.0.0.1:" (.getPort (.getAddress server)))]
    (try
      (let [declared (plan-for-origin origin)
            result (execute {:diagnosis evidence/diagnose
                                 :adapters [(direct-service-adapter origin timeline summary-refusal request-id)]
                                 :readback (fn [lookup]
                                             (swap! timeline conj (:readback/phase lookup))
                                             (query-protected-record container record-id lookup))}
                                {:plan declared :run/id run-id :run/case case-id})]
        {:result result :plan declared :writes @writes :timeline @timeline})
      (finally (.stop server 0)))))
