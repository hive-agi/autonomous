(ns autonomous.bridge.protocol
  "The HTTP binding of the autonomous protocol (doc/protocol.md): the app
   serves one URL that takes a Request and answers an Answer, as JSON.

     POST <url>   {\"op\": \"call\", \"tool\": \"cart_add\", \"args\": {..}, \"actor\": .., \"scopes\": [..]}
     200          {\"ok\": ..} | {\"pending\": id} | {\"error\": {\"type\": .., \"message\": ..}}

   Any framework that can route a POST can serve it, and nothing has to
   hold a socket open. The bridge is the caller: it authenticates agents,
   stamps the actor and scopes on the request, and proves itself to the app
   with the target's bearer token.

   Unlike an :http target (autonomous.bridge.http), whose app is an MCP
   server with sessions and a login of its own, a :protocol app is a
   runtime: leases, the journal and traces reach it like any other.

   Credentials, addressing and the HTTP client are those of
   autonomous.bridge.http."
  (:require [autonomous.bridge.http :as http]
            [autonomous.bridge.port :as port]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.message :as message]
            [autonomous.mcp.json :as json]))

(def runtime-id
  "The one runtime of a :protocol target: the app behind its URL."
  "endpoint")

(defn http-request
  "Promote: the HTTP request that carries `request` to `target`, with
   identity headers `auth`."
  [target auth request]
  {:method     :post
   :url        (:url target)
   :headers    (merge {"content-type" "application/json" "accept" "application/json"} auth)
   :body       (json/write request)
   ;; IHttpClient reads a reply body only for a request that names one
   :rpc-id     0
   :timeout-ms (:timeout-ms target http/default-timeout-ms)})

(defn- body-answer
  "Collect: the Answer to `op` in reply body `text`, or a
   :channel/bad-answer refusal."
  [op text]
  (message/read-answer op (try (json/read-data text) (catch Exception _not-json nil))))

(defn answer-of
  "Promote: the Answer to `op` that HTTP reply {:status :body} carries. A
   status outside 2xx is never an Ok: it is the refusal in the body, or a
   :channel/http-status refusal when the body holds none."
  [op {:keys [status body]}]
  (let [a (body-answer op body)]
    (cond
      (<= 200 status 299) a
      (and (answer/refused? a) (not= :channel/bad-answer (get-in a [:error :type]))) a
      :else (answer/refusal :channel/http-status (str "the app answered HTTP " status)
                            {:status status}))))

(defn- send!
  "Boundary: the Answer of `request` from `target`. Never throws."
  [target client credentials request]
  (answer/let-answer [auth  (http/identity target credentials request)
                      reply (port/-request! client (http-request target auth request))]
    (answer-of (:op request) reply)))

(defrecord ProtocolChannel [target client credentials]
  port/IRuntimeChannel
  (-send [_ request rid]
    (if (or (nil? rid) (= runtime-id (str rid)))
      (send! target client credentials request)
      (answer/refusal :channel/unknown-runtime (str "no runtime " rid) {:known [runtime-id]})))

  port/IRuntimeDirectory
  (-runtimes [_]
    (answer/ok [{:runtime/id    runtime-id
                 :runtime/kind  :protocol
                 :runtime/label (str "autonomous protocol at " (http/host-label target))}])))

(defn channel
  "A ProtocolChannel for `target` ({:target/kind :protocol :target/id ..
   :url ..}). `client` overrides its IHttpClient."
  ([target] (channel target nil))
  ([target client]
   (->ProtocolChannel target
                      (or client (:http/client target) (http/default-client))
                      (http/default-credential-source target))))
