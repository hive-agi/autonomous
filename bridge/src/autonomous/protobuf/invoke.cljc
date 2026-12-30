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
   :protobuf/unreachable or :protobuf/http-error. What a handler throws
   becomes the refusal any other tool's exception becomes
   (answer/from-exception), and a handler may answer an Answer of its own
   marked with answer/complete.

   Both ports are total: encode, host and decode never throw. The identity
   ports and the default HTTP fn are the OpenAPI source's, shared rather
   than copied."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.mcp.json :as json]
            [autonomous.openapi.invoke :as openapi]
            [clojure.string :as str]))

;; -----------------------------------------------------------------------------
;; Identity ports

(def bearer
  "The identity port of a bearer token: (bearer (fn [grant] token)). See
   autonomous.openapi.invoke/bearer."
  openapi/bearer)

(def persona-headers
  "The identity port of trusted headers: (persona-headers (fn [grant]
   {header value})). See autonomous.openapi.invoke/persona-headers."
  openapi/persona-headers)

;; -----------------------------------------------------------------------------
;; Connect over HTTP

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

(defn- header
  "L1 Promote: the first value of header `k` (lower case) in `headers`,
   whatever the case of its name, or nil."
  [headers k]
  (some (fn [[hk v]]
          (when (= k (str/lower-case (name hk))) (if (sequential? v) (first v) v)))
        headers))

(defn- json-type?
  "L1 Promote: true when content type `ct` is JSON."
  [ct]
  (let [ct (str/lower-case (str ct))]
    (or (str/includes? ct "application/json") (str/includes? ct "+json"))))

(defn- parsed-json
  "L1 Promote: {:value v} of JSON text `body`, {:value body :cause c} when
   it is malformed."
  [body]
  (try {:value (json/read-data body)}
       (catch #?(:cljs :default :default Exception) e
         {:value body :cause (ex-message e)})))

(defn- parsed-body
  "L1 Promote: {:value v} of a response body that is JSON or empty,
   {:value body :cause c} when it is not: malformed, or of another content
   type (a proxy's login page). Keys stay strings, as Connect writes them."
  [{:keys [headers body]}]
  (let [ct (header headers "content-type")]
    (cond
      (not (string? body)) {:value body}
      (str/blank? body)    {:value nil}
      (json-type? ct)      (parsed-json body)
      :else                {:value body :cause (str "content type " (or ct "missing"))})))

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
    (<= 500 status)                              :protobuf/server-error
    :else                                        :protobuf/http-error))

(defn- error-message
  "L1 Promote: the message of Connect error body `v` or of HTTP `status`."
  [v status]
  (or (when (map? v) (some-> (get v "message") str not-empty))
      (when (and (string? v) (not (str/blank? v))) (subs v 0 (min 300 (count v))))
      (str "HTTP " status)))

(defn- error-data
  "L1 Promote: the refusal data of Connect error body `v` and `status`:
   the code, message and details the server sent."
  [v status]
  (cond-> {:status status}
    (map? v) (assoc :code (get v "code")
                    :message (get v "message")
                    :details (get v "details"))))

(defn- no-response
  "L1 Promote: the refusal of a call of method `m` that got no HTTP
   response, with what `error` says of it."
  [m error]
  (answer/refusal :protobuf/unreachable
                  (str (:name m) ": no HTTP response ("
                       (or (some-> error ex-message) (some-> error type str) "no status")
                       ")")))

(defn- success-answer
  "L1 Promote: the Answer of a 2xx of method `m`: Ok of its body, or a
   refusal when the body is not JSON."
  [m status {:keys [value cause]}]
  (if cause
    (answer/refusal :protobuf/bad-response
                    (str (:name m) " answered " status " with a body that is not JSON")
                    {:status status :cause cause})
    (answer/ok (keyword-keys value))))

(defn- error-refusal
  "L1 Promote: the refusal a response of method `m` outside 2xx is."
  [m status {:keys [value]}]
  (answer/refusal (refusal-type (when (map? value) (get value "code")) status)
                  (str (:name m) ": " (error-message value status))
                  (error-data value status)))

(defn http-answer
  "L2 Pipeline: the Answer of ring-style HTTP `response` for method `m`: a
   2xx with JSON is Ok of the keyword-keyed body; a 2xx whose body is not
   JSON is :protobuf/bad-response; anything else a refusal typed
   :protobuf/<code> from the error body's code."
  [m response]
  (let [status (:status response)
        error  (:error response)]
    (cond
      (or error (not (int? status))) (no-response m error)
      (<= 200 status 299)            (success-answer m status (parsed-body response))
      :else                          (error-refusal m status (parsed-body response)))))

;; -----------------------------------------------------------------------------
;; The host port
;;
;; A host result says by :source where it comes from, a closed set:
;; :handler :value, :threw :error (by the handler), :http :response,
;; :error :error (by the HTTP side) and :unaddressable.

