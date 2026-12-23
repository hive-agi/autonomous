(ns autonomous.protobuf.schema
  "A protobuf message descriptor to JSON Schema and to the malli form that
   validates an agent's arguments against it. Pure and total: a construct
   malli cannot say becomes :any, never an exception.

     ->json-schema   message entry -> JSON Schema object: type object,
                     properties by jsonName, additionalProperties false
     ->malli         message entry -> closed malli map, every property
                     optional, each oneof at most one arm

   The descriptor is read once, into Shapes, and a Shape is projected twice:

     entry --read-schema--> Shapes --shape->json--> JSON Schema
                                   --shape->malli-> malli form

   A Shape is one of a closed set, told apart by :kind:

     :leaf       :json :malli, the two forms of a scalar or well-known type
     :enum       :values, the value names, none when the image has no enum
     :message    :properties [{:name :description :shape}] and :oneofs, the
                 property names of each oneof
     :reference  :name of a message the schema defines once
     :list       :of, the Shape of an item
     :map        :of, the Shape of a value, and :key-pattern, how a key is
                 spelled, nil when any text is one
     :unknown    a type the image does not describe

   The JSON Schema is keyword-keyed like the rest of this repo's schemas
   (autonomous.domain.affordance, malli.json-schema). Values follow proto3
   JSON: 64-bit ints accept an integer or a decimal string, float and double
   a number or \"NaN\", \"Infinity\" or \"-Infinity\", bytes a base64
   string, enums their value name, Timestamp and Duration strings, Struct
   and Value any JSON value, the wrappers their scalar, FieldMask a string.
   An object key of a map is spelled as its key type.

   No property is required: proto3 has no required field and an absent
   scalar reads as its default. A message that reaches itself through
   fields is hoisted into $defs and reached by $ref (malli: a :schema
   registry of autonomous.protobuf/<name> and :ref), so the schema
   terminates; in a large schema so is one held by several fields, so it
   stays as small as its messages. A field's leading comment becomes its
   property description."
  (:require [autonomous.protobuf.descriptor :as d]
            [clojure.string :as str]))

;; -----------------------------------------------------------------------------
;; Leaves: the types JSON Schema and malli each say in one form

(defn- leaf
  "L1 Promote: the Shape of a type said by `json` and by `malli`."
  [json malli]
  {:kind :leaf :json json :malli malli})

(def ^:private text (leaf {:type "string"} :string))

(def ^:private flag (leaf {:type "boolean"} :boolean))

(def ^:private base64 (leaf {:type "string" :contentEncoding "base64"} :string))

(def ^:private signed "How a signed integer is spelled." "^-?[0-9]+$")

(def ^:private unsigned "How an unsigned integer is spelled." "^[0-9]+$")

(def ^:private decimal
  "How JSON spells a number."
  "^-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][+-]?[0-9]+)?$")

(def ^:private non-finite
  "The doubles JSON has no number for, by their proto3 JSON names."
  ["NaN" "Infinity" "-Infinity"])

(defn- spelled?
  "L1 Promote: true when `x` is text that `pattern` matches to its end. A
   search is not enough: on the JVM its $ also matches before a last line
   break."
  [pattern x]
  (and (string? x) (some? (re-matches (re-pattern pattern) x))))

