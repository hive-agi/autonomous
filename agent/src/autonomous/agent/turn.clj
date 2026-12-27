(ns autonomous.agent.turn
  "The agent turn loop: one prompt in, updates out, a stop reason back.

   Pure as data first: history is a vector of neutral messages
   (autonomous.agent.model), decisions (stop reason, tool name mapping,
   history trimming, picture limiting, result cutting) are pure functions.
   The loop does I/O only at its edges, through three functions given in its
   context: the model port, MCP tool servers (propolis.mcp.ports) and
   `emit!` (one ACP SessionUpdate map).

   ACP rules of the turn:
   - prompt appends the person's message and loops: ask the model, emit
     agent_message_chunk, run the calls one after the other, append their
     results, ask again, until there are no calls;
   - every call emits tool_call (in_progress) then tool_call_update
     (completed or failed) with content;
   - unknown tool, unreadable arguments, error value or exception becomes a
     failed update and a tool message that tells the model what was wrong,
     and the loop goes on; nothing throws out of a port;
   - stop reasons end_turn, max_tokens (:length), refusal (:refused),
     max_turn_requests (steps used up), cancelled; past :turn-ms the turn
     ends like cancelled steps do but answers an error value;
   - every assistant call has exactly one result, always, so history stays
     valid after a cancel, a step limit or an error."
  (:require [autonomous.agent.model :as model]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [propolis.core.content :as content]
            [propolis.core.errors :as errors]
            [propolis.mcp.ports :as mcp]))

(def default-limits
  "Bounds of one turn when the agent names none."
  {:steps 24 :turn-ms 300000 :result-chars 24000 :history-chars 200000 :pictures 8})

(def default-context
  "Model context size reported in usage_update when :limits :context is
   absent."
  128000)

;; ===========================================================================
;; Tool names and the tool registry

