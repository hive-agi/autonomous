(ns autonomous.domain.journal
  "The runtime's bounded memory of what happened: a sequenced ring of
   entries. Sequence numbers only grow, so a reader resumes from the last
   number it saw. Pure.

   CallEntry  the entry of one tool call: actor, tool, outcome and duration,
              plus the CallDetail the app opted into: the session, the args
              as sent with redacted paths, an Ok call's answer, the
              refusal, each bounded."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.string :as str]))

(def empty-journal {:seq 0 :entries []})

(def default-cap 500)

(defn append
  "The journal after appending `entry` at time `at`, keeping the newest `cap`
   entries. The entry gets the next sequence number."
  [journal entry at cap]
  (let [n  (inc (:seq journal))
        es (conj (:entries journal) (assoc entry :seq n :at at))
        es (if (> (count es) cap) (subvec es (- (count es) cap)) es)]
    {:seq n :entries es}))

(defn since
  "Entries with a sequence number above `since` (nil reads from the start),
   at most `limit` (nil means 100), oldest first, with the newest number."
  [journal since limit]
  {:seq     (:seq journal)
   :entries (into [] (comp (filter #(> (:seq %) (or since 0)))
                           (take (or limit 100)))
                  (:entries journal))})

(def redacted "<redacted>")

(defn- key-text
  "L0: the text of map key or path step `k`, a keyword's without its colon."
  [k]
  (if (keyword? k) (subs (str k) 1) (str k)))

(defn- names-key?
  "L0: does path step `step` name map key `k`? Keys are compared by name, so
   :token names :token, \"token\" and :user/token; a step with a namespace
   names only the key with the same whole text."
  [step k]
  (or (= step k)
      (= (key-text step) (key-text k))
      (and (or (keyword? k) (symbol? k)) (= (key-text step) (name k)))))

(defn- mask-path
  "L1: `v` with the value at `path` replaced by `replacement`; the empty
   path is `v` itself. Maps (every key `(names? step key)` answers true for)
   and vectors are stepped through: a missing key, an index out of range or
   a non-integer step into a vector is an absent path and adds nothing.
   nil holds nothing to hide and is kept. Any other value the path stops at before it is consumed (a string, a
   set, a number) is masked whole, because the path promised a secret
   somewhere inside it. Never throws."
  [names? replacement v path]
  (if (empty? path)
    replacement
    (let [[k & more] path]
      (cond
        (map? v)    (reduce (fn [m mk] (assoc m mk (mask-path names? replacement (get m mk) more)))
                            v (filterv #(names? k %) (keys v)))
        (vector? v) (if (and (int? k) (< -1 k (count v)))
                      (assoc v k (mask-path names? replacement (nth v k) more))
                      v)
        (nil? v)    v
        :else       replacement))))

(defn redact-paths
  "`m` with the value at every path of `paths` (vectors of keys or
   indices) replaced by `replacement`, default `redacted`. Keys are
   compared by name: [:token] also masks the string key token and
   :user/token. A path that
   misses a map key or a vector index adds nothing; the empty path
   replaces `m` itself. A path that stops at any other non-nil value
   before it is consumed (a string where a vector of cookies was
   expected, a set) masks that whole value: it is never kept as absent.
   Give it a wire-form value (wire/->wire), where every seq and list is
   a vector the path's indices reach."
  ([m paths] (redact-paths m paths redacted))
  ([m paths replacement]
   (reduce (partial mask-path names-key? replacement) m paths)))

(defn redact-exact
  "`redact-paths` with keys compared exactly: [:id] masks :id, and neither
   \"id\" nor :owner/id. For a value that is used, not only kept: a tool's
   output, a refusal's data, the args a human is asked about."
  ([m paths] (redact-exact m paths redacted))
  ([m paths replacement]
   (reduce (partial mask-path = replacement) m paths)))

(def max-detail-items
  "The most items a journaled detail value (:args, :answer or :error) keeps in
   any sequence or set; shared, so none of them can blow up an entry (the
   ledger prints the whole entry as one string)."
  wire/max-items)

(def max-detail-chars
  "The longest string kept in a journaled detail value (:args, :answer or
   :error); the rest is cut and cut-marker appended."
  1000)

(def max-detail-nodes
  "The most values, at every depth together, one journaled detail value keeps."
  (* 2 max-detail-items))

(def max-detail-text
  "The most characters of strings, keywords and keys, together, one journaled
   detail value keeps."
  100000)

(def max-detail-depth
  "How deep the collections of a journaled detail value nest; what lies deeper
   is replaced by cut-marker."
  100)

(def cut-marker
  "L0: what a string the journal's size bound cut ends with."
  "<cut>")

(defn shown
  "L0 Promote: `v` in wire form for a trace or the journal: a list cut at
   wire/max-items ends with cut-marker."
  [v]
  (letfn [(marked [x]
            (cond
              (map? x)    (into {} (map (fn [[k y]] [k (marked y)])) x)
              (set? x)    (into #{} (map marked) x)
              (vector? x) (cond-> (mapv marked x) (wire/cut? x) (conj cut-marker))
              :else       x))]
    (marked (wire/->wire v))))

(defn marked?
  "L1: does wire-form `v` hold a value or a key that redaction masked or the
   size bound cut, at any depth?"
  [v]
  (cond
    (string? v) (or (= redacted v) (str/ends-with? v cut-marker))
    (map? v)    (boolean (some (fn [[k x]] (or (marked? k) (marked? x))) v))
    (coll? v)   (boolean (some marked? v))
    :else       false))

(defn- bounded-detail
  "L0 Promote: `v` in wire form, bounded for the journal, the one definition
   shared by :args, :answer, :error and :caller. Any collection, a map
   included, keeps its first max-detail-items; any string, keyword or key its
   first max-detail-chars (as a string, cut-marker appended); all of it
   together max-detail-nodes values and max-detail-text characters, nested
   max-detail-depth deep. Answers [bounded cut?]; cut? is true when anything
   was cut or dropped. Reads no more of an endless sequence than it keeps."
  [v]
  (let [cut?  (volatile! false)
        nodes (volatile! max-detail-nodes)
        chars (volatile! max-detail-text)]
    (letfn [(cut [x] (vreset! cut? true) x)
            (text [x s]
              (let [room (min max-detail-chars @chars)
                    n    (count s)]
                (vswap! chars - (min n room))
                (if (> n room) (cut (str (wire/cut-text s room) cut-marker)) x)))
            (fill [to depth step x]
              (loop [acc (transient to), xs (seq x), n 0]
                (cond
                  (nil? xs) (persistent! acc)
                  (or (= n max-detail-items) (not (pos? @nodes)) (not (pos? @chars)))
                  (cut (persistent! acc))
                  :else (do (vswap! nodes dec)
                            (recur (conj! acc (step depth (first xs))) (next xs) (inc n))))))
            (entry [depth [k y]]
              (let [k    (if (or (keyword? k) (string? k)) k (str k))
                    kept (text k (if (keyword? k) (key-text k) k))]
                [kept (if (= k kept) (walk depth y) (cut cut-marker))]))
            (walk [depth x]
              (cond
                (or (nil? x) (boolean? x) (int? x) (double? x)) x
                (string? x)                      (text x x)
                (or (keyword? x) (symbol? x))    (text x (str x))
                (number? x)                      (text x (str x))
                (or (uuid? x) (inst? x))         x
                (and (coll? x) (zero? depth))    (cut cut-marker)
                (map? x)                         (fill {} (dec depth) entry x)
                (set? x)                         (fill #{} (dec depth) walk x)
                (sequential? x)                  (do (when (wire/cut? x) (cut x))
                                                     (fill [] (dec depth) walk x))
                (wire/exception-data x)          (walk depth (wire/exception-data x))
                :else                            (let [w (wire/->wire x)]
                                                   (if (coll? w) (walk depth w) (text w (str w))))))]
      (let [bounded (walk max-detail-depth v)]
        [bounded @cut?]))))

(def ^:private entry-parts
  "The first steps that send a :redact path into another part of the entry
   than the args."
  #{:answer :error :caller :approval})

(defn- paths-under
  "L0: the rests of the `redact` paths that start at `part`."
  [part redact]
  (into [] (comp (filter #(= part (first %))) (map rest)) redact))

(defn- mask-echoes
  "L0: map `m` with the `redact` paths that point into the args masked inside
   every map it holds under a key named input or args: the args, echoed. Any
   other `m` is unchanged."
  [m redact]
  (let [paths (into [] (remove #(contains? entry-parts (first %))) redact)]
    (if (and (map? m) (seq paths))
      (into m (keep (fn [[k v]]
                      (when (and (map? v) (contains? #{"input" "args"} (key-text k)))
                        [k (redact-paths v paths)])))
            m)
      m)))

(defn- with-answer
  "L0 Promote: `entry` with the Ok value of Answer `ans` kept as :answer, in
   wire form, bounded by the shared detail bound (bounded-detail), with the
   :redact paths that start at :answer masked inside it, the paths into the
   args masked where it echoes them (mask-echoes), and
   :answer/truncated? true when the bound cut it. An Ok answers only: a
   Pending or a refusal leaves the entry unchanged. Total: never throws."
  [entry ans detail]
  (if (answer/ok? ans)
    (let [redact       (:redact detail)
          [value cut?] (bounded-detail (:ok ans))]
      (cond-> (assoc entry :answer (-> (mask-echoes value redact)
                                       (redact-paths (paths-under :answer redact))))
        cut? (assoc :answer/truncated? true)))
    entry))

(defn- with-error
  "L0 Promote: `entry` with the refusal of Answer `ans` kept as :error,
   bounded by the shared detail bound (bounded-detail), with the :redact
   paths that start at :error masked inside it, the paths into the args
   masked where its :data echoes them (mask-echoes), and :error/truncated?
   true when the bound cut it. A refusal only: an Ok or a Pending leaves the
   entry unchanged. Total: never throws."
  [entry ans detail]
  (if (answer/refused? ans)
    (let [redact       (:redact detail)
          [value cut?] (bounded-detail (:error ans))
          value        (if (map? (:data value)) (update value :data mask-echoes redact) value)]
      (cond-> (assoc entry :error (redact-paths value (paths-under :error redact)))
        cut? (assoc :error/truncated? true)))
    entry))

(defn- with-caller
  "L0 Promote: `entry` with the caller coordinate of `detail` kept as :caller,
   bounded by the shared detail bound (bounded-detail) and :redact paths that
   start at :caller masked inside it, :caller/truncated? true when the bound
   cut it. Recorded whenever detail carries one, independent of the :args? and
   :answers? flags: it is coordinates, not content. Absent otherwise, so an
   entry without a caller is unchanged. Total: never throws."
  [entry detail]
  (if-let [c (:caller detail)]
    (let [[value cut?] (bounded-detail c)]
      (cond-> (assoc entry :caller (redact-paths value (paths-under :caller (:redact detail))))
        cut? (assoc :caller/truncated? true)))
    entry))

(defn- with-approval
  "L0 Promote: `entry` with the human Decision Answer `ans` carries as
   :autonomous/approval metadata, as :approval {:decision :approver :ms},
   whenever there is one. CallDetail :redact paths that start with
   :approval mask inside it, as the other paths mask inside the args."
  [entry ans detail]
  (if-let [d (:autonomous/approval (meta ans))]
    (assoc entry :approval (:approval (redact-paths {:approval d} (:redact detail))))
    entry))

(defn call-entry
  "The CallEntry of a call of `tool-name` with `args` by `grant` that ended in
   Answer `ans` after `ms`. A Pending answer's id is always kept as :pending,
   so the call joins the :autonomous/settled entry that says how it ended.
   `detail` is the app's CallDetail, nil for none: with it the entry carries
   the grant's session; with :caller the agent step that issued the call,
   bounded, :redact paths under :caller masked, :caller/truncated? when cut;
   with :args? the args as sent, bounded, :redact paths replaced,
   :args/truncated? true when the bound cut them; with :answers? an Ok
   answer's value, bounded, :redact paths under :answer masked,
   :answer/truncated? when cut; with :errors? a refusal's :error, bounded,
   :redact paths under :error masked, :error/truncated? when cut."
  [tool-name args grant ans ms detail]
  (let [[bounded cut?] (when (:args? detail) (bounded-detail (or args {})))]
    (cond-> {:kind    :autonomous/call
             :actor   (:actor grant)
             :tool    tool-name
             :outcome (answer/outcome ans)
             :ms      ms}
      (answer/pending? ans)
      (assoc :pending (:pending ans))

      (and detail (:session grant))
      (assoc :session (:session grant))

      (:args? detail)
      (assoc :args (redact-paths bounded (:redact detail)))

      (and (:args? detail) cut?)
      (assoc :args/truncated? true)

      (and (:answers? detail) (answer/ok? ans))
      (with-answer ans detail)

      (and (:errors? detail) (answer/refused? ans))
      (with-error ans detail)

      :always
      (with-caller detail)

      :always
      (with-approval ans detail))))

(defn settled-entry
  "The entry saying how the async call parked as `id` ended: Answer `ans`.
   With the app's CallDetail :errors? on, a refusal's :error is kept,
   bounded, :redact paths under :error masked, :error/truncated? when cut,
   as call-entry keeps it for a call refused at once; with :answers? on, an Ok
   answer's value is kept, bounded, :redact paths under :answer masked,
   :answer/truncated? when cut, as call-entry keeps it. A human approval
   Decision the answer carries is kept as :approval (see call-entry)."
  [id ans detail]
  (cond-> {:kind    :autonomous/settled
           :pending id
           :outcome (answer/outcome ans)}
    (and (:answers? detail) (answer/ok? ans))
    (with-answer ans detail)

    (and (:errors? detail) (answer/refused? ans))
    (with-error ans detail)

    :always
    (with-approval ans detail)))

(defn unrecorded-decision
  "The human Decision `d` (an :autonomous/approval map, or nil) reduced to
   what can be journaled without redaction: :decision when it is a
   keyword, :ms when it is a number, and :approver always as `redacted`.
   nil when `d` is not a map. Total: never throws."
  [d]
  (when (map? d)
    (cond-> {}
      (keyword? (:decision d)) (assoc :decision (:decision d))
      (number? (:ms d))        (assoc :ms (:ms d))
      (contains? d :approver)  (assoc :approver redacted))))

(defn unrecorded-entry
  "The :autonomous/settled entry of parked `id` whose answer could not be
   recorded: outcome :settle-failed, plus :approval (see
   `unrecorded-decision`) when Answer `ans` carries a human Decision as
   :autonomous/approval metadata. Reads no CallDetail and redacts nothing.
   Total: never throws."
  [id ans]
  (let [d (unrecorded-decision (:autonomous/approval (meta ans)))]
    (cond-> {:kind :autonomous/settled :pending id :outcome :settle-failed}
      (some? d) (assoc :approval d))))

(defn settle-committed?
  "Has the settle of parked `id` committed, given its parked entry
   `parked` (nil once collected or expired) and `journal`? The parked
   entry's status decides while the entry is there: :pending is no, even
   beside a stale :autonomous/settled entry for the same id (ids restart
   when the runtime is cleared); :settled is yes, even when the journal's
   cap has evicted its entry. Only an id no longer parked is decided by
   the journal holding an :autonomous/settled entry for it. Pure."
  [journal parked id]
  (case (:status parked)
    :pending false
    :settled true
    (boolean (some #(and (= :autonomous/settled (:kind %)) (= id (:pending %)))
                   (:entries journal)))))
