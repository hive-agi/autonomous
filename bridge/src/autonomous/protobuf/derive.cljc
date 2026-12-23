(ns autonomous.protobuf.derive
  "Collect + Promote: the unary methods of a protobuf descriptor image an
   author OPTS IN to, as tool specs. Pure: answers {:ok [[id spec] ...]} or
   a refusal.

   Opt-in only. A method is a tool when its autonomous.v1.tool option says
   expose is true, or when opts :expose names it (\"pkg.Service/Method\").
   Nothing else is exposed, so a new rpc never reaches an agent by accident.
   A name in :expose the image does not have is refused, and so is a
   streaming method that is asked for: never dropped silently. Two methods
   that would share one tool name are refused too.

   The input schema is the protobuf message's JSON Schema and the malli form
   that validates the same arguments (autonomous.protobuf.schema). The tool
   carries what the codec needs to address the method: its full name, its
   input and output message types."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.naming :as naming]
            [autonomous.protobuf.descriptor :as d]
            [autonomous.protobuf.schema :as schema]
            [clojure.string :as str]))

(def kind
  "The tool kind derived tools carry; autonomous.protobuf.invoke runs it."
  :protobuf/method)

(def source-kind
  "The autonomous.spi/derive-surface source kind of a descriptor image."
  :protobuf/descriptor-set)

(defn- expose-cfg
  "The :expose option as {method-name cfg}, or a refusal when it is neither
   a map nor a collection of method names."
  [opts]
  (let [e (:expose opts)]
    (cond
      (nil? e)  (answer/ok {})
      (map? e)  (answer/ok e)
      (coll? e) (answer/ok (into (array-map) (map (fn [n] [n {}])) e))
      :else (answer/refusal :protobuf/bad-expose
                           "opts :expose must be a map of method name to options, or a collection of method names"))))

(defn- exposed-option?
  "True when the method's autonomous.v1.tool option says expose true."
  [method-entry]
  (true? (get-in method-entry [:options "expose"])))

(defn- streaming?
  "True when the method is client-streaming or server-streaming."
  [method-entry]
  (let [m (:descriptor method-entry)]
    (or (true? (get m "clientStreaming")) (true? (get m "serverStreaming")))))

(defn- unknown-methods
  "Refusal naming the :expose entries the image does not declare."
  [unknown known]
  (answer/refusal :protobuf/unknown-method
                  (str "the image declares no method " (str/join ", " unknown))
                  {:unknown (vec unknown) :known known}))

(defn- checked-expose
  "Ok of the expose map when every name it lists exists in `index`, else a
   refusal naming the unknown ones."
  [index expose]
  (let [known   (mapv :name (:methods index))
        unknown (remove (set known) (keys expose))]
    (if (seq unknown)
      (unknown-methods unknown known)
      (answer/ok expose))))

(defn- select-methods
  "The method entries opted in, in image order: the option's expose, plus
   every name :expose lists, each with its cfg."
  [index expose]
  (into []
        (keep (fn [m]
                (let [listed (contains? expose (:name m))
                      option (exposed-option? m)]
                  (when (or listed option)
                    [m (get expose (:name m) {})]))))
        (:methods index)))

(defn- streaming-refusal
  "Refusal for a streaming method that was asked for: refused by name, with
   the streaming direction as a keyword."
  [[m _]]
  (let [how (cond (true? (get-in m [:descriptor "clientStreaming"])) :client-streaming
                  (true? (get-in m [:descriptor "serverStreaming"])) :server-streaming
                  :else :streaming)]
    (answer/refusal :protobuf/streaming-method
                    (str "method " (:name m) " is " (str/replace (name how) "_" "-")
                         "; only unary methods can be tools")
                    {:method (:name m) :streaming how})))

(defn- scopes-of
  "Scopes `x` names as a set, nil when it names none."
  [x]
  (cond (nil? x) nil
        (or (keyword? x) (string? x)) #{(keyword x)}
        :else (set (map keyword x))))

