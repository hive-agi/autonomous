(ns autonomous.bridge.ws.hub
  "Hubs: the live connections of one websocket target, and the requests they
   still owe an answer.

   Language:
   Conn     {:runtime/id :runtime/kind :runtime/label :since :link :codec
             :send! :close!}: a runtime that was welcomed. :link is the
             identity of its socket; two connections may claim one id, two
             links are never the same.
   Pending  {:link :promise :op :codec}: a request on its way, by id.

   The choice of a connection is pure; what sends, waits or changes a hub is
   Boundary."
  (:require [autonomous.bridge.failure :as failure]
            [autonomous.bridge.ws.codec :as codec]
            [autonomous.domain.answer :as answer]))

(def close-codes
  "Websocket close codes the bridge uses (4000-4999 belong to the application)."
  {:normal 1000 :bad-frame 4400 :unauthorized 4401 :unknown-target 4404
   :unsupported-protocol 4406 :hello-timeout 4408 :replaced 4409})

;; =============================================================================
;; Which connection (pure)
;; =============================================================================

(defn- ordered
  "L0 Promote: the connections of `conns` ({runtime-id conn}), oldest first."
  [conns]
  (sort-by (juxt :since :runtime/id) (vals conns)))

(defn directory
  "L1 Promote: directory rows of the connections `conns`, oldest first."
  [conns]
  (mapv #(select-keys % [:runtime/id :runtime/kind :runtime/label]) (ordered conns)))

(defn- conn-named
  "L1 Promote: Ok of the connection `runtime-id` names among `rows`, or a
   :channel/unknown-runtime refusal listing the runtimes there are."
  [rows runtime-id]
  (or (some #(when (= (str runtime-id) (:runtime/id %)) (answer/ok %)) rows)
      (answer/refusal :channel/unknown-runtime (str "no runtime " runtime-id)
                      {:known (mapv :runtime/id rows)})))

(defn- pick
  "L2 Promote: Ok of the connection among `conns` that `runtime-id` names
   (nil: the oldest), or a refusal naming the runtimes there are."
  [target-id conns runtime-id]
  (let [rows (ordered conns)]
    (cond
      (empty? rows)     (answer/refusal :channel/no-runtime
                                        (str "no runtime of " target-id
                                             " is connected: start the app, it dials the bridge"))
      (nil? runtime-id) (answer/ok (first rows))
      :else             (conn-named rows runtime-id))))

;; =============================================================================
;; Hubs
;; =============================================================================

(defn hub
  "L3 Boundary: an empty hub for target `target-id`: its connections by
   runtime id, the requests awaiting an answer, and the request counter."
  [target-id]
  {:target-id target-id :conns (atom {}) :pending (atom {}) :seq (atom 0)})

(defn hub-for!
  "L3 Boundary: the hub of `target-id` in `hubs` (an atom), created when
   missing."
  [hubs target-id]
  (get (swap! hubs #(if (contains? % target-id) % (assoc % target-id (hub target-id)))) target-id))

(defn refuse!
  "L3 Boundary: tell the peer of `conn` why, then close with the code `kind`
   names. The frame is what a runtime acts on: not every server can close
   with a code of its own (http-kit on babashka closes with 1000)."
  [{:keys [send! close! codec]} kind error]
  (try (send! (codec/-write codec {:ws/type :refused :error error}))
       (catch Exception _peer-gone nil))
  (close! (close-codes kind) (:message error "refused")))

(defn- left
  "L0 Promote: the refusal of a request whose runtime `rid` went away."
  [rid why]
  (answer/refusal :channel/runtime-left (str "runtime " rid " disconnected: " why)))

(defn- fail-pending!
  "L3 Boundary: settle every request awaiting connection `link` with refusal
   `a`."
  [hub link a]
  (doseq [[_ {l :link p :promise}] @(:pending hub)]
    (when (identical? l link) (deliver p a))))

(defn- replaced
  "L0 Promote: the error a connection is told that lost runtime id `rid`."
  [rid]
  {:type    :ws/replaced
   :message (str "another connection took the runtime id " rid ": give each instance an id of its own")})

(defn- evict!
  "L3 Boundary: end `conn`, whose runtime id another connection has taken."
  [hub {rid :runtime/id link :link :as conn}]
  (fail-pending! hub link (left rid "replaced by a new connection"))
  (try (refuse! conn :replaced (replaced rid))
       (catch Exception _already-closed nil)))

(defn register!
  "L3 Boundary: add `conn` to `hub`. A connection that holds its runtime id
   already (a reconnect the bridge has not noticed is closed yet, or another
   instance using the same id) is replaced, and told so."
  [hub {rid :runtime/id :as conn}]
  (let [[old _] (swap-vals! (:conns hub) assoc rid conn)]
    (some->> (get old rid) (evict! hub))))

(defn unregister!
  "L3 Boundary: remove connection `link` of runtime `rid` from `hub` (unless
   a newer connection holds the id already) and fail what it still owed."
  [hub rid link]
  (swap! (:conns hub) #(if (identical? link (get-in % [rid :link])) (dissoc % rid) %))
  (fail-pending! hub link (left rid "socket closed")))

;; =============================================================================
;; Requests
;; =============================================================================

(defn- request-frame
  "L1 Promote: the :request frame carrying `request` under `id` in `codec`."
  [codec id request]
  {:ws/type :request :id id :request (codec/-request codec request)})

(defn- settled-answer
  "L1 Promote: what promise value `a` settles as: the Answer of `conn`'s
   runtime, or a :channel/timeout refusal when nothing arrived in time."
  [a conn timeout-ms]
  (if (= ::timeout a)
    (answer/refusal :channel/timeout
                    (str "runtime " (:runtime/id conn) " did not answer within " timeout-ms " ms"))
    a))

(defn- ask!
  "L3 Boundary: send `request` to `conn` as request `id` and wait for
   promise `p`, at most `timeout-ms`. One that no frame can hold is refused
   here and not sent."
  [{:keys [send! codec] :as conn} id request p timeout-ms]
  (try
    (answer/let-answer [text (codec/sendable codec (request-frame codec id request))]
      (send! text)
      (settled-answer (deref p timeout-ms ::timeout) conn timeout-ms))
    (catch Exception e
      (answer/refusal :channel/transport-failed (failure/message e)))))

(defn- exchange!
  "L4 Boundary: the Answer of `conn` to `request`, awaited in `hub` under
   `id` for as long as the exchange lasts. Never throws."
  [hub {:keys [link codec] :as conn} id request timeout-ms]
  (let [p (promise)]
    (swap! (:pending hub) assoc id {:link link :promise p :op (:op request) :codec codec})
    (try (ask! conn id request p timeout-ms)
         (finally (swap! (:pending hub) dissoc id)))))

(defn send-request!
  "L4 Boundary: Answer of `request` from runtime `runtime-id` (nil: the
   oldest) of `hub`, within `timeout-ms`. Only the connection the request
   went to may answer it. Never throws."
  [hub runtime-id request timeout-ms]
  (answer/let-answer [conn (pick (:target-id hub) @(:conns hub) runtime-id)]
    (exchange! hub conn (swap! (:seq hub) inc) request timeout-ms)))

(defn settle!
  "L3 Boundary: deliver what :response frame `frame` carries to the request
   it names, when connection `link` itself still owes it."
  [hub link {:keys [id answer]}]
  (let [{l :link :keys [promise op codec]} (get @(:pending hub) id)]
    (when (and promise (identical? l link))
      (deliver promise (codec/-answer codec op answer)))))
