(ns autonomous.acceptance.planos-writer-view-test
  (:require [autonomous.acceptance.browser-receipt-live-test :as browser-live]
            [autonomous.acceptance.browser-witness :as browser]
            [autonomous.acceptance.denial-fixture :as db]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.plan-artifact-test :as authz]
            [autonomous.acceptance.plan-route-test :as routes]
            [autonomous.acceptance.planos-denial-candidate-test :as candidate]
            [autonomous.acceptance.planos-fixture :as fixture]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is testing]]
            [hive.acceptance-replay-preview.addon :as preview]
            [hive-addon.mount.port :as mount]
            [hive-addon.protocol :as addon]
            [hive-cljs.browser.playwright :as playwright]
            [hive-cljs.network :as network]
            [hive-cljs.ports :as ports]
            [hive-test.evidence :as evidence])
  (:import [com.sun.net.httpserver HttpExchange]
           [java.time Instant]
           [java.util UUID]))

(def ^:private collection-path "/api/reference/groups")
(def ^:private existing-id "197ccb26-8598-480e-956d-2eac004db994")
(def ^:private create-value {:name "Plano novo" :description "Criado"})
(def ^:private update-value {:name "Plano existente" :description "Alterado"})
(def ^:private case-id :case/escritorio-write)

(defn- require-ok [result]
  (or (:ok result) (throw (ex-info "Writer fixture operation failed" result))))

(defn- writer-plan [bundle origin]
  (require-ok
   (plan/generate
    (-> (fixture/native-browser-writer-workflow origin create-value
                                                (assoc update-value :id existing-id))
        (assoc-in [:workflow/contract :contract/http] candidate/backend-pin)
        (update :workflow/context assoc :authority (require-ok (authz/read-authz))
                :route (routes/route-inventory bundle))))))

(def ^:private row-sql
  "json_build_object('id', id, 'updated_at', updated_at, 'name', name, 'description', description)")

