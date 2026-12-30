(ns autonomous.ws
  "The runtime side of the websocket channel: one call at app start dials
   the bridge and keeps dialing.

     (autonomous.ws/connect! {:url   \"wss://bridge.example/autonomous/ws\"
                              :token \"aut_...\"})   ; a runtime token

   The app (a browser page, a node process, a JVM or babashka service)
   opens the socket, so production needs no nREPL and no inbound port.
   The bridge sends EDN requests; each is answered by
   autonomous.runtime.rpc/rpc-str and nothing else, so only the tools the
   app declared are reachable. A dropped socket is redialed with
   exponential backoff, under the same runtime id, so agents attached to
   this runtime stay attached. A refusal a retry cannot fix (bad token,
   unknown target) stops it.

   Options of `connect!`:
     :url         ws:// or wss:// URL of the bridge endpoint   [required]
     :token       runtime token (scope :runtime)               [required]
     :runtime-id  id in the bridge's directory   [default: random, per connect!]
     :label       human-readable label           [default: by platform]
     :kind        runtime kind keyword           [default: :browser :node :clj :bb]
     :backoff     {:base-ms 500 :max-ms 30000}
     :heartbeat   {:ping-ms 20000 :idle-ms 60000}: JVM and babashka ping a
                  quiet link and redial one silent for :idle-ms (a half-open
                  socket never closes on its own). Browsers cannot ping.
     :dial-ms     JVM and babashka: give up on a dial (TCP connect plus the
                  websocket upgrade) after this long and redial, so a
                  bridge that accepts the socket but never answers does not
                  hang the runtime                         [default: 10000]
     :on-status   (fn [status info]) on every change of status:
                  :connecting :hello :open :reconnecting :refused :stopped
     :websocket   ClojureScript: the WebSocket constructor  [default: global]"
  (:require [autonomous.domain.wire :as wire]
            [autonomous.runtime.rpc :as rpc]
            [autonomous.ws.frame :as ws-frame])
  #?(:clj (:import (java.net URI)
                   (java.net.http HttpClient WebSocket WebSocket$Listener))))

(def default-backoff {:base-ms 500 :max-ms 30000})

(def default-heartbeat {:ping-ms 20000 :idle-ms 60000})

(def default-dial-ms 10000)

;; =============================================================================
;; Pure
;; =============================================================================

(defn backoff-ms
  "Delay before redial number `attempt` (0-based): `base-ms` doubling, at
   most `max-ms`, scaled by `jitter` in [0.5, 1] so a fleet that lost the
   bridge at once does not redial in lockstep."
  [attempt {:keys [base-ms max-ms]} jitter]
  (let [d (min max-ms (* base-ms (Math/pow 2 (min attempt 30))))]
    (long (* d (max 0.5 (min 1.0 jitter))))))

(defn idle-action
  "What a link needs at `now` (ms), given when it last heard a frame and
   last sent a ping: :dead after :idle-ms of silence, :ping after :ping-ms
   without a frame either way, else :idle."
  [now last-heard last-ping {:keys [ping-ms idle-ms]}]
  (cond
    (>= (- now last-heard) idle-ms)                  :dead
    (>= (- now (max last-heard last-ping)) ping-ms)  :ping
    :else                                            :idle))

(defn default-kind []
  #?(:bb   :bb
     :clj  :clj
     :cljs (if (exists? js/document) :browser :node)))

(defn- random-id []
  (str "rt-" (subs (str (random-uuid)) 0 8)))

(defn normalize
  "Options of `connect!` with defaults applied; throws ex-info when :url or
   :token is missing."
  [opts]
  (when-not (and (string? (:url opts)) (string? (:token opts)))
    (throw (ex-info "autonomous.ws/connect! needs :url and :token" {:keys (vec (keys opts))})))
  (merge {:backoff default-backoff
          :dial-ms default-dial-ms
          :kind    (default-kind)
          :label   (str (name (default-kind)) " runtime")
          :on-status (fn [_ _] nil)}
         opts
         {:runtime-id (or (:runtime-id opts) (random-id))
          :heartbeat  (merge default-heartbeat (:heartbeat opts))}))

(defn hello
  "The first frame: who this runtime is, and its token."
  [opts]
  {:ws/type :hello :token (:token opts) :runtime/id (:runtime-id opts)
   :runtime/kind (:kind opts) :runtime/label (:label opts)})

(defn reply
  "The frame answering bridge frame `frame`, or nil. A :request is answered
   by rpc-str alone: the bridge reaches declared tools, never eval."
  [frame]
  (when (= :request (:ws/type frame))
    {:ws/type :response :id (:id frame)
     :answer (if (string? (:request frame))
               (rpc/rpc-str (:request frame))
               (wire/print-edn {:error {:type :bad-request :message "a request is EDN text"}}))}))

