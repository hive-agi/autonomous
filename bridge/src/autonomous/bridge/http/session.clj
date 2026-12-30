(ns autonomous.bridge.http.session
  "MCP client session against one remote /mcp: open (initialize), one
   request/response round, and the event stream that keeps it and reports
   list_changed.

   A session belongs to ONE actor. The remote answers 404 to any other, so
   the actor is part of the session's identity here too and a session is
   never lent across agents.

   Every function answers an Answer; a session is opened with
   `open-session!` and released with `close-session!`."
  (:require [autonomous.bridge.http :as http]
            [autonomous.bridge.port :as port]
            [autonomous.bridge.rpc :as rpc]
            [autonomous.domain.answer :as answer]
            [clojure.string :as str]))

(defn agreed-revision
  "Pure: the MCP protocol revision initialize reply `msg` answered, or this
   bridge's own when it names none. Only ten digits and dashes are taken (a
   revision is a date), because the value goes back to the remote in a
   header."
  [msg]
  (let [v (get-in msg [:result :protocolVersion])]
    (if (and (string? v) (= 10 (count v)) (every? (set "0123456789-") v))
      v
      rpc/protocol-version)))

(defn- session-of
  "Pure: session `ses` as a map: itself, or {:id ses} when it is a session id."
  [ses]
  (if (or (nil? ses) (map? ses)) ses {:id ses}))

(defn protocol-headers
  "Pure: the headers every request to a remote carries: `ident`, the MCP
   protocol revision, `accept`, and the id when there is a session. `ses` is
   {:id :revision} or the id alone; without a :revision (before initialize is
   answered) the header names this bridge's own."
  [ident accept ses]
  (let [{:keys [id revision]} (session-of ses)]
    (cond-> (assoc ident "accept" accept
                   "mcp-protocol-version" (or revision rpc/protocol-version))
      id (assoc "mcp-session-id" (str id)))))

(defn- post
  "Answer of JSON-RPC message `msg` to `target`'s endpoint with `ident`
   headers, in session `ses` (none when nil)."
  [client target msg ident ses timeout-ms]
  (port/-request! client {:method :post
                          :url (http/endpoint target)
                          :headers (assoc (protocol-headers ident rpc/post-accept ses)
                                          "content-type" "application/json")
                          :body (rpc/json-text msg)
                          :rpc-id (:id msg)
                          :timeout-ms timeout-ms}))

(def ^:private gone-status 404)

(defn- unknown-without-reply
  "Answer `a` of reading a 2xx reply, its :channel/bad-answer (no message
   answers the request) recast as :channel/outcome-unknown."
  [a]
  (if (= :channel/bad-answer (get-in a [:error :type]))
    (answer/refusal :channel/outcome-unknown
                    "the remote accepted the request but sent no reply to it: the outcome is unknown")
    a))

(defn- decode
  "Answer of `resp` read as the JSON-RPC reply to request `id`: that
   message, or a refusal. A 404 is :channel/session-gone (the remote forgot
   the session and it must be renewed); any other error status is
   :channel/remote-refused, carrying the status only: an error body is the
   remote's text and may echo the request's credential back. A 2xx with no
   reply to `id` is :channel/outcome-unknown: the remote accepted the
   request and may have acted on it."
  [{:keys [status body headers]} id]
  (cond
    (= gone-status status) (answer/refusal :channel/session-gone "the remote forgot this session")
    (<= 400 status)        (answer/refusal :channel/remote-refused
                                           (str "the remote answered " status)
                                           {:status status})
    :else                  (unknown-without-reply (rpc/reply-of body (get headers "content-type") id))))

(defn open-session!
  "Ok of a session {:id :actor :revision} opened for `grant` on `target`, or
   a refusal; :revision is the protocol revision the remote answered, named
   by every later request. Resolves `source`'s credential reference before
   each exchange."
  [client source target grant timeout-ms]
  (answer/let-answer
   [ident (http/identity target source grant)
    hello (answer/ok (rpc/initialize-msg (rpc/next-id)))
    init  (post client target hello ident nil timeout-ms)
    sid   (let [id (get-in init [:headers "mcp-session-id"])]
            (if (str/blank? (str id))
              (answer/refusal :channel/remote-refused "the remote opened no MCP session")
              (answer/ok (str id))))]
   (let [reply (rpc/reply-of (:body init) (get-in init [:headers "content-type"]) (:id hello))
         ses   {:id sid :actor (:actor grant) :revision (agreed-revision (:ok reply))}]
     (post client target (rpc/initialized-msg) ident ses timeout-ms)
     (answer/ok ses))))

