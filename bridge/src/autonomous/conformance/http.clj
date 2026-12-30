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
            [autonomous.conformance.pattern :as pattern]
            [autonomous.conformance.report :as report]
            [autonomous.domain.answer :as answer]
            [autonomous.mcp.json :as json]
            [clojure.string :as str]))

(def ^:private error-answer
  {"error" {"type" {"$type" "string"} "message" {"$type" "string"}}})

(defn- overlaid
  "L0 Promote: `headers` with those of `own`; one that is null is left out."
  [headers own]
  (reduce-kv (fn [hs k v] (if (nil? v) (dissoc hs k) (assoc hs k v))) headers own))

(defn- worded
  "L0 Promote: `headers` with `scheme` for the word before the token; as they
   are when `scheme` is nil."
  [headers scheme]
  (if (and scheme (get headers "authorization"))
    (update headers "authorization" #(str scheme (subs % (str/index-of % " "))))
    headers))

(defn case-request
  "L1 Promote: the HTTP request of case `c` to `target`, `auth` the headers a
   good request authenticates with."
  [target auth c]
  (let [good   (protocol/http-request target auth {:op :ping})
        method (get c "method" "POST")]
    (assoc good
           :method  method
           :headers (-> (:headers good) (worded (get c "scheme")) (overlaid (get c "headers" {})))
           :body    (when (= "POST" method) (get c "body" (:body good))))))

(defn- reply-problem
  "L1 Promote: nil when `reply`, an Answer of {:status :body}, is what case
   `c` expects, else the first difference."
  [c {:keys [ok error]}]
  (if error
    {:path ["status"] :expected (get c "status") :actual (:message error)}
    (or (pattern/problem {} ["status"] (get c "status") (:status ok))
        (pattern/problem {} ["body"] (get c "expect" error-answer)
                         (:ok (json/read-one (str (:body ok))))))))

(defn- applicable?
  "L0 Promote: false when case `c` is about an endpoint with a token and this
   one has none, or the other way round."
  [auth c]
  (case (get c "needs")
    "token"    (boolean (seq auth))
    "no-token" (empty? auth)
    true))

(defn- told
  "L0 Promote: what a report says case `c` sent: never the headers of
   `request` itself, which hold the token."
  [c request]
  (cond-> {:method (:method request) :headers (get c "headers" {}) :body (:body request)}
    (get c "scheme") (assoc :scheme (get c "scheme"))))

(defn- run-case
  "L3 Boundary: the CaseRow of case `c` asked of `target` through
   `exchange!`."
  [exchange! target auth c]
  (let [request (case-request target auth c)
        reply   (exchange! request)
        p       (reply-problem c reply)]
    (cond-> {:id (get c "id") :says (get c "says") :status (if p :failed :passed)}
      p (assoc :step 0 :problem p :request (told c request) :answer (:ok reply)))))

(defn run-http
  "L4 Boundary: the Row of level http of the endpoint `target` names, asked
   with the identity headers `auth`; cases about the token are left out when
   `auth` holds none, those about an endpoint without one when it does."
  [exchange! target auth suite]
  (report/row "http" (into [] (comp (filter #(applicable? auth %))
                                    (map #(run-case exchange! target auth %)))
                           (get-in suite ["http" "cases"]))))

(defn judge
  "L4 Boundary: Ok of the Row of :protocol target `target`, or the refusal of
   its credential."
  [target suite]
  (answer/let-answer [auth (http/identity target (http/default-credential-source target) {})]
    (answer/ok (run-http #(port/-request! (or (:http/client target) (http/default-client)) %) target auth suite))))
