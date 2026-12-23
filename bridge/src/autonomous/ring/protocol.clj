(ns autonomous.ring.protocol
  "The app side of the protocol's HTTP binding (doc/protocol.md) as Ring:
   one POST endpoint through which a bridge reaches this process's declared
   tools. No nREPL, no socket to hold open.

     (require '[autonomous.ring.protocol :as protocol])

     [\"/autonomous\" {:handler (protocol/handler {:token (System/getenv \"AUTONOMOUS_ENDPOINT_TOKEN\")})}]
     (-> app (protocol/wrap-protocol {:token ..}))          ; plain Ring

     autonomous serve --url https://shop.example/autonomous --token-env AUTONOMOUS_ENDPOINT_TOKEN

   The request names the actor and scopes the bridge stamped on it, so
   whoever may POST here may act as anyone: the token is what makes the
   bridge the only one. {:loopback? true} instead of a :token serves every
   process of this host and nothing beyond it. Never use it behind a reverse
   proxy on the same host: a proxy that adds no forwarding header makes the
   whole network look like this host.

   A browser is never a bridge. A request that is not application/json, or
   that carries an Origin header, is refused, so no web page can reach the
   endpoint through a visitor's browser."
  (:require [autonomous.bridge.auth :as auth]
            [autonomous.domain.answer :as answer]
            [autonomous.mcp.json :as json]
            [autonomous.ring :as ring]
            [autonomous.runtime.registry :as registry]
            [autonomous.runtime.rpc :as rpc]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def default-path "/autonomous")

(def max-body-bytes
  "Longest request body read; a longer one is refused with 413."
  (* 4 1024 1024))

(defn- response
  "L0 Promote: the Ring response carrying Answer `a` as JSON."
  ([status a] (response status a nil))
  ([status a headers]
   {:status  status
    :headers (merge {"Content-Type" "application/json" "Cache-Control" "no-store"} headers)
    :body    (json/write a)}))

(defn- header
  "L0 Promote: the value of header `k` (lower case) of `request`, or nil."
  [request k]
  (some (fn [[n v]] (when (= k (str/lower-case (name n))) v)) (:headers request)))

(defn- json-type?
  "L1 Promote: true when `request` declares a JSON body, parameters aside."
  [request]
  (let [declared (str (header request "content-type"))
        end      (or (str/index-of declared ";") (count declared))]
    (= "application/json" (str/lower-case (str/trim (subs declared 0 end))))))

(defn- bears?
  "L1 Promote: does `request` bear `token`?"
  [token request]
  (answer/ok? (auth/authenticate [(auth/token-entry token "bridge" [:read])]
                                 (auth/bearer (header request "authorization")))))

(defn- local-caller?
  "L1 Promote: true when `request` comes from this host itself: a loopback
   address, and no sign of a reverse proxy that relays someone else."
  [request]
  (boolean (and (ring/loopback-addrs (:remote-addr request))
                (not (header request "x-forwarded-for"))
                (not (header request "forwarded")))))

(def ^:private admission
  "What a request must be to come from the bridge, in the order it is
   checked: [holds? status type message headers], holds? a function of the
   endpoint's token (nil: it has none) and the request."
  [[(fn [_ request] (= :post (:request-method request)))
    405 :bad-request "POST a Request as JSON" {"Allow" "POST"}]
   [(fn [_ request] (nil? (header request "origin")))
    403 :auth/forbidden "a browser may not call this endpoint"]
   [(fn [_ request] (json-type? request))
    415 :bad-request "the content type must be application/json"]
   [(fn [token request] (or (nil? token) (bears? token request)))
    401 :auth/unauthorized "a valid bearer token is required" {"WWW-Authenticate" "Bearer"}]
   [(fn [token request] (or (some? token) (local-caller? request)))
    403 :auth/forbidden "this endpoint serves its own host alone"]])

(defn- caller-refusal
  "L2 Promote: the Ring response refusing `request` for the first thing it must
   be and is not, or nil when it comes from the bridge."
  [token request]
  (some (fn [[holds? status type message headers]]
          (when-not (holds? token request)
            (response status (answer/refusal type message) headers)))
        admission))

(defn- stream-text
  "L0 Collect: the UTF-8 text of `body` (a stream, a file, bytes), or nil past
   the size limit, read no further than one byte beyond it."
  [body]
  (with-open [in (io/input-stream body)]
    (let [bytes (.readNBytes in (inc max-body-bytes))]
      (when (<= (alength bytes) max-body-bytes) (String. bytes "UTF-8")))))

(defn- body-text
  "L1 Collect: the text of the request body, or nil past the size limit. A body
   that middleware above already parsed is written back."
  [request]
  (let [body (:body request)]
    (cond (some? (:body-params request)) (json/write (:body-params request))
          (nil? body)                    ""
          (string? body)                 (when (<= (count body) max-body-bytes) body)
          :else                          (stream-text body))))

(defn- answer-json
  "L3 Boundary: the Answer (JSON data) to Request data `req` from runtime state
   `instance`, or from this process's own when nil."
  [instance req]
  (if instance
    (registry/with-instance instance #(rpc/rpc-json req))
    (rpc/rpc-json req)))

(defn- body-refusal
  "L1 Promote: the Ring response refusing a body: JSON text `text` (nil: too
   much of it) that did not read as `data`; nil when it did."
  [text data]
  (cond
    (nil? text)            (response 413 (answer/refusal :bad-request "the request body is too large"))
    (answer/refused? data) (response 400 (answer/refusal :bad-request "the body must be one JSON value"))))

(defn- respond-to
  "L4 Boundary: the Ring response to `request`, which the bridge sent."
  [instance request]
  (let [text (body-text request)
        data (some-> text json/read-one)]
    (or (body-refusal text data)
        (response 200 (answer-json instance (:ok data))))))

(defn- serve
  "L4 Boundary: the Ring response to `request`."
  [instance token request]
  (or (caller-refusal token request)
      (respond-to instance request)))

(defn- checked-opts
  "L0 Promote: `opts`, or a throw when they name neither a token nor
   :loopback?. A :token given but blank throws too: an unset environment
   variable must not open the endpoint."
  [opts]
  (if (if (contains? opts :token) (not (str/blank? (:token opts))) (true? (:loopback? opts)))
    opts
    (throw (ex-info (str "the protocol endpoint needs a :token (the one given is blank or missing);"
                         " {:loopback? true} without :token serves this host alone")
                    {:autonomous/error :auth/token-blank}))))

(defn handler
  "A Ring handler (sync and async arity) serving the protocol over HTTP.
   opts: :token, the secret the bridge presents, or :loopback? true to serve
   this host alone without one; and :instance, a runtime state from
   autonomous.runtime.registry/instance (default: this process's own, the
   one autonomous.core/reg-tool writes). Throws ex-info without a token and
   without :loopback?, and for a blank token."
  [opts]
  (checked-opts opts)
  (let [token    (:token opts)
        instance (:instance opts)]
    (fn
      ([request] (serve instance token request))
      ([request respond raise]
       (try (respond (serve instance token request))
            (catch Exception e (raise e)))))))

(defn wrap-protocol
  "Middleware: requests to (:path opts, default \"/autonomous\") go to the
   protocol endpoint (`handler`), everything else to `app`."
  [app opts]
  (let [path     (:path opts default-path)
        endpoint (handler opts)]
    (fn
      ([request]
       (if (= path (:uri request)) (endpoint request) (app request)))
      ([request respond raise]
       (if (= path (:uri request))
         (endpoint request respond raise)
         (app request respond raise))))))
