(ns autonomous.protobuf.invoke
  "The :protobuf/method Codec and its host port: how a derived protobuf
   tool carries a call to the service.

     args --encode--> call --host--> raw --decode--> Answer

   Two hosts, chosen by the tool's client options:
   - in process: :handlers {\"pkg.Service/Method\" (fn [request-map grant]
     response-map)} is called with the decoded args;
   - Connect unary over HTTP: POST {base-url}/{pkg.Service}/{Method}, with
     content-type application/json and connect-protocol-version: 1, the JSON
     body keyed by jsonName.

   An error body {code message details} becomes a refusal typed
   :protobuf/<code>; a transport failure or a non-JSON error is
   :protobuf/unreachable or :protobuf/http-error.

   Both ports are total: encode, host and decode never throw. The default
   HTTP fn is autonomous.openapi.http/request!, the ring-style exchange
   helper the OpenAPI source already uses, shared rather than copied."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.mcp.json :as json]
            [autonomous.protobuf.derive :as derive]
            [autonomous.spi :as spi]
            [clojure.string :as str]))

;; -----------------------------------------------------------------------------
;; Identity ports

(defn bearer
  "L1 Promote: an identity port that sends `token-fn`'s token for the grant
   as a bearer: (bearer (fn [grant] token)). No token, request unchanged."
  [token-fn]
  (fn [grant req]
    (if-let [t (token-fn grant)]
      (assoc-in req [:headers "authorization"] (str "Bearer " t))
      req)))

(defn persona-headers
  "L1 Promote: an identity port that adds `headers-fn`'s headers for the
   grant (an Envoy-trusted persona header, for instance)."
  [headers-fn]
  (fn [grant req] (update req :headers merge (headers-fn grant))))

;; -----------------------------------------------------------------------------
;; Connect over HTTP

