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
   bridge the only one. Without a :token only a loopback caller is served.

   A browser is never a bridge. A request that is not application/json, or
   that carries an Origin header, is refused, so no web page can reach the
   endpoint through a visitor's browser."
  (:require [autonomous.bridge.auth :as auth]
            [autonomous.domain.answer :as answer]
            [autonomous.mcp.http :as mcp-http]
            [autonomous.mcp.json :as json]
            [autonomous.ring :as ring]
            [autonomous.runtime.registry :as registry]
            [autonomous.runtime.rpc :as rpc]
            [clojure.string :as str]))

(def default-path "/autonomous")

(defn- response
  "Promote: the Ring response carrying Answer `a` as JSON."
  ([status a] (response status a nil))
  ([status a headers]
   {:status  status
    :headers (merge {"Content-Type" "application/json" "Cache-Control" "no-store"} headers)
    :body    (json/write a)}))

(defn- header
  "Promote: the value of header `k` (lower case) of `request`, or nil."
  [request k]
  (some (fn [[n v]] (when (= k (str/lower-case (name n))) v)) (:headers request)))

(defn- json-type?
  "Promote: true when `request` declares a JSON body, parameters aside."
  [request]
  (let [declared (str (header request "content-type"))
        end      (or (str/index-of declared ";") (count declared))]
    (= "application/json" (str/lower-case (str/trim (subs declared 0 end))))))

(defn- same-token? [expected presented]
  (answer/ok? (auth/authenticate [(auth/token-entry expected "bridge" [:read])] presented)))

(defn- local-caller?
  "Promote: true when `request` comes from this host itself: a loopback
   address, and no sign of a reverse proxy that relays someone else."
  [request]
  (boolean (and (ring/loopback-addrs (:remote-addr request))
                (not (header request "x-forwarded-for"))
                (not (header request "forwarded")))))

(defn- caller-refusal
  "Promote: the Ring response refusing `request`, or nil when it comes from
   the bridge: a POST of JSON, from no browser, bearing `token` (or from
   this host when there is none)."
  [token request]
  (let [refused (fn [status type message & [headers]]
                  (response status (answer/refusal type message) headers))]
    (cond
      (not= :post (:request-method request))
      (refused 405 :bad-request "POST a Request as JSON" {"Allow" "POST"})

      (header request "origin")
      (refused 403 :auth/forbidden "a browser may not call this endpoint")

      (not (json-type? request))
      (refused 415 :bad-request "the content type must be application/json")

      (and token (not (same-token? token (auth/bearer (header request "authorization")))))
      (refused 401 :auth/unauthorized "a valid bearer token is required" {"WWW-Authenticate" "Bearer"})

      (and (nil? token) (not (local-caller? request)))
      (refused 403 :auth/forbidden "configure a :token to serve a bridge beyond loopback"))))

(defn- body-text
  "Collect: the text of the request body, or nil past the size limit. A body
   that middleware above already parsed is written back."
  [request]
  (let [body (:body request)
        text (cond (some? (:body-params request)) (json/write (:body-params request))
                   (nil? body)                    ""
                   (string? body)                 body
                   :else                          (slurp body))]
    (when (<= (count text) mcp-http/max-body-bytes) text)))

(defn- answer-json
  "Boundary: the Answer (JSON data) to Request data `req` from runtime state
   `instance`, or from this process's own when nil."
  [instance req]
  (if instance
    (registry/with-instance instance #(rpc/rpc-json req))
    (rpc/rpc-json req)))

(defn- serve
  "Boundary: the Ring response to `request`."
  [instance token request]
  (or (caller-refusal token request)
      (let [text (body-text request)
            data (when text (try (answer/ok (json/read-data text))
                                 (catch Exception _not-json nil)))]
        (cond
          (nil? text) (response 413 (answer/refusal :bad-request "the request body is too large"))
          (nil? data) (response 400 (answer/refusal :bad-request "the body is not JSON"))
          :else       (response 200 (answer-json instance (:ok data)))))))

(defn handler
  "A Ring handler (sync and async arity) serving the protocol over HTTP.
   opts: :token, the secret the bridge presents, and :instance, a runtime
   state from autonomous.runtime.registry/instance (default: this process's
   own, the one autonomous.core/reg-tool writes). Throws ex-info for a
   :token that is given but blank: an unset environment variable must not
   open the endpoint."
  [opts]
  (when (and (contains? opts :token) (str/blank? (:token opts)))
    (throw (ex-info "the protocol endpoint's :token is blank: set it, or leave :token out to serve loopback only"
                    {:autonomous/error :auth/token-blank})))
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
