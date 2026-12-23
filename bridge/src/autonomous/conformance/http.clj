(ns autonomous.conformance.http
  "Conformance of the protocol's HTTP binding: what an endpoint must refuse
   before a Request is read. The cases are the \"http\" member of
   conformance.json; the rest of the suite runs through a channel and is
   blind to them, since the bridge only ever sends a good exchange.

   `exchange!` is (fn [http-request] Answer of {:status :body}), the
   -request! of an IHttpClient."
  (:require [autonomous.bridge.http :as http]
            [autonomous.bridge.port :as port]
            [autonomous.bridge.protocol :as protocol]
            [autonomous.conformance :as conformance]
            [autonomous.domain.answer :as answer]
            [autonomous.mcp.json :as json]))

(def ^:private error-answer
  {"error" {"type" {"$type" "string"} "message" {"$type" "string"}}})

(defn case-request
  "Promote: the HTTP request of case `c` to `target`, `auth` the headers a
   good request authenticates with."
  [target auth c]
  (let [good    (protocol/http-request target auth {:op :ping})
        method  (get c "method" "POST")
        headers (reduce-kv (fn [hs k v] (if (nil? v) (dissoc hs k) (assoc hs k v)))
                           (:headers good) (get c "headers" {}))]
    (assoc good :method method :headers headers
           :body (when (= "POST" method) (get c "body" (:body good))))))

(defn- reply-problem
  "Promote: nil when `reply`, an Answer of {:status :body}, is what case `c`
   expects, else the first difference."
  [c reply]
  (let [{:keys [status body]} (:ok reply)
        data (try (json/read-data (str body)) (catch Exception _not-json nil))]
    (if (answer/refused? reply)
      {:path ["status"] :expected (get c "status") :actual (get-in reply [:error :message])}
      (or (conformance/problem {} ["status"] (get c "status") status)
          (conformance/problem {} ["body"] (get c "expect" error-answer) data)))))

(defn- applicable?
  "Promote: false when case `c` is about an endpoint with a token and this one
   has none, or the other way round."
  [auth c]
  (case (get c "needs")
    "token"    (boolean (seq auth))
    "no-token" (empty? auth)
    true))

(defn- run-case [exchange! target auth c]
  (let [request (case-request target auth c)
        reply   (exchange! request)
        head    {:id (get c "id") :says (get c "says")}]
    (if-let [p (reply-problem c reply)]
      (assoc head :status :failed :step 0 :problem p
             ;; never the headers: they hold the token
             :request {:method (:method request) :headers (get c "headers" {}) :body (:body request)}
             :answer (:ok reply))
      (assoc head :status :passed))))

(defn run-http
  "Boundary: the report row {:level \"http\" :status :cases} of the endpoint
   `target` names, asked with the identity headers `auth`; cases about the
   token are left out when `auth` holds none, those about an endpoint
   without one when it does."
  [exchange! target auth suite]
  (let [cases (filter #(applicable? auth %) (get-in suite ["http" "cases"]))
        rows  (mapv #(run-case exchange! target auth %) cases)]
    {:level "http" :cases rows
     :status (if (and (seq rows) (every? #(= :passed (:status %)) rows)) :passed :failed)}))

(defn judge
  "Boundary: Ok of the report row of :protocol target `target`, or the
   refusal of its credential."
  [target suite]
  (answer/let-answer [auth (http/identity target (http/default-credential-source target) {})]
    (answer/ok (run-http #(port/-request! (or (:http/client target) (http/default-client)) %) target auth suite))))
