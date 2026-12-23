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

;; -----------------------------------------------------------------------------
;; Which methods are opted in

(defn- expose-cfg
  "L1 Promote: Ok of the :expose option as {method-name cfg}, or a refusal
   when it is neither a map nor a collection of method names."
  [{:keys [expose]}]
  (cond
    (nil? expose)  (answer/ok {})
    (map? expose)  (answer/ok expose)
    (coll? expose) (answer/ok (into (array-map) (map (fn [n] [n {}])) expose))
    :else (answer/refusal :protobuf/bad-expose
                          "opts :expose must be a map of method name to options, or a collection of method names")))

(defn- unknown-methods
  "L1 Promote: the refusal naming the :expose entries the image does not
   declare."
  [unknown known]
  (answer/refusal :protobuf/unknown-method
                  (str "the image declares no method " (str/join ", " unknown))
                  {:unknown (vec unknown) :known known}))

(defn- checked-expose
  "L1 Promote: Ok of the expose map when every name it lists exists in
   `index`, else a refusal naming the unknown ones."
  [index expose]
  (let [known   (mapv :name (:methods index))
        unknown (remove (set known) (keys expose))]
    (if (seq unknown)
      (unknown-methods unknown known)
      (answer/ok expose))))

(defn- option
  "L1 Promote: what the autonomous.v1.tool option of `method` says of `k`."
  [method k]
  (get-in method [:options k]))

(defn- opted-in?
  "L1 Promote: true when :expose lists `method` or its option exposes it."
  [expose method]
  (or (contains? expose (:name method)) (true? (option method "expose"))))