(defn safe-name?
  "True when `s` may go on the model wire as a tool name:
   ^[a-zA-Z0-9_-]{1,64}$."
  [s]
  (and (string? s) (boolean (re-matches #"[a-zA-Z0-9_-]{1,64}" s))))

(defn- sanitize-name
  [s]
  (let [cleaned (str/replace (str s) #"[^a-zA-Z0-9_-]" "_")
        base (if (str/blank? cleaned) "tool" cleaned)]
    (subs base 0 (min 64 (count base)))))

(defn- unique-name
  [base used]
  (if-not (contains? used base)
    base
    (loop [n 2]
      (let [suffix (str "-" n)
            stem (subs base 0 (min (count base) (- 64 (count suffix))))
            cand (str stem suffix)]
        (if (contains? used cand) (recur (inc n)) cand)))))

(defn assign-wire-names
  "Give each entry {:real name} a unique safe wire name. Answers the entries
   with a :wire key added, in order."
  [entries]
  (:entries
   (reduce (fn [{:keys [used] :as acc} e]
             (let [r (:real e)
                   base (if (safe-name? r) r (sanitize-name r))
                   w (unique-name base used)]
               (-> acc
                   (update :used conj w)
                   (update :entries conj (assoc e :wire w)))))
           {:used #{} :entries []}
           entries)))

(defn list-servers
  "Every tool of every MCP server, listed again on each call:
   [{:server s :real name :tool tool-map}]. A server whose listing fails
   (error value or exception) contributes no tools; nothing throws."
  [servers]
  (vec
   (mapcat (fn [server]
             (try
               (let [r (mcp/list-tools server {})]
                 (if (errors/error? r)
                   []
                   (mapv (fn [t] {:server server :real (:name t) :tool t})
                         (or (:tools r) []))))
               (catch Throwable _ [])))
           servers)))

(defn registry
  "Tool registry of `servers`: {:entries [..] :by-wire {wire entry}
   :defs [tool definition sent to the model]}."
  [servers]
  (let [entries (assign-wire-names (list-servers servers))]
    {:entries entries
     :by-wire (into {} (map (juxt :wire identity)) entries)
     :defs (mapv (fn [{:keys [wire tool]}]
                   {:name wire
                    :description (:description tool)
                    :input-schema (or (:inputSchema tool) {:type "object"})})
                 entries)}))

(defn tool-kind
  "ACP tool kind of MCP tool `tool`: readOnlyHint true gives \"read\",
   destructiveHint true gives \"delete\", else \"edit\"."
  [tool]
  (let [a (:annotations tool)]
    (cond
      (true? (:readOnlyHint a)) "read"
      (true? (:destructiveHint a)) "delete"
      :else "edit")))

(defn tool-title
  "Title of MCP tool `tool`: its :title, else its :name."
  [tool]
  (or (:title tool) (:name tool)))

;; ===========================================================================
;; History: sizes, whole-turn dropping, pictures, cutting results

(defn block-chars [b]
  (case (:content/kind b)
    :text (count (str (:text b)))
    :resource (+ (count (str (or (:text b) ""))) (count (str (or (:uri b) ""))))
    :resource-link (+ (count (str (or (:name b) ""))) (count (str (or (:uri b) ""))))
    0))

(defn message-chars [m]
  (case (:role m)
    (:user :tool) (reduce + 0 (map block-chars (:content m)))
    :assistant (+ (count (str (or (:text m) "")))
                  (reduce (fn [n c]
                            (+ n (count (str (:name c))) (count (str (:id c)))
                               (count (str (or (:unreadable c)
                                               (when (some? (:arguments c))
                                                 (json/write-str (:arguments c)))
                                               "")))))
                          0
                          (:calls m)))
    0))

(defn split-turns
  "Split `messages` into turns. A turn begins at a :user message and holds
   the assistant and tool messages that follow it."
  [messages]
  (loop [ms (seq messages) acc [] cur nil]
    (if-not ms
      (if cur (conj acc cur) acc)
      (let [m (first ms)]
        (if (= :user (:role m))
          (recur (next ms) (if cur (conj acc cur) acc) [m])
          (recur (next ms) acc (if cur (conj cur m) [m])))))))

(defn trim-history
  "History `messages` cut to history-chars: whole old turns are dropped,
   never half of one; the newest turn always stays."
  ([messages] (trim-history messages (:history-chars default-limits)))
  ([messages history-chars]
   (let [ts (vec (split-turns messages))
         sizes (mapv (fn [t] (reduce + 0 (map message-chars t))) ts)
         limit (or history-chars (:history-chars default-limits))]
     (if (<= (count ts) 1)
       (vec messages)
       (loop [i 0 total (reduce + 0 sizes)]
         (if (and (< (inc i) (count ts)) (> total limit))
           (recur (inc i) (- total (nth sizes i)))
           (vec (apply concat (subvec ts i)))))))))

(defn limit-pictures
  "Messages with only the newest `n` pictures kept; older images become a
   text block [picture]."
  [messages n]
  (let [n (long (or n 0))
        seen (atom 0)]
    (vec
     (reverse
      (for [m (reverse messages)]
        (if (#{:user :tool} (:role m))
          (update m :content
                  (fn [blocks]
                    (vec (reverse
                          (for [b (reverse (or blocks []))]
                            (if (= :image (:content/kind b))
                              (do (swap! seen inc)
                                  (if (> @seen n)
                                    {:content/kind :text :text "[picture]"}
                                    b))
                              b))))))
          m))))))

(defn cut-result
  "Cut neutral `blocks` at `max-chars` text characters; text cut away is
   reported by a trailing text block that says how much. Answers
   [blocks cut-chars]."
  [blocks max-chars]
  (let [max-chars (long (or max-chars 0))]
    (loop [bs (seq blocks) budget max-chars out [] cut 0]
      (if-let [b (first bs)]
        (if (= :text (:content/kind b))
          (let [t (str (:text b)) n (count t)]
            (if (<= n budget)
              (recur (next bs) (- budget n) (conj out b) cut)
              (let [out (if (pos? budget) (conj out {:content/kind :text :text (subs t 0 budget)}) out)]
                (recur (next bs) 0 out (+ cut (- n budget))))))
          (recur (next bs) budget (conj out b) cut))
        (if (pos? cut)
          [(conj out {:content/kind :text :text (str "[result cut: " cut " characters omitted]")}) cut]
          [out 0])))))

;; ===========================================================================
;; Messages: appending, content conversion

(defn append-user
  "Append the person's message (neutral content `blocks`) to `messages`. A
   user message right after another user message merges into it, so roles
   stay legal after a turn that ended before the model answered."
  [messages blocks]
  (if (= :user (:role (peek messages)))
    (conj (pop messages) (update (peek messages) :content into blocks))
    (conj (vec messages) {:role :user :content (vec blocks)})))

(defn mcp->neutral
  "MCP content blocks -> neutral blocks (unsupported kinds dropped)."
  [items]
  (into []
        (keep (fn [c]
                (when (map? c)
                  (let [b (content/mcp-content->block c)]
                    (when (:content/kind b) b)))))
        (or items [])))

(defn neutral->acp-block
  "Neutral block -> ACP ContentBlock map, or nil when ACP has none for it."
  [b]
  (if (= :resource (:content/kind b))
    (let [r (cond-> {:uri (str (or (:uri b) ""))}
              (:text b) (assoc :text (:text b))
              (and (:bytes b) (not (:text b))) (assoc :blob (:bytes b))
              (:media-type b) (assoc :mimeType (:media-type b)))]
      (cond-> {:type "resource" :resource r}
        (:metadata b) (assoc :_meta (:metadata b))))
    (let [a (content/->acp-block b)]
      (when (:type a) a))))

(defn- acp-content
  "ToolCallContent vector for neutral `blocks`; empty content answers one
   text placeholder."
  [blocks]
  (let [items (into []
                    (keep (fn [b]
                            (when-let [a (neutral->acp-block b)]
                              {:type "content" :content a})))
                    blocks)]
    (if (seq items)
      items
      [{:type "content" :content {:type "text" :text "(no output)"}}])))

;; ===========================================================================
;; Tool calls

(defn- copy-of?
  "Whether neutral `blocks` say no more than structured content `sc`: MCP has a
   server repeat it as one text of JSON, and a value that is not an object is
   {:result value} there."
  [blocks sc]
  (let [[{:keys [text] :content/keys [kind]} & more] blocks]
    (or (empty? blocks)
        (and (= :text kind) (nil? more)
             (let [v (try (json/read-str text :key-fn keyword) (catch Exception _ ::none))]
               (or (= sc v) (= sc {:result v})))))))

(defn call-payload
  "Run one MCP tool call of `entry` with `args`. Answers {:status
   \"completed\"|\"failed\", :blocks [neutral blocks]} and never throws."
  [entry args]
  (let [server (:server entry)
        real (:real entry)]
    (try
      (let [r (mcp/call-tool server {:name real :arguments args})]
        (cond
          (errors/error? r)
          {:status "failed"
           :blocks [{:content/kind :text
                     :text (str "Tool " real " failed: " (or (:message r) "error"))}]}

          (:isError r)
          (let [blocks (mcp->neutral (:content r))
                blocks (if (seq blocks)
                         blocks
                         [{:content/kind :text :text "the tool reported an error"}])]
            {:status "failed" :blocks blocks})

          :else
          (let [blocks (mcp->neutral (:content r))
                sc (:structuredContent r)]
            {:status "completed"
             :blocks (if (and (some? sc) (copy-of? blocks sc))
                       [{:content/kind :text :text (model/json-text sc)}]
                       blocks)})))
      (catch Throwable e
        {:status "failed"
         :blocks [{:content/kind :text
                   :text (str "Tool " real " threw: " (or (ex-message e) (.getName (class e))))}]}))))

(defn- skipped-text [reason]
  (case reason
    :cancelled "The person stopped this turn before this call ran."
    :timeout "The turn ran out of time before this call ran."
    "This call did not run."))

(defn execute-call
  "Run one model tool call and emit its two updates. Answers the neutral
   content blocks of its tool message (text cut at :result-chars)."
  [ctx call]
  (let [{:keys [emit! limits by-wire]} ctx
        id (:id call)
        wire (:name call)
        known (get by-wire wire)
        args (:arguments call)
        raw-input (if (map? args) args {})
        title (if known (tool-title (:tool known)) wire)
        kind (if known (tool-kind (:tool known)) "other")
        real (if known (:real known) wire)]
    (emit! {:sessionUpdate "tool_call"
            :toolCallId id
            :title (str title)
            :name (str real)
            :kind kind
            :status "in_progress"
            :rawInput raw-input})
    (let [blocks
          (cond
            (nil? known)
            [{:content/kind :text
              :text (str "Unknown tool: " wire ". No tool of that name is available.")}]

            (:unreadable call)
            [{:content/kind :text
              :text (str "The arguments for tool " real " were not valid JSON: "
                         (:unreadable call)
                         ". Send a JSON object that matches the tool schema.")}]

            :else
            (let [{:keys [status blocks]} (call-payload known args)]
              (emit! {:sessionUpdate "tool_call_update"
                      :toolCallId id
                      :status status
                      :content (acp-content blocks)})
              blocks))
          failed? (or (nil? known) (some? (:unreadable call)))]
      (when failed?
        (emit! {:sessionUpdate "tool_call_update"
                :toolCallId id
                :status "failed"
                :content (acp-content blocks)}))
      (first (cut-result blocks (:result-chars limits))))))

(defn- append-skipped
  "Append one tool message per call in `calls` saying the call did not run."
  [messages calls reason]
  (into (vec messages)
        (map (fn [c]
               {:role :tool
                :id (:id c)
                :name (:name c)
                :content [{:content/kind :text :text (skipped-text reason)}]}))
        calls))

(defn- run-calls
  "Run `calls` in order, appending one tool message per call. Stops early,
   giving the remaining calls a result that says why. Answers
   {:messages ms :stopped nil|:cancelled|:timeout}."
  [ctx messages calls]
  (loop [ms (vec messages) cs (seq calls)]
    (if-not cs
      {:messages ms :stopped nil}
      (cond
        ((:cancelled? ctx))
        {:messages (append-skipped ms cs :cancelled) :stopped :cancelled}

        ((:timed-out? ctx))
        {:messages (append-skipped ms cs :timeout) :stopped :timeout}

        :else
        (let [c (first cs)
              blocks (execute-call ctx c)
              tmsg {:role :tool :id (:id c) :name (:name c) :content blocks}]
          (recur (conj ms tmsg) (next cs)))))))

;; ===========================================================================
;; The turn loop

(defn generated-call-id
  "A tool-call id for a call the model gave none. Random, never reused, so
   a host that keeps calls by toolCallId never overwrites an older row."
  []
  (str "call_" (random-uuid)))

(defn normalize-call
  "One model call as a history call: string :id (the model's own id kept as
   it is; a fresh `generated-call-id` when the model gave none), string
   :name, :arguments map or :unreadable raw text."
  [call _idx]
  (let [i (:id call)
        id (if (some? i) (str i) (generated-call-id))
        args (:arguments call)]
    (cond-> {:id id :name (str (:name call))}
      (some? (:unreadable call)) (assoc :unreadable (str (:unreadable call)))
      (and (nil? (:unreadable call)) (some? args) (not (map? args)))
      (assoc :unreadable (json/write-str args))
      (and (nil? (:unreadable call)) (map? args)) (assoc :arguments args))))

(defn- usage-numbers? [u]
  (and (map? u) (number? (:in u)) (number? (:out u))))

(defn- add-usage [acc u]
  (if (usage-numbers? u)
    (-> acc (update :in + (long (:in u))) (update :out + (long (:out u))))
    acc))

(defn- prompt-response [stop usage]
  {:stopReason stop
   :_meta {"usage" {"in" (long (or (:in usage) 0)) "out" (long (or (:out usage) 0))}}})

(defn- stop-reason-of [stop]
  (case stop
    :length "max_tokens"
    :refused "refusal"
    "end_turn"))

(defn- emit-remaining!
  "Emit the part of answer text `text` that was not already given to on-text
   (`emitted` is the text on-text was given)."
  [emit! text emitted]
  (when (and (string? text) (pos? (count text)))
    (let [rest (cond
                 (str/blank? emitted) text
                 (str/starts-with? text emitted) (subs text (count emitted))
                 :else "")]
      (when (pos? (count rest))
        (emit! {:sessionUpdate "agent_message_chunk"
                :content {:type "text" :text rest}})))))

(defn- timeout-error [limits]
  (errors/error :jsonrpc/internal-error
                {:message (str "This turn passed its " (:turn-ms limits)
                               " ms time limit (turn-ms) and was stopped.")}))

(defn- run-loop
  "Drive the turn loop. Answers {:outcome response-or-error :messages ms}."
  [{:keys [model limits context system safe-emit! cancel? timed-out?
           tool-defs by-wire]} messages0]
  (let [call-ctx {:emit! safe-emit! :limits limits :cancelled? cancel?
                  :timed-out? timed-out? :by-wire by-wire}
        step-loop
        (fn step-loop [messages steps usage]
          (cond
            (cancel?) {:outcome (prompt-response "cancelled" usage) :messages messages}
            (timed-out?) {:outcome (timeout-error limits) :messages messages}
            (>= steps (long (:steps limits)))
            {:outcome (prompt-response "max_turn_requests" usage) :messages messages}
            :else
            (let [emitted (atom "")
                  on-text (fn [s]
                            (when (string? s)
                              (swap! emitted str s)
                              (safe-emit! {:sessionUpdate "agent_message_chunk"
                                           :content {:type "text" :text s}})))
                  req {:system system
                       :messages (limit-pictures (trim-history messages (:history-chars limits))
                                                 (:pictures limits))
                       :tools tool-defs
                       :on-text on-text
                       :cancelled? cancel?}
                  ans (try
                        (model/answer model req)
                        (catch Throwable e
                          (errors/error :jsonrpc/internal-error
                                        {:message (str "model call threw: "
                                                       (or (ex-message e) (.getName (class e))))})))]
              (if (errors/error? ans)
                {:outcome ans :messages messages}
                (let [ans-usage (:usage ans)
                      usage' (add-usage usage ans-usage)
                      _ (when (usage-numbers? ans-usage)
                          (safe-emit! {:sessionUpdate "usage_update"
                                       :used (long (+ (:in usage') (:out usage')))
                                       :size (long context)}))
                      text (:text ans)
                      _ (emit-remaining! safe-emit! text @emitted)
                      calls (vec (mapv normalize-call (:calls ans) (range)))
                      amsg (cond-> {:role :assistant :text text}
                             (seq calls) (assoc :calls calls))
                      messages' (conj messages amsg)]
                  (cond
                    (cancel?)
                    {:outcome (prompt-response "cancelled" usage')
                     :messages (append-skipped messages' calls :cancelled)}

                    (timed-out?)
                    {:outcome (timeout-error limits)
                     :messages (append-skipped messages' calls :timeout)}

                    (empty? calls)
                    {:outcome (prompt-response (stop-reason-of (:stop ans)) usage')
                     :messages messages'}

                    :else
                    (let [{run-ms :messages stopped :stopped} (run-calls call-ctx messages' calls)]
                      (cond
                        (= stopped :cancelled)
                        {:outcome (prompt-response "cancelled" usage') :messages run-ms}

                        (= stopped :timeout)
                        {:outcome (timeout-error limits) :messages run-ms}

                        :else
                        (step-loop run-ms (inc steps) usage')))))))))]
    (step-loop messages0 0 {:in 0 :out 0})))

(defn run-turn
  "Run one turn for `user-blocks` (neutral content blocks).

   ctx: {:history (atom [messages]), :model IModel, :servers [mcp-server],
         :limits limits, :context context-size, :system string,
         :emit! (fn [SessionUpdate]), :cancelled? (fn [] bool),
         :now-ms (fn [] epoch-ms)}.

   Answers a PromptResponse map or a propolis error value. `:history` is
   updated (whole old turns trimmed) whatever the outcome."
  [{:keys [history model servers limits context system emit! cancelled? now-ms]} user-blocks]
  (let [limits (merge default-limits limits)
        context (or context default-context)
        safe-emit! (fn [u] (try (emit! u) (catch Throwable _ nil)))
        messages0 (append-user @history user-blocks)
        deadline (+ (long (now-ms)) (long (:turn-ms limits)))
        cancel? (fn [] (try (boolean (cancelled?)) (catch Throwable _ false)))
        timed-out? (fn [] (>= (long (now-ms)) deadline))
        reg (try (registry servers) (catch Throwable _ {:defs [] :by-wire {}}))
        ctx {:model model :limits limits :context context :system system
             :safe-emit! safe-emit! :cancel? cancel? :timed-out? timed-out?
             :tool-defs (:defs reg) :by-wire (:by-wire reg)}
        result (try
                 (run-loop ctx messages0)
                 (catch Throwable e
                   {:outcome (errors/error :jsonrpc/internal-error
                                           {:message (str "turn failed: "
                                                          (or (ex-message e) (.getName (class e))))})
                    :messages messages0}))]
    (reset! history (trim-history (:messages result) (:history-chars limits)))
    (:outcome result)))