(defn- tool-scopes
  "Required scopes: the option's scopes when it names any, else cfg's, else
   [:read] for a read-only method and [:write] otherwise."
  [method-entry cfg read-only?]
  (or (let [s (scopes-of (get-in method-entry [:options "scopes"]))]
        (when (seq s) s))
      (scopes-of (or (:scopes cfg) (:scope cfg)))
      (if read-only? #{:read} #{:write})))

(defn- tool-name
  "The MCP tool name: the option's name, else cfg's name, else the full
   method name sanitized."
  [method-entry cfg]
  (let [raw (or (not-empty (str (get-in method-entry [:options "name"])))
                (:name cfg)
                (:name method-entry))]
    (if (naming/valid-tool-name? raw) raw (naming/tool-name raw))))

(defn- bad-name-refusal
  "Refusal for an option or cfg name that is not a valid MCP tool name."
  [method-entry cfg]
  (let [raw (or (not-empty (str (get-in method-entry [:options "name"])))
                (:name cfg))]
    (when (and raw (not (naming/valid-tool-name? raw)))
      (answer/refusal :protobuf/bad-name
                      (str "method " (:name method-entry) " names its tool " (pr-str raw)
                           ", which is not a valid tool name (1..64 of [A-Za-z0-9_-])")
                      {:method (:name method-entry) :name raw}))))

(defn- no-description
  "Refusal for a method with no description from option, opts or comment."
  [method-entry]
  (answer/refusal :protobuf/no-description
                  (str "method " (:name method-entry)
                       " has no description; set the tool option, opts :description, or a leading comment")
                  {:method (:name method-entry)}))

(defn- description
  "The tool description: the option's description, else cfg's, else the
   method's leading comment; nil when none says anything."
  [method-entry cfg]
  (some (fn [x] (when (and (string? x) (not (str/blank? x))) x))
        [(get-in method-entry [:options "description"])
         (:description cfg)
         (:comment method-entry)]))

(defn- title
  "The human-facing title: the option's, else cfg's, else nil."
  [method-entry cfg]
  (or (not-empty (get-in method-entry [:options "title"])) (:title cfg)))

(defn- method-info
  "What the codec and the journal keep of the method."
  [method-entry]
  {:name (:name method-entry)
   :service (:service method-entry)
   :method (:method method-entry)
   :input-type (d/strip-dot (get-in method-entry [:descriptor "inputType"]))
   :output-type (d/strip-dot (get-in method-entry [:descriptor "outputType"]))})

(defn- annotations-of
  "MCP annotations from the option's optional flags, nil when none is set."
  [method-entry]
  (let [opts (:options method-entry)
        a    (cond-> {}
               (some? (get opts "destructive?")) (assoc :destructiveHint (get opts "destructive?"))
               (some? (get opts "idempotent?"))  (assoc :idempotentHint (get opts "idempotent?")))]
    (not-empty a)))

(defn- tool-spec
  "Ok of the tool spec of method entry `method-entry` with opts `cfg`."
  [index method-entry cfg opts]
  (let [orig  (:name method-entry)
        entry (d/message index (d/strip-dot (get-in method-entry [:descriptor "inputType"])))
        read-only? (boolean
                    (let [v (get-in method-entry [:options "read-only?"])]
                      (if (some? v) v (:read-only? cfg))))
        tname (tool-name method-entry cfg)
        desc  (description method-entry cfg)
        id    (keyword (some-> (:prefix opts) name) tname)]
    (cond
      (streaming? method-entry) (streaming-refusal [method-entry cfg])
      (bad-name-refusal method-entry cfg) (bad-name-refusal method-entry cfg)
      (nil? entry)
      (answer/refusal :protobuf/unknown-type
                      (str "method " orig " takes message "
                           (get-in method-entry [:descriptor "inputType"])
                           ", which the image does not describe")
                      {:method orig :type (get-in method-entry [:descriptor "inputType"])})
      (not (schema/object-message? entry))
      (answer/refusal :protobuf/request-not-an-object
                      (str "method " orig " takes " (:name entry)
                           ", whose JSON form is not an object; a tool takes an object")
                      {:method orig :type (:name entry)})
      (nil? desc) (no-description method-entry)
      :else
      (answer/ok
       [id
        (let [{:keys [input json-schema]} (schema/message-schema index entry)]
          (cond-> {:description desc
                   :kind kind
                   :name tname
                   :input input
                   :json-schema json-schema
                   :read-only? read-only?
                   :scopes (tool-scopes method-entry cfg read-only?)
                   :protobuf/method (method-info method-entry)
                   :protobuf/client (select-keys opts [:base-url :http :principal :handlers])}
            (title method-entry cfg)      (assoc :title (title method-entry cfg))
            (annotations-of method-entry) (assoc :annotations (annotations-of method-entry))))]))))

(defn- duplicate-names
  "The tool names two derived specs share, in first-seen order."
  [specs]
  (->> (frequencies (map (comp :name second) specs))
       (keep (fn [[n c]] (when (> c 1) n)))
       vec))

(defn- distinct-names
  "Ok of `specs` when every tool name is its own, else a refusal naming the
   shared names and the methods that share them."
  [specs]
  (let [dups (duplicate-names specs)]
    (if (empty? dups)
      (answer/ok specs)
      (answer/refusal :protobuf/name-clash
                      (str "more than one method derives the tool name " (str/join ", " dups)
                           " (a method's own name is cut at 64 characters); set the name of the"
                           " tool option or of opts :expose")
                      {:names dups
                       :methods (into []
                                      (comp (map second)
                                            (filter #(contains? (set dups) (:name %)))
                                            (map #(get-in % [:protobuf/method :name])))
                                      specs)}))))

(defn index-of
  "Ok of the descriptor index of `image`: a FileDescriptorSet as JSON data, or
   an index already made from one. Anything else is :protobuf/not-an-image."
  [image]
  (cond
    (d/file? image) (answer/ok (d/index image))
    (and (map? image) (contains? image :methods)) (answer/ok image)
    :else
    (answer/refusal :protobuf/not-an-image
                    "not a FileDescriptorSet: expected a map with a \"file\" array (buf build -o image.json)")))

(defn derive-tools
  "L2 Pipeline: tool specs of the methods of descriptor image `image` (a
   FileDescriptorSet as JSON data, or an index) that are opted in.

   opts:
     :expose      {method-name {:description str :name str :scopes [kw]
                                :scope kw :read-only? bool :title str}}
                  or a collection of method names   [optional]
     :prefix      namespace of the tool ids; the tool name does not change
     :base-url    where Connect requests go, e.g. \"http://host:8080\"
     :http        (fn [request] response), default autonomous.openapi.http
     :principal   (fn [grant request] request): adds the caller's identity
     :handlers    {\"pkg.Service/Method\" (fn [request-map grant] response-map)}
     :app         {:name :description :version} of the surface

   Answers {:ok [[id spec] ...]} in image order, or a refusal:
   :protobuf/not-an-image, :protobuf/nothing-exposed,
   :protobuf/unknown-method, :protobuf/streaming-method,
   :protobuf/unknown-type, :protobuf/request-not-an-object,
   :protobuf/no-description, :protobuf/bad-name, :protobuf/name-clash."
  [image opts]
  (answer/let-answer [index  (index-of image)
                      expose (expose-cfg opts)
                      expose (checked-expose index expose)]
    (let [selected (select-methods index expose)]
      (if (empty? selected)
        (answer/refusal :protobuf/nothing-exposed
                        "no method is exposed; set the tool option's expose or name one in opts :expose")
        (answer/bind
         (answer/reduce-answer
          (fn [specs [m cfg]]
            (answer/bind (tool-spec index m cfg opts)
                         #(answer/ok (conj specs %))))
          [] selected)
         distinct-names)))))