(defn- select-methods
  "L1 Promote: Ok of the opted in [method cfg] pairs, in image order, or a
   refusal when there is none."
  [index expose]
  (let [methods (filter #(opted-in? expose %) (:methods index))]
    (if (empty? methods)
      (answer/refusal :protobuf/nothing-exposed
                      "no method is exposed; set the tool option's expose or name one in opts :expose")
      (answer/ok (mapv (juxt identity #(get expose (:name %) {})) methods)))))

;; -----------------------------------------------------------------------------
;; What a method must have to be a tool, each Ok or a refusal

(defn- streaming
  "L1 Promote: the direction `method` streams in, nil for a unary method."
  [{:keys [descriptor]}]
  (cond (true? (get descriptor "clientStreaming")) :client-streaming
        (true? (get descriptor "serverStreaming")) :server-streaming))

(defn- unary
  "L1 Promote: Ok of `method`, or its refusal by name when it streams."
  [method]
  (if-let [direction (streaming method)]
    (answer/refusal :protobuf/streaming-method
                    (str "method " (:name method) " is " (name direction)
                         "; only unary methods can be tools")
                    {:method (:name method) :streaming direction})
    (answer/ok method)))

(defn- bad-name
  "L1 Promote: the refusal of `chosen` as the tool name of `method`."
  [method chosen]
  (answer/refusal :protobuf/bad-name
                  (str "method " (:name method) " names its tool " (pr-str chosen)
                       ", which is not a valid tool name (1..64 of [A-Za-z0-9_-])")
                  {:method (:name method) :name chosen}))

(defn- tool-name
  "L1 Promote: Ok of the MCP tool name: the option's name, else cfg's, else
   the full method name sanitized. A chosen name that is not valid is
   refused."
  [method cfg]
  (let [chosen (or (not-empty (str (option method "name"))) (:name cfg))]
    (cond
      (not chosen)                     (answer/ok (naming/tool-name (:name method)))
      (naming/valid-tool-name? chosen) (answer/ok chosen)
      :else                            (bad-name method chosen))))

(defn- unknown-type
  "L1 Promote: the refusal of a method whose request `type` is not in the
   image."
  [method type]
  (answer/refusal :protobuf/unknown-type
                  (str "method " (:name method) " takes message " type
                       ", which the image does not describe")
                  {:method (:name method) :type type}))

(defn- not-an-object
  "L1 Promote: the refusal of a method whose request message `entry` is not
   an object in JSON."
  [method entry]
  (answer/refusal :protobuf/request-not-an-object
                  (str "method " (:name method) " takes " (:name entry)
                       ", whose JSON form is not an object; a tool takes an object")
                  {:method (:name method) :type (:name entry)}))

(defn- request-message
  "L1 Promote: Ok of the entry of the message `method` takes, or a refusal
   when the image lacks it or its JSON form is no object."
  [index method]
  (let [type  (get-in method [:descriptor "inputType"])
        entry (d/message index (d/strip-dot type))]
    (cond
      (nil? entry)                   (unknown-type method type)
      (schema/object-message? entry) (answer/ok entry)
      :else                          (not-an-object method entry))))

(defn- no-description
  "L1 Promote: the refusal of a method nothing describes."
  [method]
  (answer/refusal :protobuf/no-description
                  (str "method " (:name method)
                       " has no description; set the tool option, opts :description, or a leading comment")
                  {:method (:name method)}))

(defn- description
  "L1 Promote: Ok of the tool description: the option's, else cfg's, else
   the method's leading comment; a refusal when none says anything."
  [method cfg]
  (let [candidates [(option method "description") (:description cfg) (:comment method)]
        said?      #(and (string? %) (not (str/blank? %)))]
    (if-let [text (first (filter said? candidates))]
      (answer/ok text)
      (no-description method))))

;; -----------------------------------------------------------------------------
;; One method as a tool spec

(defn- read-only?
  "L1 Promote: whether the tool only reads: the option's word, else cfg's."
  [method cfg]
  (let [said (option method "read-only?")]
    (boolean (if (some? said) said (:read-only? cfg)))))

(defn- scopes-of
  "L1 Promote: the scopes `x` names, one or several, as a set; nil for nil."
  [x]
  (cond (nil? x) nil
        (or (keyword? x) (string? x)) #{(keyword x)}
        :else (set (map keyword x))))

(defn- tool-scopes
  "L1 Promote: required scopes: the option's when it names any, else cfg's,
   else read for a read-only method and write otherwise."
  [method cfg]
  (or (not-empty (scopes-of (option method "scopes")))
      (scopes-of (or (:scopes cfg) (:scope cfg)))
      (if (read-only? method cfg) #{:read} #{:write})))

(defn- title
  "L1 Promote: the human-facing title: the option's, else cfg's, else nil."
  [method cfg]
  (or (not-empty (option method "title")) (:title cfg)))

(def ^:private hints
  "Tool option flag -> the MCP annotation it sets."
  {"destructive?" :destructiveHint
   "idempotent?"  :idempotentHint})

(defn- annotations-of
  "L1 Promote: MCP annotations from the option's flags, nil when none is
   set."
  [method]
  (not-empty (into {} (for [[flag hint] hints
                            :let  [said (option method flag)]
                            :when (some? said)]
                        [hint said]))))

(defn- method-info
  "L1 Promote: what the codec and the journal keep of the method."
  [{:keys [descriptor] :as method}]
  (assoc (select-keys method [:name :service :method])
         :input-type  (d/strip-dot (get descriptor "inputType"))
         :output-type (d/strip-dot (get descriptor "outputType"))))

(defn- tool-id
  "L1 Promote: the tool id of `tool-name`, in the namespace `prefix` when
   there is one."
  [prefix tool-name]
  (keyword (some-> prefix name) tool-name))

(defn- author-facts
  "L1 Promote: what the author says of `method` in its option or in `cfg`."
  [method cfg]
  (let [title       (title method cfg)
        annotations (annotations-of method)]
    (cond-> {:read-only? (read-only? method cfg)
             :scopes     (tool-scopes method cfg)}
      title       (assoc :title title)
      annotations (assoc :annotations annotations))))

(defn- tool-spec
  "L1 Promote: the tool spec of `method` from its `checked` parts, its cfg,
   and `opts`, which say how to call it."
  [index opts method cfg {:keys [tool-name request description]}]
  (merge {:kind            kind
          :name            tool-name
          :description     description
          :protobuf/method (method-info method)
          :protobuf/client (select-keys opts [:base-url :http :principal :handlers])}
         (author-facts method cfg)
         (schema/message-schema index request)))

(defn- checked-parts
  "L2 Pipeline: Ok of what a tool must have, read from `method` and its
   `cfg`, or the first refusal."
  [index method cfg]
  (answer/let-answer [_unary      (unary method)
                      tool-name   (tool-name method cfg)
                      request     (request-message index method)
                      description (description method cfg)]
    (answer/ok {:tool-name tool-name :request request :description description})))

;; -----------------------------------------------------------------------------
;; The exposure as a whole

(defn- append-tool
  "L2 Pipeline: one fold step: Ok of `specs` with the [id spec] of one
   selected method."
  [index opts specs [method cfg]]
  (answer/let-answer [parts (checked-parts index method cfg)]
    (answer/ok (conj specs [(tool-id (:prefix opts) (:tool-name parts))
                            (tool-spec index opts method cfg parts)]))))

(defn- duplicate-names
  "L1 Promote: the tool names more than one of `specs` has."
  [specs]
  (->> (frequencies (map (comp :name second) specs))
       (keep (fn [[n c]] (when (> c 1) n)))
       vec))

(defn- methods-named
  "L1 Promote: the methods of those `specs` whose tool name is in `names`."
  [specs names]
  (->> (map second specs)
       (filter #(contains? (set names) (:name %)))
       (mapv #(get-in % [:protobuf/method :name]))))

(defn- distinct-names
  "L1 Promote: Ok of `specs` when every tool name is its own, else a refusal
   naming the shared names and the methods that share them."
  [specs]
  (if-let [names (not-empty (duplicate-names specs))]
    (answer/refusal :protobuf/name-clash
                    (str "more than one method derives the tool name " (str/join ", " names)
                         " (a method's own name is cut at 64 characters); set the name of the"
                         " tool option or of opts :expose")
                    {:names names :methods (methods-named specs names)})
    (answer/ok specs)))

(defn index-of
  "L3 Collect: Ok of the descriptor index of `image`: a FileDescriptorSet as
   JSON data, or an index already made from one. Anything else is
   :protobuf/not-an-image."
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
   :protobuf/not-an-image, :protobuf/bad-expose, :protobuf/nothing-exposed,
   :protobuf/unknown-method, :protobuf/streaming-method,
   :protobuf/unknown-type, :protobuf/request-not-an-object,
   :protobuf/no-description, :protobuf/bad-name, :protobuf/name-clash."
  [image opts]
  (answer/let-answer [index    (index-of image)
                      expose   (expose-cfg opts)
                      expose   (checked-expose index expose)
                      selected (select-methods index expose)
                      specs    (answer/reduce-answer (partial append-tool index opts) [] selected)]
    (distinct-names specs)))