(defn- database-row [container sql]
  (let [row (json/read-str (db/sql container sql))]
    (update row "updated_at" #(str (Instant/parse %)))))

(defn- record-view [row]
  (when (map? row)
    {:record/id (get row "id")
     :record/version (get row "updated_at")
     :record/value {:name (get row "name") :description (get row "description")}}))

(defn- independent-read [container lookup]
  (let [id (UUID/fromString (:record/id lookup))
        row (database-row container (str "SELECT " row-sql " FROM writer_groups WHERE id = '" id "';"))]
    {:readback/identity lookup :readback/record (record-view row)}))

(defn- response [container ^HttpExchange exchange]
  (let [path (.getRawPath (.getRequestURI exchange))]
    (cond
      (= ["POST" collection-path] [(.getRequestMethod exchange) path])
      [201 (json/write-str
            (database-row container (str "INSERT INTO writer_groups (name, description) "
                                         "VALUES ('Plano novo', 'Criado') RETURNING " row-sql ";")))]

      (= ["PUT" (str collection-path "/" existing-id)] [(.getRequestMethod exchange) path])
      [200 (json/write-str
            (database-row container (str "UPDATE writer_groups SET name = 'Plano existente', "
                                         "description = 'Alterado', updated_at = clock_timestamp() "
                                         "WHERE id = '" existing-id "' RETURNING " row-sql ";")))]

      :else [404 "{}"])))

(defn- page [fault]
  (str "<!doctype html><meta charset='utf-8'>"
       "<button id='create'>Create</button><button id='update'>Save</button>"
       "<article id='view'><h2></h2><p></p></article><span id='ready'>Status</span>"
       "<script>const fault=" (json/write-str (name fault)) ";"
       "const base=" (json/write-str collection-path) ";"
       "const target=" (json/write-str existing-id) ";"
       "async function write(action) {"
       " const editing = action === 'update';"
       " await fetch('/api/unrelated');"
       " const reply = await fetch(editing ? base + '/' + target : base,"
       "                           {method: editing ? 'PUT' : 'POST'});"
       " const row = await reply.json();"
       " window.writerState = editing && fault === 'stale-state'"
       "   ? {...row, updated_at:'2020-01-01T00:00:00Z'} : row;"
       " const view = document.querySelector('#view');"
       " view.dataset.id = editing && fault === 'foreign-view' ? 'foreign' : row.id;"
       " view.dataset.version = row.updated_at;"
       " view.querySelector('h2').textContent = row.name;"
       " view.querySelector('p').textContent = row.description;"
       " view.hidden = editing && fault === 'hidden-view';"
       " document.querySelector('#ready').dataset.action = action;"
       " }"
       " document.querySelector('#create').onclick = () => write('create');"
       " document.querySelector('#update').onclick = () => write('update');"
       "</script>"))

(def ^:private probe
  "(() => {
     const node = document.querySelector('#view');
     const bounds = node.getBoundingClientRect();
     const style = getComputedStyle(node);
     return {state: window.writerState,
             view: {id: node.dataset.id, updated_at: node.dataset.version,
                    name: node.querySelector('h2').textContent,
                    description: node.querySelector('p').textContent,
                    visible: bounds.width > 0 && bounds.height > 0 &&
                             style.visibility === 'visible'}};
   })()")

(defn- perform! [driver session kind & args]
  (let [result (require-ok (ports/perform! driver session {:op/kind kind :op/args (vec args)}))]
    (when-not (= :pass (:state result))
      (throw (ex-info "Writer browser step failed" result)))))

(defn- capture [driver session origin steps ctx]
  (let [op (get steps (:step/id ctx))
        action (name (:op/id op))
        spec {:check-id (:step/id op)
              :method (get-in op [:op/route :route/method])
              :origin origin :path (get-in op [:op/route :route/path])
              :status (get-in op [:op/expect :expect/status])
              :response-record {:id-field "id" :version-field "updated_at"}}
        armed (network/normalize-arm spec (System/currentTimeMillis))
        token (require-ok (ports/arm-witness! driver session spec))]
    (try
      (perform! driver session :click (str "#" action))
      (perform! driver session :wait-for (str "#ready[data-action='" action "']"))
      (let [sample (:value (require-ok (ports/eval-in-page driver session probe)))
            witness (network/judge armed (require-ok (ports/witness-events driver session token)))
            request (:witness/request witness)
            correlation (:request/correlation request)
            state (get sample "state")
            view (get sample "view")]
        {:run/id (:run/id ctx)
         :available? true
         :witnesses {:route-answered witness}
         :views {:app-state (assoc (record-view state) :view/correlation correlation)
                 :rendered (assoc (record-view view)
                                  :view/correlation correlation
                                  :view/visible? (get view "visible"))}})
      (finally
        (ports/disarm-witness! driver session token)))))

(defn- hosted-run! [target port request]
  (let [host (mount/atom-mount-host)
        saved (atom {})
        run-id (:run/id request)
        compiled (:plan request)
        instance (preview/make-addon
                  {:diagnosis evidence/diagnose
                   :targets {target {:plan compiled :case (:run/case request) :port port}}
                   :read-receipt (fn [id]
                                   (if-let [raw (get @saved id)]
                                     (answer/ok raw)
                                     (answer/refusal :archive/missing "no receipt for run")))})
        id (addon/addon-id instance)]
    (mount/register! host instance)
    (try
      (is (true? (:success? (mount/init! host id {}))))
      (let [handler (:handler (first (addon/tools (mount/registered host id))))
            call (fn [args] (-> (handler args) :content first :text wire/read-edn))
            planned (call {"command" "plan" "target" target})
            run-request {"command" "receipt" "target" target "run_id" run-id}
            result (call run-request)]
        (is (= compiled (get-in planned [:ok :preview/plan])))
        (is (= target (get-in result [:ok :preview/target])))
        (if-let [raw (get-in result [:ok :preview/receipt])]
          (do
            (swap! saved assoc run-id raw)
            (is (= :preview/run-id-used (answer/outcome (call run-request))))
            (is (= (:receipt/verdict raw)
                   (get-in (call {"command" "replay" "plan" compiled "run_id" run-id})
                           [:ok :replay/verdict])))
            (answer/ok raw))
          result))
      (finally
        (mount/shutdown! host id)
        (mount/unregister! host id)))))

(defn- run-writer [container bundle fault]
  (db/sql container (str "TRUNCATE writer_groups; INSERT INTO writer_groups "
                         "VALUES ('" existing-id "', now(), 'Before', 'Before');"))
  (let [requests (atom [])
        reads (atom [])
        server (db/start-server! collection-path #(response container %) requests
                                 {"/" (browser-live/handler 200 "text/html; charset=utf-8" (page fault))
                                  "/api/unrelated" (browser-live/handler 200 "application/json" "{}")})
        driver (playwright/driver)]
    (try
      (let [origin (str "http://localhost:" (.getPort (.getAddress server)))
            compiled (writer-plan bundle origin)
            steps (into {} (map (juxt :step/id identity))
                        (get-in compiled [:plan/cases 0 :case/steps]))
            run-id (str "writer-view-" (name fault))
            session (require-ok (ports/open-session! driver {:browser :chromium :timeout-ms 6000}))]
        (try
          (perform! driver session :goto (str origin "/"))
          (let [adapter (browser/adapter {:obligations [:route-answered :app-state :rendered]
                                         :capture #(capture driver session origin steps %)})
                saved (require-ok
                       (hosted-run! "planos-writer"
                                   {:diagnosis evidence/diagnose
                                     :adapters [adapter]
                                     :readback (fn [lookup]
                                                 (swap! reads conj lookup)
                                                 (independent-read container lookup))}
                                    {:plan compiled :run/id run-id :run/case case-id}))]
            {:saved saved :plan compiled :run-id run-id :requests @requests :reads @reads})
          (finally
            (ports/close-session! driver session))))
      (finally (.stop server 0)))))

(defn- check-status [saved step obligation]
  (let [id (keyword (namespace step) (str (name step) "." (name obligation)))]
    (some #(when (= id (:check/id %)) (:check/status %))
          (get-in saved [:receipt/report :report/checks]))))

(deftest writer-proof-correlates-the-response-state-dom-and-postgresql
  (let [bundle (candidate/candidate-bundle)
        edit-step :case/escritorio-write.update]
    (db/with-postgres
      (fn [container]
        (db/sql container (str "CREATE TABLE writer_groups (id uuid PRIMARY KEY DEFAULT gen_random_uuid(), "
                               "updated_at timestamptz NOT NULL DEFAULT clock_timestamp(), "
                               "name text NOT NULL, description text NOT NULL);"))
        (doseq [[fault verdict state-status render-status]
                [[:none :passed :passed :passed]
                 [:stale-state :failed :failed :passed]
                 [:hidden-view :failed :passed :failed]
                 [:foreign-view :incomplete :passed :incomplete]]]
          (testing (name fault)
            (let [{:keys [saved plan run-id requests reads]} (run-writer container bundle fault)
                  replay! (fn [candidate]
                            (receipt/replay {:diagnosis evidence/diagnose}
                                            (wire/read-edn (wire/print-edn candidate))
                                            {:run/id run-id :pin (receipt/pin plan)}))
                  observations (:receipt/observations saved)
                  route-rows (filter #(= :route-answered (:evidence/obligation %)) observations)
                  view-rows (filter #(contains? #{:rendered :app-state} (:evidence/obligation %))
                                    observations)]
              (is (= verdict (:receipt/verdict saved)) (pr-str (:receipt/report saved)))
              (is (= verdict (get-in (replay! saved) [:ok :replay/verdict])))
              (is (= ["POST" "PUT"] requests))
              (is (= [201 200] (mapv #(get-in % [:evidence/value :browser/request :request/status])
                                    route-rows)))
              (is (= [1 1] (mapv #(get-in % [:evidence/value :browser/capture :matching])
                                 route-rows)))
              (is (every? pos? (map #(get-in % [:evidence/value :browser/capture :unrelated])
                                   route-rows)))
              (is (= 4 (count view-rows)))
              (is (every? #(= :browser-view (:evidence/provenance %)) view-rows))
              (is (every? #(not (contains? (:evidence/value %) :expect/present)) view-rows))
              (is (= 2 (count reads)))
              (is (= existing-id (:record/id (second reads))))
              (is (= :passed (check-status saved edit-step :readback-independent)))
              (is (= state-status (check-status saved edit-step :app-state)))
              (is (= render-status (check-status saved edit-step :rendered)))
              (when (= :none fault)
                (let [view-index (first (keep-indexed
                                         (fn [i row]
                                           (when (= [edit-step :rendered]
                                                    ((juxt :evidence/step :evidence/obligation) row))
                                             i))
                                         observations))
                      raw-view [:receipt/observations view-index :evidence/value :browser/view]]
                  (is (= :failed
                         (get-in (replay! (assoc-in saved (conj raw-view :view/visible?) false))
                                 [:ok :replay/verdict])))
                  (is (= :incomplete
                         (get-in (replay! (assoc-in saved (conj raw-view :view/correlation) "foreign"))
                                 [:ok :replay/verdict])))
                  (is (= :incomplete
                         (get-in (replay! (update saved :receipt/observations conj
                                                  (nth observations view-index)))
                                 [:ok :replay/verdict]))))))))))))

(deftest the-host-can-run-the-service-only-planos-denial
  (let [bundle (candidate/candidate-bundle)
        case-id :case/agentes-denied-update]
    (db/with-postgres
      (fn [container]
        (db/prepare-protected-record! container existing-id)
        (doseq [[effect? verdict] [[false :passed] [true :failed]]]
          (let [{:keys [result writes timeline]}
                (db/run-direct-denial!
                 container {:path (str collection-path "/" existing-id)
                            :record-id existing-id :actor "agentes" :case-id case-id
                            :run-id (str "hosted-denial-" (name verdict))
                            :refusal "capability-denied" :emit-effect? effect?
                            :plan-for-origin #(candidate/compile-candidate bundle %)
                            :execute #(hosted-run! "planos-denial" %1 %2)})]
            (is (= verdict (get-in result [:ok :receipt/verdict])) (pr-str result))
            (is (= ["PUT"] writes))
            (is (= [:before :dispatch :after] timeline))))))))
