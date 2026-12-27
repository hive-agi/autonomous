(ns autonomous.agent.mcp
  "The agent's MCP client: a value implementing
   propolis.mcp.ports/IMcpToolCatalog and IMcpToolCaller over streamable
   HTTP (MCP revision 2025-06-18).

   Two transports share one protocol implementation (this namespace):
     over-http  {:url :headers :timeout-ms}      the JDK HttpClient
     over-ring  the Ring handler of the same process, called directly
                ({:handler f :uri \"/mcp\" :headers {..}})

   Both accept the MCP server map an editor sends in session/new
   ({:type \"http\" :name n :url u :headers [{:name :value}]}). Only http and
   https urls are accepted; redirects are never followed, so a server cannot
   send the agent's credentials to another host.

   Protocol: initialize (2025-06-18), Mcp-Session-Id, notifications/
   initialized, tools/list (following nextCursor), tools/call. A 404 on a
   request for a session the server no longer knows initializes once more and
   retries. A response body may be JSON or an SSE stream; the message
   carrying our request id is taken. JSON-RPC errors come back as propolis
   error values; nothing here throws."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [propolis.core.errors :as errors]
            [propolis.mcp.ports :as mcp])
  (:import (java.io ByteArrayInputStream)
           (java.net URI)
           (java.net.http HttpClient HttpClient$Redirect HttpRequest
                            HttpRequest$BodyPublishers HttpResponse
                            HttpResponse$BodyHandlers)
           (java.time Duration)))

(def protocol-version "2025-06-18")

(def default-timeout-ms 60000)

(def client-info {:name "autonomous-agent" :version "0.1.0"})

(defn- keyword-headers
  "Header map (lower-case string keys -> string values) of a server
   configuration: a map, or the ACP NameValue vector [{:name n :value v}]."
  [headers]
  (cond
    (map? headers) (into {} (map (fn [[k v]] [(str/lower-case (name k)) (str v)])) headers)
    (sequential? headers) (into {} (map (fn [{n :name v :value}] [(str/lower-case (str n)) (str v)])) headers)
    :else {}))

(defn- check-url
  "Check url string `url`; answers the url string or a propolis error value
   when it is not http or https."
  [url]
  (let [s (str url)
        u (try (URI. s) (catch Exception _ nil))]
    (if (and u (#{"http" "https"} (str/lower-case (or (.getScheme u) ""))) (.getHost u))
      (str u)
      (errors/error :jsonrpc/invalid-params
                    {:message (str "MCP server url must be an http or https url: " s)}))))

(defn- error-of
  "Propolis error value for a JSON-RPC error object `e`, protocol :mcp."
  [{:keys [code message data]}]
  (let [kind (or (errors/kind-of :mcp code) :jsonrpc/internal-error)]
    (cond-> (errors/error kind {:message (or message "MCP error")})
      (some? data) (assoc :data data))))

(defn- parse-json [s]
  (try (json/read-str s :key-fn keyword) (catch Exception _ nil)))

(defn- sse-messages
  "JSON-RPC messages in an SSE body `s`: each block of data: lines is one
   JSON value."
  [s]
  (into []
        (keep (fn [block]
                (let [payload (->> (str/split-lines block)
                                   (keep #(when (str/starts-with? (str/triml %) "data:")
                                            (subs (str/triml %) 5)))
                                   (map str/trim)
                                   (str/join "\n"))]
                  (when-not (str/blank? payload) (parse-json payload)))))
        (re-seq #"(?ms)^(?:data:[^\n]*\n?)+" (str s))))

(defn- take-message
  "The JSON-RPC message answering request `id` in response body `body` (JSON
   or SSE)."
  [body id]
  (let [trimmed (str/trim (str body))]
    (cond
      (str/blank? trimmed) nil

      (or (str/starts-with? trimmed "data:")
          (str/starts-with? trimmed "event:")
          (str/starts-with? trimmed ":"))
      (some #(when (= (:id %) id) %) (sse-messages body))

      :else
      (let [m (parse-json trimmed)]
        (when (and (map? m) (= (:id m) id)) m)))))

(defn- http-send
  "POST `body` to `url` with JDK HttpClient `client`; answers
   {:status :headers :body}, or {:status nil :error message} on a transport
   failure. Redirects are never followed."
  [^HttpClient client url headers body timeout-ms]
  (try
    (let [b (-> (HttpRequest/newBuilder (URI/create url))
                (.timeout (Duration/ofMillis (long timeout-ms)))
                (.method "POST" (HttpRequest$BodyPublishers/ofString body)))]
      (doseq [[k v] headers] (.header b (str k) (str v)))
      (let [resp (.send client (.build b) (HttpResponse$BodyHandlers/ofString))
            hs (into {} (map (fn [[k vs]] [(str/lower-case k) (str/join "," vs)]))
                     (.map (.headers ^HttpResponse resp)))]
        {:status (.statusCode resp) :headers hs :body (.body resp)}))
    (catch Exception e
      {:status nil :headers {} :error (or (ex-message e) (.getName (class e)))})))

(defn- make-client
  ^HttpClient [connect-ms]
  (-> (HttpClient/newBuilder)
      (.connectTimeout (Duration/ofMillis (long connect-ms)))
      (.followRedirects HttpClient$Redirect/NEVER)
      (.build)))

;; ===========================================================================
;; Transports

(defn- http-transport
  "Transport map over JDK HttpClient for cfg {:url :headers :timeout-ms}."
  [{:keys [url headers timeout-ms]}]
  (let [timeout (or timeout-ms default-timeout-ms)
        client (make-client (min timeout default-timeout-ms))
        base (keyword-headers headers)]
    {:url url
     :send! (fn [hdrs body]
              (http-send client url (merge base hdrs) body timeout))}))

(defn- ring-transport
  "Transport map over a Ring handler `handler` in the same process."
  [{:keys [handler uri headers]}]
  (let [base (keyword-headers headers)
        path (or uri "/mcp")]
    {:url (str "ring://autonomous" path)
     :send! (fn [hdrs body]
              (try
                (let [hs (merge {"content-type" "application/json"
                                 "accept" "application/json, text/event-stream"}
                                base hdrs)
                      resp (handler {:request-method :post
                                     :uri path
                                     :scheme :http
                                     :server-name "autonomous"
                                     :server-port 0
                                     :remote-addr "127.0.0.1"
                                     :protocol "HTTP/1.1"
                                     :headers hs
                                     :body (ByteArrayInputStream. (.getBytes ^String body "UTF-8"))})
                      rheaders (into {} (map (fn [[k v]] [(str/lower-case (name k)) (str v)]))
                                     (:headers resp))
                      b (:body resp)
                      b (cond (string? b) b
                              (nil? b) ""
                              (bytes? b) (String. ^bytes b "UTF-8")
                              :else (slurp b))]
                  {:status (:status resp) :headers rheaders :body b})
                (catch Throwable e
                  {:status nil :headers {} :error (or (ex-message e) (.getName (class e)))})))}))

;; ===========================================================================
;; Session protocol

(defn- envelope [id method params]
  (cond-> {:jsonrpc "2.0" :method method}
    (some? id) (assoc :id id)
    (some? params) (assoc :params params)))

(defn- post!
  "POST JSON-RPC `msg` through `transport`; answers a response map or a
   propolis error value (transport failure: no status)."
  [{:keys [send!]} headers msg]
  (send! headers (json/write-str msg)))

(defn- initialize!
  "Run initialize then notifications/initialized on `transport`. Answers
   {:sid s :protocol p} or a propolis error value. `next-id` is a 0-arity fn
   returning fresh request ids."
  [transport next-id]
  (let [id (next-id)
        r (post! transport {} (envelope id "initialize"
                                        {:protocolVersion protocol-version
                                         :capabilities {}
                                         :clientInfo client-info}))]
    (cond
      (nil? (:status r))
      (errors/error :jsonrpc/internal-error {:message (str "MCP transport failure: " (:error r))})

      (not (<= 200 (:status r) 299))
      (errors/error :jsonrpc/internal-error {:message (str "MCP initialize answered HTTP " (:status r))})

      :else
      (let [m (take-message (:body r) id)]
        (cond
          (nil? m)
          (errors/error :jsonrpc/internal-error {:message "MCP initialize answered no JSON-RPC message"})

          (some? (:error m))
          (error-of (:error m))

          :else
          (let [sid (get (:headers r) "mcp-session-id")
                init-msg (envelope nil "notifications/initialized" {})
                nr (post! transport (cond-> {"mcp-protocol-version" protocol-version}
                                      sid (assoc "mcp-session-id" sid))
                          init-msg)]
            (if (and (some? (:status nr)) (<= 200 (:status nr) 299))
              {:sid sid :protocol (get (:headers r) "mcp-protocol-version")}
              (errors/error :jsonrpc/internal-error
                            {:message (str "MCP notifications/initialized failed: "
                                           (or (:status nr) (:error nr)))}))))))))

(defn- ensure-session
  "The current session map of `server`, initializing once when absent.
   Answers the session map or a propolis error value. Call under lock."
  [{:keys [transport session next-id]}]
  (or @session
      (let [r (initialize! transport next-id)]
        (if (errors/error? r) r (reset! session r)))))

(defn- request-once
  "One JSON-RPC request `method`/`params` on current session `sess`. Answers
   {:ok result} | {:not-found} (404: the session is gone) | error value."
  [{:keys [transport next-id]} sess method params]
  (let [id (next-id)
        hdrs (cond-> {"mcp-protocol-version" protocol-version}
               (:sid sess) (assoc "mcp-session-id" (:sid sess)))
        r (post! transport hdrs (envelope id method (or params {})))]
    (cond
      (nil? (:status r))
      (errors/error :jsonrpc/internal-error {:message (str "MCP transport failure: " (:error r))})

      (= 404 (:status r))
      {:not-found true}

      (not (<= 200 (:status r) 299))
      (errors/error :jsonrpc/internal-error {:message (str "MCP " method " answered HTTP " (:status r))})

      :else
      (let [m (take-message (:body r) id)]
        (cond
          (nil? m) (errors/error :jsonrpc/internal-error {:message (str "MCP " method " answered no message for id " id)})
          (some? (:error m)) (error-of (:error m))
          :else {:ok (:result m)})))))

(defn- rpc
  "JSON-RPC request `method`/`params` on `server`, with one re-initialize
   when a request for an existing session answers 404."
  [server method params]
  ;; the lock lives in the record, one per server, so concurrent callers on one
  ;; server share it; clj-kondo cannot see that from the locking form alone
  (locking (:lock server)
    (let [sess (ensure-session server)]
      (if (errors/error? sess)
        sess
        (let [r (request-once server sess method params)]
          (if (:not-found r)
            (do (reset! (:session server) nil)
                (let [sess2 (ensure-session server)]
                  (if (errors/error? sess2)
                    sess2
                    (let [r2 (request-once server sess2 method params)]
                      (if (:ok r2) (:ok r2) r2)))))
            (if (:ok r) (:ok r) r)))))))

(defn- list-all-tools [server cursor acc]
  (let [r (rpc server "tools/list" (cond-> {} cursor (assoc :cursor cursor)))]
    (if (errors/error? r)
      r
      (let [acc (into acc (:tools r))]
        (if-let [nc (:nextCursor r)]
          (list-all-tools server nc acc)
          {:tools (vec acc)})))))

(defrecord Server [transport session next-id lock]
  mcp/IMcpToolCatalog
  (list-tools [this req]
    (list-all-tools this (:cursor req) []))
  mcp/IMcpToolCaller
  (call-tool [this req]
    (rpc this "tools/call" {:name (:name req) :arguments (or (:arguments req) {})})))

(defn- secure-server
  [transport]
  (let [lock (Object.)
        id-counter (atom 0)
        session (atom nil)
        next-id #(swap! id-counter inc)
        s (->Server transport session next-id lock)]
    s))

(defn over-http
  "MCP server over streamable HTTP with the JDK client.
   cfg: {:url string, :headers map-or-NameValue-vector, :timeout-ms n}; an
   ACP MCP server map ({:type \"http\" :name :url :headers}) is accepted too.
   Answers the server value, or a propolis error value when the type, the url
   or a header is not supported."
  [{:keys [type name url headers timeout-ms]}]
  (let [u (check-url url)]
    (cond
      (and type (not= type "http"))
      (errors/error :jsonrpc/invalid-params
                    {:message (str "MCP server " name " has type " type "; this agent speaks streamable http only")})

      (errors/error? u) u

      :else
      (secure-server (http-transport {:url u :headers headers :timeout-ms timeout-ms})))))

(defn over-ring
  "MCP server over a Ring handler of the same process.
   cfg: {:handler (fn [ring-req] ring-resp), :uri \"/mcp\", :headers map,
   :timeout-ms n}."
  [{:keys [handler uri headers timeout-ms]}]
  (if-not (ifn? handler)
    (errors/error :jsonrpc/invalid-params {:message "over-ring needs a :handler"})
    (secure-server (ring-transport {:handler handler :uri uri :headers headers :timeout-ms timeout-ms}))))