(defn- handler-of
  "L1 Promote: the :handlers fn of `tool` for its method, or nil."
  [tool]
  (get-in tool [:protobuf/client :handlers (get-in tool [:protobuf/method :name])]))

(defn- request-of
  "L1 Promote: the signed Connect request of `tool` with `args`, or nil
   when the tool has no :base-url."
  [{:protobuf/keys [client method]} args grant]
  (when-let [base (:base-url client)]
    (let [req (connect-request base method args)]
      (if-let [p (:principal client)] (p grant req) req))))

(defn- attempt
  "L3 Boundary: what `f` answers, or the host result of `source` with what it
   throws."
  [source f]
  (try (f)
       (catch #?(:cljs :default :default Throwable) e
         {:source source :error e})))

(defn- handle
  "L3 Boundary: the host result of calling `handler` in process."
  [handler args grant]
  (attempt :threw (fn [] {:source :handler :value (handler args grant)})))

(defn- exchange
  "L3 Boundary: the host result of sending the request of `tool`."
  [tool args grant]
  (let [http (or (get-in tool [:protobuf/client :http]) openapi/default-http)]
    (attempt :error
             (fn []
               (if-let [req (request-of tool args grant)]
                 {:source :http :response (http req)}
                 {:source :unaddressable})))))

(defn- host-call
  "L3 Boundary: run the call for `tool` with `args` and `grant`: the
   handler when there is one, else the HTTP fn. Answers the host result
   `decode` reads, never throws."
  [tool args grant]
  (if-let [handler (handler-of tool)]
    (handle handler args grant)
    (exchange tool args grant)))

;; -----------------------------------------------------------------------------
;; The codec

(defn- method-name
  "L1 Promote: full name of the method `tool` calls."
  [tool]
  (get-in tool [:protobuf/method :name]))

(defn- no-address
  "L1 Promote: the refusal of `tool` when nothing says how to call it."
  [tool]
  (answer/refusal :protobuf/no-base-url
                  (str (method-name tool)
                       ": no :base-url and no :handlers entry; say how to call the method")))

(defn- handler-answer
  "L1 Promote: the Answer of a handler's `value`: its own when it is one
   marked complete, else Ok of the value."
  [value]
  (if (answer/complete? value) value (answer/ok value)))

(defn- unreachable
  "L1 Promote: the refusal of `tool` when sending threw `error`."
  [tool error]
  (answer/refusal :protobuf/unreachable
                  (str (method-name tool) ": " (or (some-> error ex-message) "the host threw"))))

(defn decode
  "L2 Pipeline: the Answer of host result `raw` for tool `tool`."
  [tool {:keys [source value response error]}]
  (case source
    :handler       (handler-answer value)
    :threw         (answer/from-exception error)
    :http          (http-answer (:protobuf/method tool) response)
    :error         (unreachable tool error)
    :unaddressable (no-address tool)
    (answer/refusal :protobuf/decode-failed (str (method-name tool) ": unknown host result"))))

(defn- client-of
  "L1 Promote: Ok of the tool's client options when they say how to call
   the method (a handler for it, or a base url), else :protobuf/no-base-url."
  [tool]
  (let [client (:protobuf/client tool)]
    (if (or (:base-url client) (handler-of tool))
      (answer/ok client)
      (no-address tool))))

(defn- encode-call
  "L2 Pipeline: Ok of the call `host` makes for `tool` with `args`, or a
   refusal when the tool says nowhere to make it."
  [tool args]
  (answer/let-answer [_client (client-of tool)]
    (answer/ok {:method (:protobuf/method tool) :args args})))

(defn- decode-result
  "L2 Pipeline: the Answer of `raw`, whatever the host answered."
  [tool raw]
  (if (and (map? raw) (contains? raw :source))
    (decode tool raw)
    (answer/refusal :protobuf/bad-host-result
                    (str (method-name tool)
                         ": the host answered something that is not a host result"))))

(def codec
  "The autonomous.spi Codec of a derived protobuf tool: :encode checks the
   client options and answers the call to make, :decode turns the host's
   raw result into an Answer. Both total."
  {:encode encode-call
   :decode decode-result})

(defn host
  "L3 Boundary: the adapter's :invoke port: run encoded call `input` of
   `tool` for `grant` and answer Ok of the raw result `codec` decodes."
  [tool input grant]
  (answer/ok (host-call tool (:args input) grant)))

(defn call
  "L2 Pipeline: Answer of calling derived tool `tool` with decoded `args`
   for `grant`, the pure pipeline over the host port. Never throws."
  [tool args grant]
  (answer/let-answer [_client (client-of tool)]
    (decode tool (host-call tool args grant))))
