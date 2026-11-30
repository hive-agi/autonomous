(ns autonomous.re-frame.model
  "Pure half of the re-frame adapter: how args become an event or a query,
   what part of app-db an agent may see, and what the journal records about
   an event. cljc, so it is tested on the JVM with no re-frame loaded.

   Language:
   EventTool  a tool that dispatches a re-frame event.
   QueryTool  a read-only tool that derefs a re-frame subscription.
   DbView     the slice of app-db a resource shows: chosen paths, with
              redacted paths replaced.
   Origin     who caused an event: :agent (dispatched through a tool, the
              actor rides on the event's metadata) or :app (the human, a
              timer, a server push).
   JournalEffect  the value of an :autonomous/journal effect: one journal
              entry (a map with a keyword :kind) or a sequence of them.
   Actor      who dispatched an event, the :autonomous/actor coeffect; nil
              for the app itself."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]))

(def redacted "<redacted>")

(defn default-event
  "Event for `args` when the author gives no :args->event: [id] without
   args, [id args] with them."
  [event-id args]
  (if (seq args) [event-id args] [event-id]))

(defn default-query
  "Query vector for `args`, by the same rule as `default-event`."
  [query-id args]
  (if (seq args) [query-id args] [query-id]))

(defn db-view
  "The DbView of `db`: only `paths` when given (each kept at its place),
   then every present path in `redact` replaced by the redaction marker."
  [db paths redact]
  (let [picked (if (seq paths)
                 (reduce (fn [m p] (let [v (get-in db p ::absent)]
                                     (if (= ::absent v) m (assoc-in m p v))))
                         {} paths)
                 db)]
    (reduce (fn [m p] (if (= ::absent (get-in m p ::absent)) m (assoc-in m p redacted)))
            picked redact)))

(defn journal-entry
  "L3 Promote: the journal entry for re-frame `event`, built from plain
   values the same way on both re-frame generations. `provenance` is a map,
   every key optional:
     :actor     who dispatched the event, or the cascade it belongs to;
                nil is the app itself, and the entry says :origin :app
     :cause     id of the event that dispatched this one (re-frame 1)
     :trace-id  the correlation re-frame2 hands to every event of one
                agent dispatch's cascade (re-frame2)
   The payload is kept only when `payloads?` (it may carry what the human
   typed)."
  [event {:keys [actor cause trace-id]} payloads?]
  (cond-> {:kind     :re-frame/event
           :event-id (first event)
           :origin   (if (some? actor) :agent :app)}
    (some? actor)    (assoc :actor actor)
    (some? cause)    (assoc :cause cause)
    (some? trace-id) (assoc :trace-id trace-id)
    payloads?        (assoc :payload (wire/->wire (vec (rest event))))))

(defn event-entry
  "L3 Promote: journal entry for re-frame `event` with metadata `m`: the
   actor and the cause it carries there (see `tag-origin`), handed to
   `journal-entry`. The payload is kept only when `payloads?`."
  [event m payloads?]
  (journal-entry event {:actor (:autonomous/actor m) :cause (:autonomous/cause m)} payloads?))

(defn tag-origin
  "L3 Promote: child `event`, dispatched while the event with id `cause`
   was handled for `actor`, carrying both on its metadata, so the child's
   own journal entry says who started the cascade and which event
   dispatched it. An actor or a cause the child already carries is kept,
   never overwritten; a nil `actor` (the app's own event) adds only the
   cause. The event's value never changes, only its metadata."
  [event actor cause]
  (vary-meta event
             (fn [m]
               (cond-> (or m {})
                 (and (some? actor) (nil? (:autonomous/actor m)))
                 (assoc :autonomous/actor actor)
                 (and (some? cause) (nil? (:autonomous/cause m)))
                 (assoc :autonomous/cause cause)))))

(defn agent-trace-id
  "L3 Promote: the re-frame2 envelope :trace-id of an agent's dispatch:
   the actor and `dispatch-id`, a correlation id unique to that dispatch.
   re-frame2 hands the :trace-id on to every event the dispatch cascades
   into and shows it to interceptors as a coeffect. The envelope's :origin
   it hands on too is not shown to interceptors, so the actor rides here as
   well."
  [actor dispatch-id]
  {:autonomous/actor actor :autonomous/dispatch dispatch-id})

(defn trace-id-provenance
  "L3 Promote: what a re-frame2 envelope :trace-id says about who caused an
   event: {:actor :trace-id} from an `agent-trace-id`, {:trace-id t} for a
   string or keyword trace id the app chose itself, {} for none."
  [trace-id]
  (cond
    (map? trace-id)
    (cond-> {}
      (some? (:autonomous/actor trace-id))    (assoc :actor (:autonomous/actor trace-id))
      (some? (:autonomous/dispatch trace-id)) (assoc :trace-id (:autonomous/dispatch trace-id)))
    (or (string? trace-id) (keyword? trace-id)) {:trace-id trace-id}
    :else {}))

(defn with-actor
  "L3 Promote: `event` carrying `actor` on its metadata, so the event
   observer can tell an agent's dispatch from the app's own (nil: the app).
   This is how the re-frame Hosts carry an actor on an event."
  [event actor]
  (vary-meta event assoc :autonomous/actor actor))

(defn tag-event
  "L3 Promote: `event` carrying the actor of `grant`; see `with-actor`."
  [event grant]
  (with-actor event (:actor grant)))

(defn actor-of
  "L3 Promote: the actor that dispatched `event`, read from its metadata;
   nil for an event the app itself dispatched. The value of the
   :autonomous/actor coeffect on re-frame 1."
  [event]
  (:autonomous/actor (meta event)))

;; =============================================================================
;; The :autonomous/journal effect: what an event handler tells the agent
;; =============================================================================

(defn- shape-of
  "What kind of value `v` is, in words, without showing the value itself
   (it may carry what the human typed)."
  [v]
  (cond (nil? v)        "nil"
        (map? v)        (if (contains? v :kind)
                          (str "a map whose :kind is not a keyword")
                          "a map without :kind")
        (string? v)     "a string"
        (keyword? v)    "a keyword"
        (number? v)     "a number"
        :else           "a value that is not a map"))

(defn journal-effect
  "L3 Promote: the journal entry one :autonomous/journal effect value asks
   for, as an Answer. Ok of the entry when `value` is a map with a keyword
   :kind; otherwise a :re-frame/invalid-journal-entry refusal that says
   what was wrong without repeating the value."
  [value]
  (if (and (map? value) (keyword? (:kind value)))
    (answer/ok value)
    (answer/refusal :re-frame/invalid-journal-entry
                    (str "the :autonomous/journal effect needs a map with a keyword :kind, got "
                         (shape-of value)))))

(defn journal-effects
  "L3 Promote: one Answer per entry the :autonomous/journal effect value
   `value` asks for. A sequential value (a vector or list of entries)
   journals each of its elements; anything else is one entry."
  [value]
  (if (sequential? value)
    (mapv journal-effect value)
    [(journal-effect value)]))

;; =============================================================================
;; Tracing: what an event span records, and how its children find it
;; =============================================================================

(defn- map-dispatch-later
  "One :dispatch-later value with its event passed through `f`. re-frame 1
   names the event :dispatch ({:ms 200 :dispatch [...]}, re-frame.fx); an
   :event key is passed through `f` too, for code that writes it so."
  [f x]
  (if (map? x)
    (cond-> x
      (vector? (:dispatch x)) (update :dispatch f)
      (vector? (:event x))    (update :event f))
    x))

(defn- map-fx-entry
  "One [:fx] entry with every event it dispatches passed through `f`."
  [f [id arg :as entry]]
  (case id
    :dispatch       [id (f arg)]
    :dispatch-n     [id (mapv #(when % (f %)) arg)]
    :dispatch-later [id (if (sequential? arg) (mapv #(map-dispatch-later f %) arg) (map-dispatch-later f arg))]
    entry))

(defn map-dispatches
  "Effects map `effects` with every event it dispatches (:dispatch,
   :dispatch-n, :dispatch-later and their :fx forms) passed through `f`,
   so a child event can carry its cause. Anything else is untouched."
  [effects f]
  (cond-> effects
    (vector? (:dispatch effects))  (update :dispatch f)
    (:dispatch-n effects)          (update :dispatch-n #(mapv (fn [e] (when e (f e))) %))
    (:dispatch-later effects)      (update :dispatch-later
                                           #(if (sequential? %) (mapv (fn [x] (map-dispatch-later f x)) %)
                                                (map-dispatch-later f %)))
    (sequential? (:fx effects))    (update :fx #(mapv (fn [e] (if (vector? e) (map-fx-entry f e) e)) %))))

(defn dispatched
  "Ids of the events `effects` dispatches, in order."
  [effects]
  (let [seen (atom [])]
    (map-dispatches effects (fn [ev] (swap! seen conj (first ev)) ev))
    @seen))

(defn effect-ids
  "The effects `effects` asks for besides :db, :fx entries included, in
   order and without repeats."
  [effects]
  (into [] (distinct)
        (concat (remove #{:db :fx} (keys effects))
                (keep #(when (vector? %) (first %)) (:fx effects)))))

(defn changed-paths
  "Paths of app-db that differ between `before` and `after`: top-level keys,
   and one level deeper inside a changed map, at most `limit` paths. Cheap
   on persistent data: unchanged branches are identical and skipped."
  [before after limit]
  (if (identical? before after)
    []
    (let [ks (into (sorted-set-by #(compare (str %1) (str %2))) (concat (keys before) (keys after)))]
      (->> ks
           (mapcat (fn [k]
                     (let [a (get before k) b (get after k)]
                       (cond
                         (identical? a b) nil
                         (= a b)          nil
                         (and (map? a) (map? b))
                         (let [kks (into (sorted-set-by #(compare (str %1) (str %2))) (concat (keys a) (keys b)))
                               ch  (filter #(not= (get a %) (get b %)) kks)]
                           (if (<= (count ch) 5) (map #(vector k %) ch) [[k]]))
                         :else [[k]]))))
           (take limit)
           vec))))

(defn event-span-attrs
  "Attributes of the span of `event` (payload only when `payloads?`)."
  [event payloads?]
  (cond-> {:re-frame.event.id (first event)}
    payloads? (assoc :re-frame.event.payload (wire/->wire (vec (rest event))))))

(defn effects-span-attrs
  "Attributes an event span ends with: what changed in app-db, which
   effects ran, which events it dispatched."
  [db-before effects]
  (let [d (dispatched effects)
        e (effect-ids effects)]
    (cond-> {}
      (contains? effects :db) (assoc :re-frame.db.changed (changed-paths db-before (:db effects) 20))
      (seq e)                 (assoc :re-frame.effects e)
      (seq d)                 (assoc :re-frame.dispatched d))))

(defn tag-cause
  "`event` carrying context `ctx` (and `actor`, when the event has none) on
   its metadata, unless it already names a cause."
  [event ctx actor]
  (if (or (nil? ctx) (:autonomous/trace (meta event)))
    event
    (vary-meta event #(cond-> (assoc % :autonomous/trace ctx)
                        (and actor (not (:autonomous/actor %))) (assoc :autonomous/actor actor)))))

(defn frame-problem
  "nil when `frame` is absent or a frame-id keyword, else why it is not."
  [frame]
  (when-not (or (nil? frame) (keyword? frame))
    (str "a re-frame2 :frame is a frame-id keyword, got " (pr-str frame))))

(defn settle-problem
  "L3 Promote: nil when `settle`, the :settle option of an event tool spec,
   is absent, true, or a map of positive integer :timeout-ms and
   :settle-window-ms (each optional); else why it is not."
  [settle]
  (when-not (or (nil? settle)
                (true? settle)
                (and (map? settle)
                     (every? #{:timeout-ms :settle-window-ms} (keys settle))
                     (every? pos-int? (vals settle))))
    (str ":settle is true or a map of positive integer :timeout-ms and :settle-window-ms, got "
         (pr-str settle))))

(defn event-spec-problem
  "L3 Promote: nil when the settle and dry-run options of event tool `spec`
   are valid, else why not. :settle must satisfy `settle-problem`, :stub-fx
   is a set of fx ids (keywords), and :settle with :async? is refused: a
   queued dispatch answers before its cascade has run."
  [{:keys [settle stub-fx async?]}]
  (or (settle-problem settle)
      (when-not (or (nil? stub-fx) (and (set? stub-fx) (every? keyword? stub-fx)))
        (str ":stub-fx is a set of fx ids (keywords), got " (pr-str stub-fx)))
      (when (and (some? settle) async?)
        ":settle and :async? cannot be combined: a queued dispatch answers before its cascade runs")))

(def option-capabilities
  "Which Host capability each event tool option needs, in the order they
   are checked. :frame has its own rule (frame-problem, kernel/frame-refusal)."
  [[:settle :settle] [:stub-fx :fx-overrides]])

(defn missing-capability
  "L3 Promote: the first option of tool `spec` that needs a capability the
   Host's `capabilities` set lacks, as {:option :capability}; nil when
   nothing is missing. An option that is nil asks for nothing."
  [capabilities spec]
  (some (fn [[option capability]]
          (when (and (some? (get spec option)) (not (contains? capabilities capability)))
            {:option option :capability capability}))
        option-capabilities))

(defn fx-stubs
  "L3 Promote: fx overrides replacing each fx id in `ids` by a no-op, the
   :fx-overrides of a dispatch; nil for no ids. The no-op takes any
   arguments (re-frame 1 passes the value, re-frame2 ctx and value) and
   does nothing."
  [ids]
  (when (seq ids)
    (into {} (map (fn [id] [id (fn [& _] nil)])) ids)))

(defn settle-outcome
  "L3 Promote: what re-frame's settle `result` means for the event with id
   `event-id`, as an Answer. Ok :settled when the cascade settled
   ({:ok? true ...}). Otherwise a refusal, :re-frame/settle-timeout for
   {:ok? false :reason :timeout} and :re-frame/settle-failed for anything
   else, naming the event id and how many cascaded events were seen
   (re-frame's :captured-epochs), never their payloads."
  [event-id result]
  (if (true? (:ok? result))
    (answer/ok :settled)
    (let [seen     (count (:captured-epochs result))
          timeout? (= :timeout (:reason result))]
      (answer/refusal (if timeout? :re-frame/settle-timeout :re-frame/settle-failed)
                      (str "the cascade of " (pr-str event-id)
                           (if timeout? " did not settle before its timeout; " " did not settle; ")
                           seen " cascaded events were seen")
                      {:event-id event-id :events-seen seen}))))

(def probe-stubbed
  "The effects a probe always stubs besides the ones it is asked to: :db,
   so app-db is untouched, and the dispatch effects, so no event the
   probed event asks for runs."
  #{:db :dispatch :dispatch-n :dispatch-later})

(defn probe-overrides
  "L3 Promote: the fx overrides of a probe that also stubs fx `ids`."
  [ids]
  (fx-stubs (into probe-stubbed ids)))

(defn probe-report
  "L3 Promote: what the event with id `event-id` asked for, read from its
   `effects`: the effect ids (`effect-ids`, :db not among them), the ids of
   the events it dispatches (`dispatched`) and :db?, whether it would have
   changed app-db. No payload is shown."
  [event-id effects]
  {:event-id   event-id
   :effects    (effect-ids effects)
   :dispatched (dispatched effects)
   :db?        (contains? effects :db)})
