(ns autonomous.acceptance.browser-receipt-live-test
  "A loopback page and real Chromium drive the browser receipt boundary."
  (:require [autonomous.acceptance.browser-witness :as browser]
            [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.wire :as wire]
            [clojure.test :refer [deftest is testing]]
            [hive-cljs.boundary :as boundary]
            [hive-cljs.browser.playwright :as playwright]
            [hive-cljs.manifest :as manifest]
            [hive-test.evidence :as evidence])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]))

(def ^:private page
  "<button id='save'>Save</button>
   <script>
   document.getElementById('save').onclick = async () => {
     await fetch('/api/unrelated');
     const response = await fetch('/api/groups', {method: 'POST'});
     const output = document.createElement('output');
     output.id = 'status';
     output.textContent = String(response.status);
     document.body.append(output);
   };
   </script>")

(def ^:private check-id :case/browser.save.route-answered)
(def ^:private declared {:expect/status 201 :expect/present true})
(def ^:private plan
  {:plan/format "autonomous.acceptance.plan/1"
   :workflow/id :workflow/browser-proof
   :workflow/version "1"
   :workflow/contract {:contract/version "fixture-1"}
   :plan/cases
   [{:case/id :case/browser
     :case/steps [{:step/id :case/browser.save
                   :op/id :op/save
                   :op/case :case/browser
                   :op/capability :cap/browser}]
     :case/checks [{:check/id check-id
                    :check/step :case/browser.save
                    :check/obligation :route-answered
                    :check/expect declared}]}]})

(defn handler [status content-type body]
  (reify HttpHandler
    (^void handle [_ ^HttpExchange exchange]
      (let [bytes (.getBytes ^String body StandardCharsets/UTF_8)]
        (try
          (.set (.getResponseHeaders exchange) "Content-Type" content-type)
          (.sendResponseHeaders exchange status (alength bytes))
          (with-open [response (.getResponseBody exchange)]
            (.write response bytes))
          (finally (.close exchange)))))))

(defn- loopback-server [status visits]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        reply (handler status "application/json" "{}")]
    (.createContext server "/" (handler 200 "text/html; charset=utf-8" page))
    (.createContext server "/api/unrelated" (handler 200 "application/json" "{}"))
    (.createContext server "/api/groups"
                    (reify HttpHandler
                      (^void handle [_ ^HttpExchange exchange]
                        (swap! visits conj (.getRequestMethod exchange))
                        (.handle ^HttpHandler reply exchange))))
    (.start server)
    server))

(defn capture-report
  [^HttpServer server status {:keys [method path witness-id expected-status response-record]
                             :or {method :post path "/api/groups" expected-status 201}}]
  (let [port (.getPort (.getAddress server))
        origin (str "http://localhost:" port)
        witness {:check-id (or witness-id check-id) :method method :origin origin :path path}
        configuration
        {:hive.cljs/shadow {:port 9630}
         :hive.cljs/builds {:app {:http-port port}}
         :hive.cljs/e2e {:http-allow [(str "localhost:" port)]
                         :scenarios
                         [{:id :browser-proof :build :app
                           :steps [[:goto "/"]
                                   [:arm-witness (cond-> witness
                                                   response-record (assoc :response-record response-record))]
                                   [:click :#save]
                                   [:wait-for :#status]
                                   [:expect-text :#status (str status)]
                                   [:expect-request (assoc witness :status expected-status)]]}]}}
        parsed (manifest/parse configuration (System/getProperty "user.dir"))]
    (when-let [configuration (:ok parsed)]
      (:ok (boundary/run-scenario! {:driver (playwright/driver)}
                                   configuration :browser-proof)))))

(deftest chromium-request-evidence-reaches-the-receipt-and-replays
  (doseq [[status expected] [[201 :passed] [409 :failed]]]
    (testing (str "observed browser response " status)
      (let [visits (atom [])
            report (atom nil)
            server (loopback-server status visits)
            run-id (str "browser-proof-" status)
            adapter (browser/adapter
                     {:obligations [:route-answered]
                      :capture (fn [{:keys [run/id]}]
                                 (let [report-value (capture-report server status {})]
                                   (reset! report report-value)
                                   (browser/report-capture id {:route-answered check-id} report-value)))})]
        (try
          (let [result (receipt/run {:diagnosis evidence/diagnose :adapters [adapter]}
                                    {:plan plan :run/id run-id :run/case :case/browser})
                original (:ok result)
                observed (first (:receipt/observations original))
                request (get-in observed [:evidence/value :browser/request])
                capture (some (comp :witness/capture :step/witness) (:run/steps @report))
                saved (wire/read-edn (wire/print-edn original))
                replay (receipt/replay {:diagnosis evidence/diagnose} saved {})]
            (is (= (if (= 201 status) :pass :fail) (:run/state @report)) (pr-str @report))
            (is (= 1 (:matching capture)) (pr-str (:run/steps @report)))
            (is (pos? (or (:unrelated capture) 0)) (pr-str capture))
            (is (= expected (:receipt/verdict original)) (pr-str result))
            (is (= [run-id check-id :browser status]
                   [(:evidence/run observed) (:evidence/check-id observed)
                    (:evidence/source observed) (:request/status request)]))
            (is (= [:post "/api/groups"] ((juxt :request/method :request/path) request)))
            (is (some? (:request/correlation request)))
            (is (= expected (get-in replay [:ok :replay/verdict])))
            (is (= ["POST"] @visits)))
          (finally (.stop server 0)))))))
