(ns autonomous.bridge.ws
  "Websocket adapter of IRuntimeChannel and IRuntimeDirectory: the runtime
   dials OUT to the bridge, so a deployed app needs no nREPL and opens no
   port of its own.

   Protocol: one map per text frame (doc/protocol.md, doc/websocket.md).

     runtime -> bridge  {:ws/type :hello :token \"aut_..\" :runtime/id .. :runtime/kind .. :runtime/label ..}
                        {:ws/type :response :id n :answer \"<EDN Answer>\"}
     bridge -> runtime  {:ws/type :welcome :target .. :runtime/id ..}
                        {:ws/type :refused :error {:type .. :message ..}}, then close
                        {:ws/type :request :id n :request \"<EDN Request>\"}

   A frame is EDN or JSON, as the runtime's first one is. In JSON the same
   keys are strings (\"ws/type\"), and a request or an answer travels as an
   object inside the frame, not as text.

   A Clojure runtime answers a :request by handing its text to
   autonomous.core/rpc-str and to nothing else: the socket carries the
   app's declared tools, never code to evaluate. The nREPL stays on the box.

   A runtime authenticates with a runtime token (autonomous.bridge.auth): a
   TokenEntry granting scope :runtime whose actor is the id of the target
   it serves. It appears in that target's directory once welcomed and
   leaves it when its socket closes.

   Strata: autonomous.bridge.ws.codec (a frame as text) and .hello (who may
   join) are pure; .hub holds the live connections of one target; here a
   socket adapter (autonomous.ws.server) drives one connection, its Link,
   through `open-link`, `on-text!` and `on-close!`."
  (:require [autonomous.bridge.auth :as auth]
            [autonomous.bridge.port :as port]
            [autonomous.bridge.ws.codec :as codec]
            [autonomous.bridge.ws.hello :as hello]
            [autonomous.bridge.ws.hub :as hub]
            [autonomous.domain.answer :as answer]))

(def default-timeout-ms 30000)

(def hello-timeout-ms
  "A connection that has not said :hello by then is closed."
  10000)

(defonce ^{:doc "Hubs of this process by target id: `channel` adds one per :ws
  target, the socket endpoint finds them here."}
  default-hubs
  (atom {}))

(defn authenticator
  "(fn [token] Answer of a grant) over TokenEntry `entries`: the same
   tokens and hashing as the HTTP transport (autonomous.bridge.auth). Mint
   a runtime token with `autonomous token --actor <target-id> --scopes runtime`."
  [entries]
  (fn [token] (auth/authenticate entries token)))

;; =============================================================================
;; Links: one socket connection, driven by a socket adapter
;;
;; An atom of {:state :io}: :hello until the runtime joined, :open while it
;; is in the directory of its :hub under its :runtime/id, then :closed.
;; =============================================================================

(defn- now-ms
  "L0 Collect: this moment, in milliseconds since the Unix epoch."
  []
  (System/currentTimeMillis))

(defn- fresh-id
  "L0 Collect: a runtime id for one that proposed none it may have."
  []
  (str "ws-" (subs (str (random-uuid)) 0 8)))

(defn- step!
  "L3 Boundary: move `link` with `f` when it is in state `from`. True when it
   was: of several callers, one moves it."
  [link from f]
  (let [[before] (swap-vals! link #(if (= from (:state %)) (f %) %))]
    (= from (:state before))))

(defn on-close!
  "L4 Boundary: the socket of `link` closed, or is about to: its runtime
   leaves the directory and every request it still owed is refused."
  [link]
  (let [[{:keys [state hub] :as before}] (swap-vals! link assoc :state :closed)]
    (when (= :open state)
      (hub/unregister! hub (:runtime/id before) link))))

(defn- break-off!
  "L4 Boundary: close `link` with the code `kind` names, telling its runtime
   why. nil."
  [link kind error]
  (on-close! link)
  (hub/refuse! (:io @link) kind error)
  nil)

(defn- hello-watchdog!
  "L4 Boundary: close `link` when it has not said :hello within `wait` ms."
  [link wait]
  (future
    (Thread/sleep (long wait))
    (when (step! link :hello #(assoc % :state :closed))
      (break-off! link :hello-timeout {:type :ws/hello-timeout :message "no :hello in time"}))))

(defn open-link
  "L4 Boundary: the state of one new socket connection. `io` is what the
   adapter can do: {:send! (fn [text]) :close! (fn [code reason])}. `opts`:
   :authenticate (fn [token] Answer of a grant), :hubs (default
   `default-hubs`), :hello-timeout-ms (0 disables). A connection that does
   not say :hello in time is closed."
  [opts io]
  (let [link (atom {:state :hello :io (assoc io :codec codec/edn)})
        wait (:hello-timeout-ms opts hello-timeout-ms)]
    (when (pos? wait) (hello-watchdog! link wait))
    link))

;; =============================================================================
;; The first frame
;; =============================================================================

(defn- welcome-conn
  "L0 Promote: the hub's connection of granted runtime `rt` on `link` with
   socket `io`, since `since`."
  [rt link io since]
  (merge rt io {:since since :link link}))

(defn- welcome-frame
  "L1 Promote: the :welcome frame in `codec` naming target `target-id` and
   the id runtime `rt` goes by."
  [codec target-id rt]
  (codec/-welcome codec {:ws/type :welcome :target target-id :runtime/id (:runtime/id rt)}))

(defn- hub-of
  "L3 Boundary: Ok of the hub of `target`, or a :ws/unknown-target refusal
   when this bridge serves none such."
  [opts target]
  (if-let [h (get @(:hubs opts default-hubs) target)]
    (answer/ok h)
    (answer/refusal :ws/unknown-target (str "this bridge serves no websocket target " target))))

(defn- closing
  "L1 Promote: Answer `a` with its refusal tagged by the kind of close
   `kind-of` names for it; an Ok or a Pending unchanged."
  [kind-of a]
  (if (answer/refused? a) (assoc a :ws/close (kind-of (:error a))) a))

(defn- join!
  "L4 Boundary: register runtime `rt` of `link` on `hub`, and take it back
   when the socket closed meanwhile. Ok of whether it joined."
  [link hub rt]
  (hub/register! hub (welcome-conn rt link (:io @link) (now-ms)))
  (let [joined? (step! link :hello #(assoc % :state :open :hub hub :runtime/id (:runtime/id rt)))]
    (when-not joined? (hub/unregister! hub (:runtime/id rt) link))
    (answer/ok joined?)))

(defn- welcome!
  "L4 Boundary: tell runtime `rt` that it joined `hub`."
  [link hub rt]
  (let [{:keys [send! codec]} (:io @link)]
    (send! (codec/-write codec (welcome-frame codec (:target-id hub) rt)))))

(defn- hello!
  "L4 Boundary: authenticate :hello frame `frame` and join the runtime to its
   target's hub; any refusal on the way closes the socket. nil."
  [opts link frame]
  (let [a (answer/let-answer
            [{:keys [target runtime]} (closing hello/close-kind
                                               (hello/hello-grant (:authenticate opts) frame fresh-id))
             hub     (closing (constantly :unknown-target) (hub-of opts target))
             joined? (join! link hub runtime)]
            (when joined? (welcome! link hub runtime)))]
    (when (:ws/close a) (break-off! link (:ws/close a) (:error a)))
    nil))

;; =============================================================================
;; Every frame
;; =============================================================================

(defn- spoken!
  "L3 Boundary: the state of `link`, whose codec is that of `text` when this
   is its first frame."
  [link text]
  (when (string? text)
    (step! link :hello #(assoc-in % [:io :codec] (codec/codec-of text))))
  @link)

(defn- on-frame!
  "L4 Boundary: handle `frame` on `link` in `state`. Before :hello only
   :hello is accepted; after it, :response frames settle requests and
   unknown types are ignored (room for :ping and friends)."
  [opts link {:keys [state hub]} frame]
  (case state
    :hello  (hello! opts link frame)
    :open   (when (= :response (:ws/type frame)) (hub/settle! hub link frame))
    :closed nil))

(defn on-text!
  "L4 Boundary: handle text frame `text` arriving on `link`. One that is no
   frame closes the connection, and its runtime leaves the directory."
  [opts link text]
  (let [now   (spoken! link text)
        frame (codec/read-frame text)]
    (cond
      (= :closed (:state now)) nil
      (answer/refused? frame)  (break-off! link :bad-frame (:error frame))
      :else                    (on-frame! opts link now (:ok frame)))))

;; =============================================================================
;; The channel
;; =============================================================================

(defrecord WsChannel [target hub]
  port/IRuntimeChannel
  (-send [_ request runtime-id]
    (hub/send-request! hub runtime-id request (:timeout-ms target default-timeout-ms)))

  port/IRuntimeDirectory
  (-runtimes [_]
    (answer/ok (hub/directory @(:conns hub)))))

(defn channel
  "A WsChannel for websocket `target` ({:target/kind :ws :target/id ..}):
   its runtimes are whatever has dialed in under that target id."
  ([target] (channel target default-hubs))
  ([target hubs] (->WsChannel target (hub/hub-for! hubs (:target/id target)))))