(defn close-session!
  "Release session `ses` with the same caller's credential; cleanup proceeds
   even when the remote has already forgotten it."
  [client source target grant ses]
  (when ses
    (answer/let-answer
     [ident (http/identity target source grant)]
     (port/-request! client {:method :delete :url (http/endpoint target)
                             :headers (protocol-headers ident rpc/post-accept ses)
                             :timeout-ms 5000}))))

(defn round
  "Answer of `msg` sent in session `ses` as `grant`: the JSON-RPC reply
   unwrapped. A session is never lent to another actor."
  [client source target grant ses msg timeout-ms]
  (let [ses (session-of ses)]
    (answer/let-answer
     [_     (if (and (:actor ses) (not= (:actor ses) (:actor grant)))
              (answer/refusal :channel/session-owner
                              "this remote session belongs to another agent")
              (answer/ok nil))
      ident (http/identity target source grant)
      resp  (post client target msg ident ses timeout-ms)]
     (decode resp (:id msg)))))

;; =============================================================================
;; The event stream
;; =============================================================================

(def max-event-chars
  "The most characters one SSE event may gather before its blank line."
  (* 1024 1024))

(def max-event-lines
  "The most lines one SSE event may gather before its blank line."
  4096)

(def empty-event
  "An SSE event being gathered: its lines, their size, and whether it
   passed a cap and is being dropped."
  {:lines [] :chars 0 :dropped? false})

(defn- over-cap?
  "True when adding `line` would take event `ev` past a cap."
  [ev line]
  (or (<= max-event-lines (count (:lines ev)))
      (< max-event-chars (+ (:chars ev) (count line)))))

(defn add-line
  "Pure: event `ev` with `line` appended in O(1), or emptied and marked
   :dropped? once it would pass max-event-chars or max-event-lines. A
   dropped event stays dropped until its blank line."
  [ev line]
  (cond
    (:dropped? ev)      ev
    (over-cap? ev line) (assoc empty-event :dropped? true)
    :else               (-> ev (update :lines conj line) (update :chars + (count line)))))

(defn- lines-of
  "The lines of chunk `t`, which holds whole lines each ended by a newline."
  [t]
  (let [ls (str/split (str t) #"\n" -1)]
    (if (= "" (peek ls)) (pop ls) ls)))

(def ^:private overflow
  (answer/refusal :channel/event-overflow
                  (str "a remote event passed " max-event-chars " characters or "
                       max-event-lines " lines: it is dropped")))

(defn- feed-line!
  "Boundary: take `line` into event cell `ev`: a blank line dispatches the
   gathered event's messages to `on-message` and starts the next one; an
   event that just passed a cap is reported to `on-failed`."
  [ev on-message on-failed line]
  (if (str/blank? line)
    (let [done @ev]
      (reset! ev empty-event)
      (when-not (:dropped? done)
        (run! on-message (rpc/read-messages (str/join "\n" (:lines done))))))
    (let [[before after] (swap-vals! ev add-line line)]
      (when (and (:dropped? after) (not (:dropped? before))) (on-failed overflow)))))

(defn- feed!
  "Feed chunk `t` of whole lines into event cell `ev`, line by line."
  [ev on-message on-failed t]
  (run! #(feed-line! ev on-message on-failed %) (lines-of t)))

(defn- report-failed!
  "Boundary: report refusal `a` that closed a remote stream on stderr. Its
   message is the adapter's own text, never the remote's."
  [a]
  (binding [*out* *err*]
    (println "[autonomous] remote stream closed:" (get-in a [:error :message]))))

(defn sink
  "Boundary: a sink for port/-open-stream!. `on-message` gets each JSON-RPC
   message of an event that completes, `on-close` runs once at the end, and
   `on-failed` (default: stderr) gets each refusal: an event dropped past
   its cap, or a line that closed the stream."
  ([on-message on-close] (sink on-message on-close report-failed!))
  ([on-message on-close on-failed]
   (let [ev (atom empty-event)]
     {:text!   (partial feed! ev on-message on-failed)
      :failed! on-failed
      :close!  (fn [] (on-close))})))

(defn open-stream!
  "Boundary: hold the caller's event stream and dispatch its messages to
   `on-message`, with `on-close` notified when it ends."
  [client source target grant ses on-message on-close]
  (answer/let-answer
   [ident (http/identity target source grant)]
   (port/-open-stream! client {:url (http/endpoint target)
                               :headers (protocol-headers ident rpc/sse-accept ses)
                               :stream-timeout-ms (:timeout-ms target http/default-timeout-ms)}
                       (sink on-message on-close))))