(defn default-http
  "L3 Boundary: the HTTP fn used when a tool names none:
   autonomous.openapi.http/request!, resolved lazily so pure users never
   load it. A value that is not a ring-style response becomes {:error e}."
  [req]
  (let [f (try (requiring-resolve 'autonomous.openapi.http/request!)
               (catch #?(:cljs :default :default Exception) _ nil))]
    (if f
      (f req)
      {:error (ex-info "no HTTP fn available; pass :http" {})})))

(defn connect-url
  "L1 Promote: the Connect unary URL of method info `m` at `base-url`:
   {base-url}/{pkg.Service}/{Method}, no doubled slash."
  [base-url m]
  (str (str/replace (str base-url) #"/+$" "") "/" (:service m) "/" (:method m)))

(defn connect-request
  "L1 Promote: the ring-style Connect unary request of method `m` with
   decoded `args` at `base-url`: POST, JSON body keyed by jsonName,
   connect-protocol-version 1."
  [base-url m args]
  {:method  :post
   :url     (connect-url base-url m)
   :headers {"content-type"             "application/json"
             "accept"                   "application/json"
             "connect-protocol-version" "1"}
   :body    (json/write (or args {}))})

(defn- header [headers k]
  (some (fn [[hk v]]
          (when (= k (str/lower-case (name hk))) (if (sequential? v) (first v) v)))
        headers))

(defn- json-type? [ct]
  (let [ct (str/lower-case (str ct))]
    (or (str/includes? ct "application/json") (str/includes? ct "+json"))))

(defn- parsed-body
  "L1 Promote: {:kind :value :value v} of response body `body` when it is
   JSON, {:kind :bad-json :cause c} when the content type says JSON and it
   is not. Keys stay strings, as Connect writes them."
  [{:keys [headers body]}]
  (cond
    (not (string? body)) {:kind :value :value body}
    (str/blank? body)    {:kind :value :value nil}
    (json-type? (header headers "content-type"))
    (try {:kind :value :value (json/read-data body)}
         (catch #?(:cljs :default :default Exception) e
           {:kind :bad-json :cause (ex-message e)}))
    :else {:kind :value :value body}))

(defn- keyword-keys
  "L1 Promote: JSON data `v` as keyword-keyed args, object keys keywords at
   every level."
  [v]
  (cond
    (map? v)  (into {} (map (fn [[k x]] [(keyword k) (keyword-keys x)])) v)
    (coll? v) (mapv keyword-keys v)
    :else     v))

(defn- code-slug
  "L1 Promote: Connect error code `c` as the keyword-suffix spelling
   :protobuf/<code> takes: non-alphanumerics become _."
  [c]
  (str/replace c #"[^A-Za-z0-9_]" "_"))

(defn- refusal-type
  "L1 Promote: the refusal type of Connect error code `code` and HTTP
   `status`: :protobuf/<code> when the body names one, else the status
   class."
  [code status]
  (cond
    (and (string? code) (not (str/blank? code))) (keyword "protobuf" (code-slug code))
    (and (int? status) (<= 500 status))          :protobuf/server-error
    (int? status)                                :protobuf/http-error
    :else                                        :protobuf/unreachable))

(defn- error-message
  "L1 Promote: the message of Connect error body `v` or of HTTP `status`."
  [v status]
  (or (when (map? v) (some-> (get v "message") str not-empty))
      (when (string? v) (some-> v str/blank? not (subs v 0 (min 300 (count v)))))
      (str "HTTP " status)))

(defn- error-data
  "L1 Promote: the refusal data of Connect error body `v` and `status`:
   the code, message and details the server sent."
  [v status]
  (cond-> {:status status}
    (map? v) (assoc :code (get v "code")
                    :message (get v "message")
                    :details (get v "details"))))

(defn http-answer
  "L2 Pipeline: the Answer of ring-style HTTP `response` for method `m`: a
   2xx with JSON is Ok of the keyword-keyed body; a 2xx whose body is not
   JSON is :protobuf/bad-response; anything else a refusal typed
   :protobuf/<code> from the error body's code."
  [m response]
  (if (or (:error response) (not (int? (:status response))))
    (answer/refusal :protobuf/unreachable
                    (str (:name m) ": no HTTP response ("
                         (or (some-> (:error response) ex-message)
                             (some-> (:error response) type str)
                             "no status")
                         ")"))
    (let [status (:status response)
          parsed (parsed-body response)
          v      (:value parsed)]
      (if (<= 200 status 299)
        (if (= :bad-json (:kind parsed))
          (answer/refusal :protobuf/bad-response
                          (str (:name m) " answered " status " with malformed JSON")
                          {:status status :cause (:cause parsed)})
          (answer/ok (keyword-keys v)))
        (let [code (when (map? v) (get v "code"))]
          (answer/refusal (refusal-type code status)
                          (str (:name m) ": " (error-message v status))
                          (error-data v status)))))))

;; -----------------------------------------------------------------------------
;; The host port

(defn- handler-of
  "L1 Promote: the :handlers fn of `tool` for its method, or nil."
  [tool]
  (get-in tool [:protobuf/client :handlers (get-in tool [:protobuf/method :name])]))

(defn- request-of
  "L1 Promote: the signed Connect request of `tool` with `args`, or nil
   when the tool has no :base-url."
  [tool client args grant]
  (when-let [base (:base-url client)]
    (let [req (connect-request base (:protobuf/method tool) args)]
      (if-let [p (:principal client)] (p grant req) req))))

(defn- host-call
  "L3 Boundary: run the call for `tool` with `args` and `grant`: the
   handler when there is one, else the HTTP fn. Answers the raw result
   `decode` reads, never throws."
  [tool args grant]
  (let [client (:protobuf/client tool)]
    (try
      (if-let [h (handler-of tool)]
        {:source :handler :value (h args grant)}
        (if-let [req (request-of tool client args grant)]
          {:source :http :response ((or (:http client) default-http) req)}
          {:source :unaddressable}))
      (catch #?(:cljs :default :default Throwable) e
        {:source :error :error e}))))

(defn decode
  "L2 Pipeline: the Answer of raw host result `raw` for tool `tool`."
  [tool raw]
  (let [m (:protobuf/method tool)]
    (case (:source raw)
      :handler       (answer/ok (:value raw))
      :http          (http-answer m (:response raw))
      :error         (answer/refusal :protobuf/unreachable
                                     (str (:name m) ": " (or (some-> (:error raw) ex-message)
                                                             "the host threw")))
      :unaddressable (answer/refusal :protobuf/no-base-url
                                     (str (:name m) ": no :base-url and no :handlers entry; say how to call the method"))
      (answer/refusal :protobuf/decode-failed (str (:name m) ": unknown host result")))))

(defn- client-of
  "L1 Promote: Ok of the tool's client options when they say how to call
   the method (a handler for it, or a base url), else :protobuf/no-base-url."
  [tool]
  (let [client (:protobuf/client tool)]
    (if (or (:base-url client) (handler-of tool))
      (answer/ok client)
      (answer/refusal :protobuf/no-base-url
                      (str (get-in tool [:protobuf/method :name])
                           ": no :base-url and no :handlers entry; say how to call the method")))))

(def codec
  "The autonomous.spi Codec of a derived protobuf tool: :encode checks the
   client options and answers the call to make, :decode turns the host's
   raw result into an Answer. Both total."
  {:encode (fn [tool args]
             (answer/let-answer [_client (client-of tool)]
               (answer/ok {:method (:protobuf/method tool)
                           :args args})))
   :decode (fn [tool raw]
             (if (and (map? raw) (contains? raw :source))
               (decode tool raw)
               (answer/refusal :protobuf/bad-host-result
                               (str (get-in tool [:protobuf/method :name])
                                    ": the host answered something that is not a host result"))))})

(defn host
  "L3 Boundary: the adapter's :invoke port: run encoded call `input` of
   `tool` for `grant` and answer Ok of the raw result `codec` decodes."
  [tool input grant]
  (answer/ok (host-call tool (:args input) grant)))

(defn call
  "L2 Pipeline: Answer of calling derived tool `tool` with decoded `args`
   for `grant`, the pure pipeline over the host port. Never throws."
  [tool args grant]
  (answer/bind (client-of tool)
               (fn [_]
                 (decode tool (host-call tool args grant)))))