(defn- spelled
  "L1 Promote: the malli form of a value whose text, by `->text`, is spelled
   as `pattern`."
  [pattern ->text]
  [:fn {:error/message (str "should match " pattern)} #(spelled? pattern (->text %))])

;; A leaf reads text by its own :decode/string: malli's reads what the host's
;; parser takes, "+5" and "1d" among it, which is no number in proto3 JSON.

(defn- text->integer
  "L1 Promote: the integer text `x` spells, else `x`."
  [x]
  (or (when (spelled? signed x) (parse-long x)) x))

(defn- text->double
  "L1 Promote: the double text `x` spells or names, else `x`."
  [x]
  (if (or (spelled? decimal x) (some #{x} non-finite)) (parse-double x) x))

(def ^:private number
  (leaf {:oneOf [{:type "number"} {:type "string" :enum non-finite}]}
        [:double {:decode/string text->double}]))

(defn- ranged
  "L1 Promote: the Shape of an integer from `low` to `high`."
  [low high]
  (leaf {:type "integer" :minimum low :maximum high}
        [:int {:min low :max high :decode/string text->integer}]))

(def ^:private int32 (ranged -2147483648 2147483647))

(def ^:private uint32 (ranged 0 4294967295))

(defn- double->integer
  "L1 Promote: the integer that double `x` is, every digit kept, else `x`.
   malli's own rounding stops at the largest long. A JavaScript number has
   no other form."
  [x]
  #?(:cljs    x
     :default (cond
                (not (and (float? x) (< -1e20 x 1e20) (== x (Math/floor x)))) x
                (< -1e18 x 1e18) (long x)
                :else            (bigint (BigDecimal. (double x))))))

(defn- wide
  "L1 Promote: the Shape of a 64-bit integer from `low` to `high`: a number,
   or text spelled as `pattern`, which stays the text it is. integer? takes
   what :int, which stops at the host's long, does not."
  [low high pattern]
  (leaf {:oneOf [{:type "integer" :minimum low :maximum high}
                 {:type "string" :pattern pattern}]}
        [:or
         (spelled pattern identity)
         [:and
          ['integer? {:decode/json double->integer :decode/string identity}]
          [:fn {:error/message (str "should be from " low " to " high)}
           #(<= low % high)]]]))

(def ^:private int64 (wide -9223372036854775808 9223372036854775807 signed))

(def ^:private uint64 (wide 0 18446744073709551615N unsigned))

(def ^:private key-patterns
  "proto map key type -> how such a key is spelled as a JSON object key. A
   string key has no rule."
  {"TYPE_INT32"    signed
   "TYPE_SINT32"   signed
   "TYPE_SFIXED32" signed
   "TYPE_INT64"    signed
   "TYPE_SINT64"   signed
   "TYPE_SFIXED64" signed
   "TYPE_UINT32"   unsigned
   "TYPE_FIXED32"  unsigned
   "TYPE_UINT64"   unsigned
   "TYPE_FIXED64"  unsigned
   "TYPE_BOOL"     "^(true|false)$"})

(defn- any-message?
  "L1 Promote: true when `m` names its message type. Its keys are the
   caller's, so a key that has no keyword form arrives as text."
  [m]
  (string? (or (get m (keyword "@type")) (get m "@type"))))

(def ^:private any-message
  (leaf {:type "object"
         :properties {(keyword "@type") {:type "string"}}
         :required ["@type"]}
        [:and :map
         [:fn {:error/message "should name its type in \"@type\""} any-message?]]))

(def ^:private scalars
  "proto scalar type name -> Shape."
  {"TYPE_STRING"   text
   "TYPE_BOOL"     flag
   "TYPE_INT32"    int32
   "TYPE_SINT32"   int32
   "TYPE_SFIXED32" int32
   "TYPE_UINT32"   uint32
   "TYPE_FIXED32"  uint32
   "TYPE_INT64"    int64
   "TYPE_SINT64"   int64
   "TYPE_SFIXED64" int64
   "TYPE_UINT64"   uint64
   "TYPE_FIXED64"  uint64
   "TYPE_FLOAT"    number
   "TYPE_DOUBLE"   number
   "TYPE_BYTES"    base64})

(def ^:private well-known
  "Well-known message full name -> Shape, the wrappers included."
  {"google.protobuf.StringValue" text
   "google.protobuf.BoolValue"   flag
   "google.protobuf.BytesValue"  base64
   "google.protobuf.Int32Value"  int32
   "google.protobuf.UInt32Value" uint32
   "google.protobuf.Int64Value"  int64
   "google.protobuf.UInt64Value" uint64
   "google.protobuf.FloatValue"  number
   "google.protobuf.DoubleValue" number
   "google.protobuf.Timestamp"   (leaf {:type "string" :format "date-time"} :string)
   "google.protobuf.Duration"    text
   "google.protobuf.Struct"      (leaf {:type "object"} [:map-of :keyword :any])
   "google.protobuf.Value"       (leaf {} :any)
   "google.protobuf.ListValue"   (leaf {:type "array"} [:vector :any])
   "google.protobuf.Empty"       (leaf {:type "object" :additionalProperties false}
                                       [:map {:closed true}])
   "google.protobuf.FieldMask"   text
   "google.protobuf.Any"         any-message})

;; -----------------------------------------------------------------------------
;; Reading: a descriptor as a Shape

(declare read-message)

(defn- message-fields
  "L1 Promote: the field descriptors of message `entry`."
  [entry]
  (get-in entry [:message "field"]))

(defn- type-name
  "L1 Promote: full name of the message or enum `field` holds, or nil."
  [field]
  (d/strip-dot (get field "typeName")))

(defn- map-entry
  "L1 Promote: the map entry message of `field` when it is a `map<K,V>`
   field (repeated, of a map entry message), else nil."
  [index field]
  (when (and (= "TYPE_MESSAGE" (get field "type")) (d/repeated? field))
    (let [entry (d/message index (type-name field))]
      (when (d/map-entry-message? entry) entry))))

(defn- read-enum
  "L1 Promote: the Shape of the enum of full name `name`."
  [index name]
  {:kind :enum :values (some-> (d/enum index name) d/enum-values)})

(defn- read-held
  "L1 Promote: the Shape of the message of full name `name` where a field
   holds it: a reference when `reference?` says so, else the message."
  [index reference? name]
  (let [entry (d/message index name)]
    (cond
      (nil? entry)      {:kind :unknown}
      (reference? name) {:kind :reference :name name}
      :else             (read-message index reference? entry))))

(defn- read-type
  "L1 Promote: the Shape of `field`'s own type, repeated or not."
  [index reference? field]
  (let [type (get field "type")
        name (type-name field)]
    (or (get scalars type)
        (when (= "TYPE_ENUM" type) (read-enum index name))
        (get well-known name)
        (read-held index reference? name))))

(declare read-field)

(defn- read-map
  "L1 Promote: the Shape of a map field, read from its map `entry` message."
  [index reference? entry]
  (let [fields (into {} (map (juxt #(get % "name") identity)) (message-fields entry))
        value  (get fields "value")]
    {:kind        :map
     :key-pattern (get key-patterns (get-in fields ["key" "type"]))
     :of          (if value (read-field index reference? value) {:kind :unknown})}))

(defn- read-field
  "L1 Promote: the Shape of `field`: a map, a list, or its own type."
  [index reference? field]
  (if-let [entry (map-entry index field)]
    (read-map index reference? entry)
    (let [shape (read-type index reference? field)]
      (if (d/repeated? field) {:kind :list :of shape} shape))))

(defn- read-property
  "L1 Promote: the property that field `field`, the `i`th of `entry`, is."
  [index reference? entry i field]
  {:name        (d/json-name field)
   :description (d/field-comment entry i)
   :shape       (read-field index reference? field)})

(defn- oneof-groups
  "L1 Promote: the property names of each real (not synthetic proto3
   optional) oneof of `entry`, in field order."
  [entry]
  (->> (message-fields entry)
       (filter d/real-oneof?)
       (group-by #(get % "oneofIndex"))
       vals
       (mapv #(mapv d/json-name %))))

(defn- read-message
  "L1 Promote: the Shape of message `entry`. A message it holds is written
   where it is held, unless `reference?` of its full name is true."
  [index reference? entry]
  {:kind       :message
   :properties (into [] (map-indexed #(read-property index reference? entry %1 %2))
                     (message-fields entry))
   :oneofs     (oneof-groups entry)})

;; -----------------------------------------------------------------------------
;; Which messages a schema defines once

(def ^:private max-inlined
  "The most messages a schema writes where they are held. Messages that hold
   each other in layers would else be written once per path to them."
  64)

(defn- referred
  "L1 Promote: the name `shape` refers to, itself or as a list or map of
   references, else nil."
  [shape]
  (case (:kind shape)
    :reference   (:name shape)
    (:list :map) (recur (:of shape))
    nil))

(defn- held-messages
  "L1 Promote: full names of the messages the fields of message `name` hold,
   one per field: a map holds its values, and a well-known type is a leaf."
  [index name]
  (->> (read-message index (constantly true) (d/message index name))
       :properties
       (keep (comp referred :shape))))

(defn- reachable
  "L1 Promote: `names` and every name they reach, where `held` answers the
   names one name holds."
  [held names]
  (loop [pending (vec names) seen #{}]
    (if-let [name (peek pending)]
      (if (contains? seen name)
        (recur (pop pending) seen)
        (recur (into (pop pending) (held name)) (conj seen name)))
      seen)))

(defn- reaches-itself?
  "L1 Promote: true when `name` is among the names it reaches by `held`."
  [held name]
  (contains? (reachable held (held name)) name))

(defn recursive?
  "L1 Promote: true when message full name `name` reaches itself through
   fields, so its schema needs a definition and a reference."
  [index name]
  (reaches-itself? #(held-messages index %) name))

(defn- holdings
  "L1 Promote: {name held-names} of message `root` and all it reaches."
  [index root]
  (let [held #(held-messages index %)]
    (into {} (map (juxt identity held)) (reachable held [root]))))

(defn- inlined
  "L1 Promote: how many messages the schema of `root` writes when those in
   `defined` are references, counted no further than one past max-inlined."
  [held root defined]
  (loop [pending [root] n 0]
    (if (or (empty? pending) (> n max-inlined))
      n
      (recur (into (pop pending) (remove defined) (held (peek pending)))
             (inc n)))))

(defn- shared
  "L1 Promote: the names more than one field holds, by `held`."
  [held]
  (for [[name fields] (frequencies (mapcat val held)) :when (> fields 1)] name))

(defn- defined-once
  "L1 Promote: the sorted names of the messages the schema of `entry`
   defines once and refers to: those that reach themselves, and in a schema
   of more than max-inlined messages every one held by two fields."
  [index entry]
  (let [held      (holdings index (:name entry))
        recursive (into (sorted-set) (filter #(reaches-itself? held %)) (keys held))]
    (if (> (inlined held (:name entry) recursive) max-inlined)
      (into recursive (shared held))
      recursive)))

(defn- read-schema
  "L2 Pipeline: message `entry` read once: :body its Shape, :definitions
   [[name Shape] ...] of the messages it defines once, by name."
  [index entry]
  (let [defined (defined-once index entry)
        read    #(read-message index defined %)]
    {:body        (read entry)
     :definitions (mapv (juxt identity #(read (d/message index %))) defined)}))

;; -----------------------------------------------------------------------------
;; Projection: JSON Schema

(declare shape->json)

(defn- property->json
  "L1 Promote: the [key schema] of a property, described by its comment."
  [{:keys [name description shape]}]
  [(keyword name)
   (cond-> (shape->json shape) description (assoc :description description))])

(defn- exclusive
  "L1 Promote: the clauses refusing any two of `arms` together."
  [arms]
  (for [[arm & others] (take-while seq (iterate rest arms))
        other          others]
    {:not {:required [arm other]}}))

(defn- message->json
  "L1 Promote: the JSON Schema object of a message Shape, each oneof kept to
   at most one arm."
  [{:keys [properties oneofs]}]
  (let [clauses (into [] (mapcat exclusive) oneofs)]
    (cond-> {:type                 "object"
             :properties           (into (array-map) (map property->json) properties)
             :additionalProperties false}
      (seq clauses) (assoc :allOf clauses))))

(defn- map->json
  "L1 Promote: the JSON Schema of a map Shape, with the rule of its keys."
  [{:keys [key-pattern of]}]
  (cond-> {:type "object" :additionalProperties (shape->json of)}
    key-pattern (assoc :propertyNames {:pattern key-pattern})))

(defn- shape->json
  "L1 Promote: the JSON Schema of `shape`."
  [{:keys [kind json values name of] :as shape}]
  (case kind
    :leaf      json
    :enum      (cond-> {:type "string"} (seq values) (assoc :enum values))
    :message   (message->json shape)
    :reference {:$ref (str "#/$defs/" name)}
    :list      {:type "array" :items (shape->json of)}
    :map       (map->json shape)
    :unknown   {}))

(defn- schema->json
  "L1 Promote: the JSON Schema of what read-schema answers, its definitions
   in $defs."
  [{:keys [body definitions]}]
  (cond-> (shape->json body)
    (seq definitions)
    (assoc :$defs (into (array-map)
                        (map (fn [[name shape]] [(keyword name) (shape->json shape)]))
                        definitions))))

(defn ->json-schema
  "L2 Pipeline: JSON Schema object of message `entry`: type object,
   properties by jsonName, additionalProperties false, no property required,
   each oneof at most one arm. A hoisted message is in $defs and reached by
   $ref."
  [index entry]
  (schema->json (read-schema index entry)))

;; -----------------------------------------------------------------------------
;; Projection: malli

(declare shape->malli)

(defn- registry-key
  "L1 Promote: the registry key of the message of full name `name`."
  [name]
  (keyword "autonomous.protobuf" name))

(defn- described
  "L1 Promote: malli form `form` with `description` among its properties; a
   bare type becomes a vector to carry it."
  [form description]
  (let [[tag & more] (if (vector? form) form [form])
        [props args] (if (map? (first more)) [(first more) (rest more)] [{} more])]
    (into [tag (assoc props :description description)] args)))

(defn- property->malli
  "L1 Promote: the optional malli entry of a property, described by its
   comment."
  [{:keys [name description shape]}]
  [(keyword name)
   {:optional true}
   (cond-> (shape->malli shape) description (described description))])

(defn- at-most-one
  "L1 Promote: the :fn form refusing a map that sets two arms of one oneof."
  [arms]
  (let [ks (set (map keyword arms))]
    [:fn {:error/message (str "at most one of " (str/join ", " arms) " may be set")}
     (fn [m] (<= (count (filter ks (keys m))) 1))]))

(defn- message->malli
  "L1 Promote: the malli form of a message Shape: a closed map, constrained
   to at most one arm of each oneof."
  [{:keys [properties oneofs]}]
  (let [closed-map (into [:map {:closed true}] (map property->malli) properties)]
    (if (seq oneofs)
      (into [:and closed-map] (map at-most-one) oneofs)
      closed-map)))

(defn- key-text
  "L1 Promote: object key `k` as the text it is in JSON, its namespace kept."
  [k]
  (subs (str k) 1))

(defn- map->malli
  "L1 Promote: the malli form of a map Shape, its keys held to their rule."
  [{:keys [key-pattern of]}]
  [:map-of
   (if key-pattern [:and :keyword (spelled key-pattern key-text)] :keyword)
   (shape->malli of)])

(defn- shape->malli
  "L1 Promote: the malli form of `shape`."
  [{:keys [kind malli values name of] :as shape}]
  (case kind
    :leaf      malli
    :enum      (if (seq values) (into [:enum] values) :string)
    :message   (message->malli shape)
    :reference [:ref (registry-key name)]
    :list      [:vector (shape->malli of)]
    :map       (map->malli shape)
    :unknown   :any))

(defn- schema->malli
  "L1 Promote: the malli form of what read-schema answers, its definitions
   in a :schema registry."
  [{:keys [body definitions]}]
  (let [registry (into {} (map (fn [[name shape]] [(registry-key name) (shape->malli shape)]))
                       definitions)]
    (cond->> (shape->malli body)
      (seq registry) (conj [:schema {:registry registry}]))))

(defn ->malli
  "L2 Pipeline: malli form of message `entry`: a closed map of its optional
   properties, each described by its field's comment, each oneof at most one
   arm. A hoisted message rides a :schema registry keyed by
   autonomous.protobuf/<name>."
  [index entry]
  (schema->malli (read-schema index entry)))

;; -----------------------------------------------------------------------------
;; The request message of a tool

(defn object-message?
  "L1 Promote: true when the JSON form of message `entry` is an object, which
   is what a tool takes. A wrapper, a Timestamp or a ListValue is not."
  [entry]
  (let [{:keys [json]} (get well-known (:name entry))]
    (or (nil? json) (= "object" (:type json)))))

(defn- advertised
  "L1 Promote: JSON Schema `json` of a request with `oneofs`, as model APIs
   accept it for a tool: several refuse allOf, anyOf or oneOf at the root of
   an input schema, so the root says its oneofs in words. The malli form
   still refuses a second arm."
  [json oneofs]
  (let [in-words #(str "At most one of " (str/join ", " %) " may be set.")]
    (cond-> (dissoc json :allOf)
      (seq oneofs) (assoc :description (str/join " " (map in-words oneofs))))))

(defn message-schema
  "L2 Pipeline: the schema of request message `entry` as a tool spec takes
   it: :input is the malli form the runtime validates arguments with,
   :json-schema is the JSON Schema an agent is advertised (proto3 JSON's
   shapes, which malli's own output would not keep)."
  [index entry]
  (if-let [{:keys [json malli]} (get well-known (:name entry))]
    {:input malli :json-schema json}
    (let [schema (read-schema index entry)]
      {:input       (schema->malli schema)
       :json-schema (advertised (schema->json schema) (:oneofs (:body schema)))})))