(defn fatal?
  "True for a :refused frame a redial would only repeat. :ws/replaced is one:
   told to the current connection, it means another instance uses the same
   :runtime-id, and each redial would take the id back from the other."
  [frame]
  (and (= :refused (:ws/type frame))
       (contains? #{:auth/unauthorized :ws/unknown-target :ws/unsupported-protocol :ws/replaced}
                  (get-in frame [:error :type]))))

(defn read-frame
  "The frame map in `text`, or nil."
  [text]
  (let [f (try (wire/read-edn text) (catch #?(:clj Exception :cljs :default) _not-edn nil))]
    (when (and (map? f) (keyword? (:ws/type f))) f)))

;; =============================================================================
;; Platform sockets: (dial url {:on-open :on-text :on-close}) -> {:send! :close!}
;; =============================================================================

#?(:clj
   (defn- dial
     "java.net.http websocket (JVM and babashka). Text arriving in parts is
      joined; sends are serialized, as the API requires. Every frame,
      control frames included, calls `on-heard`; `:ping!` sends a ping. The
      TCP connect and the upgrade together are bounded by `dial-ms`: a dial
      still pending then closes (code 1006) so the caller redials, and a
      socket that opens after that is aborted."
     [url {:keys [on-open on-text on-close on-heard dial-ms]
           :or   {on-heard (fn [] nil) dial-ms default-dial-ms}}]
     (let [buf        (StringBuilder.)
           sock       (atom nil)
           closed?    (atom false)
           close-once (fn [code reason] (when (compare-and-set! closed? false true) (on-close code reason)))
           send!      (fn [text] (when-let [^WebSocket w @sock]
                                   (locking w (.join (.sendText w ^CharSequence text true)))))
           listener   (reify WebSocket$Listener
                        (onOpen [_ ws]
                          (if @closed?
                            (.abort ws)
                            (do (reset! sock ws) (.request ws 1) (on-open send!))))
                        (onPing [_ ws _message] (on-heard) (.request ws 1) nil)
                        (onPong [_ ws _message] (on-heard) (.request ws 1) nil)
                        (onText [_ ws data last?]
                          (on-heard)
                          (.append buf (str data))
                          (when last?
                            (let [t (str buf)] (.setLength buf 0) (on-text t)))
                          (.request ws 1)
                          nil)
                        (onClose [_ _ws code reason] (close-once code reason) nil)
                        (onError [_ _ws e] (close-once 1006 (or (ex-message e) (str e)))))]
       (let [client (-> (HttpClient/newBuilder)
                        (.connectTimeout (java.time.Duration/ofMillis (long dial-ms)))
                        (.build))]
         (-> client (.newWebSocketBuilder) (.buildAsync (URI. url) listener)
             (.orTimeout (long dial-ms) java.util.concurrent.TimeUnit/MILLISECONDS)
             (.exceptionally
              (reify java.util.function.Function
                (apply [_ e]
                  (let [cause (if (instance? java.util.concurrent.CompletionException e) (ex-cause e) e)]
                    ;; a stuck upgrade still holds its socket: shutting the
                    ;; client down (JDK 21+) releases it
                    (try (.shutdownNow client) (catch Throwable _old-jdk nil))
                    (close-once 1006 (if (instance? java.util.concurrent.TimeoutException cause)
                                       (str "no upgrade answer in " dial-ms " ms")
                                       (or (ex-message cause) (ex-message e) "could not connect"))))
                  nil)))))
       {:send!  send!
        :ping!  (fn [] (when-let [^WebSocket w @sock]
                         (locking w (.sendPing w (java.nio.ByteBuffer/allocate 0)))))
        :close! (fn []
                  (reset! closed? true) ; one that opens from now on is aborted
                  (when-let [^WebSocket w @sock]
                    (try (.get (.sendClose w 1000 "bye") 2000 java.util.concurrent.TimeUnit/MILLISECONDS)
                         (catch Exception _ nil))
                    (.abort w)))}))

   :cljs
   (defn- dial
     "The platform WebSocket (browser; node 22+ has one built in)."
     [url {:keys [on-open on-text on-close]} ctor]
     (let [ws (new ctor url)]
       (set! (.-onopen ws) (fn [_] (on-open (fn [text] (.send ws text)))))
       (set! (.-onmessage ws) (fn [e] (on-text (str (.-data e)))))
       (set! (.-onclose ws) (fn [e] (on-close (.-code e) (.-reason e))))
       {:send!  (fn [text] (.send ws text))
        :close! (fn [] (.close ws 1000 "bye"))})))

(defn- later! [ms f]
  #?(:clj  (future (Thread/sleep (long ms)) (f))
     :cljs (js/setTimeout f ms)))

(defn- quietly
  "L3 Boundary: call `f` for what it does; what it throws harms nobody."
  [f]
  (try (f) (catch #?(:clj Exception :cljs :default) _ nil)))

(defn- answer! [send! frame]
  #?(:clj  (future (some-> (reply frame) ws-frame/response-text send!))
     :cljs (some-> (reply frame) ws-frame/response-text send!)))

(defn- close-later!
  "L3 Boundary: close `socket`, if there is one. Nobody waits for it: a
   bridge may take its time to confirm, or never do."
  [socket]
  (when socket
    #?(:clj  (future (quietly (:close! socket)))
       :cljs (quietly (:close! socket)))))

(defn- now-ms []
  #?(:clj  (System/currentTimeMillis)
     :cljs (.now js/Date)))

;; =============================================================================
;; The link: {:opts :state}, and how it moves on
;;
;; :state is an atom of {:status :attempt :gen :socket :send! :heard :pinged}.
;; :gen counts the moves of the link: to a dial, to the wait before the next
;; one, to its end. Whoever acts for the link names the gen it acts for, and
;; does nothing once the link has moved on.
;; =============================================================================

(defn- current?
  "L3 Boundary: is `gen` where `link` is?"
  [{:keys [state]} gen]
  (= gen (:gen @state)))

(defn- moved-on
  "L0 Promote: link state `st` one gen further, with no socket."
  [st]
  (-> st (update :gen inc) (dissoc :socket :send!)))

(defn- move-on!
  "L3 Boundary: move `link` on from `gen`: {:gen (the next one) :socket (the
   one it leaves, or nil)}. nil when it has moved on already: of several who
   say that a socket is gone, one is heard."
  [{:keys [state]} gen]
  (let [[before after] (swap-vals! state #(if (= gen (:gen %)) (moved-on %) %))]
    (when (= gen (:gen before))
      {:gen (:gen after) :socket (:socket before)})))

(defn- say!
  "L3 Boundary: `link` has `status` now; tell the app. :stopped is the last
   word. The app may stop the link when it hears one, so ask `current?`
   after it."
  [{:keys [state opts]} status info]
  (let [[before] (swap-vals! state #(cond-> % (not= :stopped (:status %)) (assoc :status status)))]
    (when-not (= :stopped (:status before))
      (quietly #((:on-status opts) status info)))))

(declare ^:private dial!)

(defn- retry
  "L1 Promote: what is told of redial number `attempt` (from 1)."
  [{:keys [backoff]} attempt]
  {:in-ms (backoff-ms (dec attempt) backoff (+ 0.5 (* 0.5 (rand)))) :attempt attempt})

(defn- lost!
  "L4 Boundary: the socket of `link` at `gen` is gone, or of no use any more:
   dial again in a while."
  [{:keys [state opts] :as link} gen info]
  (when-let [{:keys [gen socket]} (move-on! link gen)]
    (close-later! socket)
    (let [next-dial (retry opts (:attempt (swap! state update :attempt inc)))]
      (say! link :reconnecting (merge info next-dial))
      (when (current? link gen)
        (later! (:in-ms next-dial) #(dial! link gen))))))

(defn- refused!
  "L4 Boundary: the bridge refused `link` at `gen` for good."
  [link gen error]
  (when-let [{:keys [socket]} (move-on! link gen)]
    (close-later! socket)
    (say! link :refused error)))

(defn- stop!
  "L4 Boundary: end `link`, wherever it is. It is not dialed again, and
   nothing is told after :stopped."
  [{:keys [state] :as link}]
  (let [[{:keys [socket]}] (swap-vals! state moved-on)]
    (when socket (quietly (:close! socket)))
    (say! link :stopped {})))

;; =============================================================================
;; What is heard
;; =============================================================================

(defmulti ^:private on-frame!
  "L4 Boundary: do what bridge frame `frame`, heard by `link` at `gen`, asks
   for. A type this runtime does not know asks for nothing."
  (fn [_link _gen frame] (:ws/type frame)))

(defmethod on-frame! :default [_link _gen _frame] nil)

(defmethod on-frame! :welcome [{:keys [state] :as link} _gen frame]
  (swap! state assoc :attempt 0)
  (say! link :open (select-keys frame [:target :runtime/id])))

(defmethod on-frame! :request [{:keys [state]} _gen frame]
  (when-let [send! (:send! @state)] (answer! send! frame)))

(defmethod on-frame! :refused [link gen {:keys [error] :as frame}]
  (if (fatal? frame)
    (refused! link gen error)
    (lost! link gen {:reason (:message error)})))

(defn- opened!
  "L4 Boundary: the socket of `link` at `gen` is open, and `send!` writes to
   it: say who this is."
  [{:keys [state opts] :as link} gen send!]
  (when (current? link gen)
    (swap! state assoc :send! send!)
    (say! link :hello {:runtime-id (:runtime-id opts)})
    (when (current? link gen) (send! (wire/print-edn (hello opts))))))

(defn- handlers
  "L4 Boundary: what the socket of `link` at `gen` calls."
  [{:keys [state opts] :as link} gen]
  {:dial-ms  (:dial-ms opts)
   :on-heard (fn [] (when (current? link gen) (swap! state assoc :heard (now-ms))))
   :on-open  (fn [send!] (opened! link gen send!))
   :on-text  (fn [text]
               (when-let [frame (and (current? link gen) (read-frame text))]
                 (on-frame! link gen frame)))
   :on-close (fn [code reason] (lost! link gen {:code code :reason reason}))})

;; =============================================================================
;; The connection loop
;; =============================================================================

(defn- check!
  "L4 Boundary: ping the bridge of `link` at `gen` when it is quiet, and give
   the socket up when it is silent."
  [{:keys [state opts] :as link} gen]
  (let [{:keys [heard pinged socket]} @state
        now (now-ms)]
    (case (idle-action now heard pinged (:heartbeat opts))
      :dead (lost! link gen {:code 4000 :reason "bridge silent" :silent-ms (- now heard)})
      :ping (do (quietly (:ping! socket)) (swap! state assoc :pinged now))
      :idle nil)))

(defn- watch!
  "L4 Boundary: `check!` the link every quarter of :ping-ms for as long as it
   is at `gen`."
  [{:keys [opts] :as link} gen]
  (later! (max 50 (quot (:ping-ms (:heartbeat opts)) 4))
          (fn []
            (when (current? link gen)
              (check! link gen)
              (watch! link gen)))))

(defn- open-socket
  "L4 Boundary: the platform's socket to the bridge of `link`, for `gen`."
  [{:keys [opts] :as link} gen]
  #?(:clj  (dial (:url opts) (handlers link gen))
     :cljs (dial (:url opts) (handlers link gen) (or (:websocket opts) js/WebSocket))))

(defn- hold!
  "L4 Boundary: `socket` is the one of `link` at `gen`, and is watched when it
   can ping. Closed at once when the link has moved on meanwhile."
  [{:keys [state] :as link} gen socket]
  (let [[before] (swap-vals! state #(cond-> % (= gen (:gen %)) (assoc :socket socket)))]
    (cond
      (not= gen (:gen before)) (close-later! socket)
      (:ping! socket)          (watch! link gen))))

(defn- dial!
  "L4 Boundary: dial the bridge of `link`, which waits at `gen` for it."
  [{:keys [state opts] :as link} gen]
  (when-let [{:keys [gen]} (move-on! link gen)]
    (say! link :connecting {:url (:url opts)})
    (when (current? link gen)
      (swap! state assoc :heard (now-ms) :pinged (now-ms))
      (hold! link gen (open-socket link gen)))))

(defn connect!
  "Dial the bridge and keep the connection up (see the namespace doc).
   Answers a handle: {:runtime-id .. :status (fn []) :stop! (fn [])}."
  [opts]
  (let [opts  (normalize opts)
        state (atom {:attempt 0 :gen 0 :status :idle})
        link  {:opts opts :state state}]
    (dial! link 0)
    {:runtime-id (:runtime-id opts)
     :status     #(:status @state)
     :stop!      #(stop! link)}))

(defn disconnect!
  "Stop the connection `handle` (from `connect!`); it is not redialed."
  [handle]
  ((:stop! handle)))

(defonce ^{:private true
           :doc "The one connection `keep-connected!` holds: {:opts :handle}, or nil."}
  kept
  (atom nil))

(defn- same-link?
  "True when `held` ({:opts :handle}) still dials what `opts` asks for: equal
   options, fns aside (a reload makes new ones), and not stopped or refused."
  [held opts]
  (let [data (fn [o] (into {} (remove (comp fn? val)) o))]
    (and (some? held)
         (= (data opts) (data (:opts held)))
         (not (contains? #{:stopped :refused} ((:status (:handle held))))))))

(defn keep-connected!
  "`connect!` for code that runs again on every hot reload: this process
   holds one connection. Called with the options the held connection was
   made with, it answers that connection's handle and agents stay attached;
   with other options, or after a refusal, it stops the old connection and
   dials anew. nil stops it. Answers the handle, or nil."
  [opts]
  (let [held @kept]
    (if (and opts (same-link? held opts))
      (:handle held)
      (do (some-> held :handle disconnect!)
          (:handle (reset! kept (when opts {:opts opts :handle (connect! opts)})))))))
