(ns autonomous.protobuf.schema
  "A protobuf message descriptor to JSON Schema and to the malli form that
   validates an agent's arguments against it. Pure and total: a construct
   malli cannot say becomes :any, never an exception.

     ->json-schema   message entry -> JSON Schema object: type object,
                     properties by jsonName, additionalProperties false
     ->malli         message entry -> closed malli map, every property
                     optional, each oneof at most one arm

   The JSON Schema is keyword-keyed like the rest of this repo's schemas
   (autonomous.domain.affordance, malli.json-schema). Values follow proto3
   JSON: 64-bit ints accept an integer or a decimal string, bytes a base64
   string, enums their value name, Timestamp and Duration strings, Struct
   and Value any JSON value, the wrappers their scalar, FieldMask a string.

   No property is required: proto3 has no required field and an absent
   scalar reads as its default. A message that reaches itself through
   fields is hoisted into $defs and reached by $ref (malli: a :schema
   registry of autonomous.protobuf/<name> and :ref), so the schema
   terminates. A field's leading comment becomes its property description."
  (:require [autonomous.protobuf.descriptor :as d]
            [clojure.string :as str]))

(def ^:private int64-json
  {:oneOf [{:type "integer"} {:type "string" :pattern "^-?[0-9]+$"}]})

(def ^:private uint64-json
  {:oneOf [{:type "integer"} {:type "string" :pattern "^[0-9]+$"}]})

(def ^:private j-int64 [:or :int [:re #"^-?[0-9]+$"]])

(def ^:private j-uint64 [:or :int [:re #"^[0-9]+$"]])

(def ^:private scalars
  "proto scalar type name -> [json-schema malli]."
  {"TYPE_STRING"   [{:type "string"} :string]
   "TYPE_BOOL"     [{:type "boolean"} :boolean]
   "TYPE_INT32"    [{:type "integer"} :int]
   "TYPE_SINT32"   [{:type "integer"} :int]
   "TYPE_SFIXED32" [{:type "integer"} :int]
   "TYPE_UINT32"   [{:type "integer"} :int]
   "TYPE_FIXED32"  [{:type "integer"} :int]
   "TYPE_INT64"    [int64-json j-int64]
   "TYPE_SINT64"   [int64-json j-int64]
   "TYPE_SFIXED64" [int64-json j-int64]
   "TYPE_UINT64"   [uint64-json j-uint64]
   "TYPE_FIXED64"  [uint64-json j-uint64]
   "TYPE_FLOAT"    [{:type "number"} :double]
   "TYPE_DOUBLE"   [{:type "number"} :double]
   "TYPE_BYTES"    [{:type "string" :contentEncoding "base64"} :string]})

(def ^:private well-known
  "Well-known message full name -> [json-schema malli], the wrappers
   included."
  {"google.protobuf.StringValue" [{:type "string"} :string]
   "google.protobuf.BoolValue"   [{:type "boolean"} :boolean]
   "google.protobuf.BytesValue"  [{:type "string" :contentEncoding "base64"} :string]
   "google.protobuf.Int32Value"  [{:type "integer"} :int]
   "google.protobuf.UInt32Value" [{:type "integer"} :int]
   "google.protobuf.Int64Value"  [int64-json j-int64]
   "google.protobuf.UInt64Value" [uint64-json j-uint64]
   "google.protobuf.FloatValue"  [{:type "number"} :double]
   "google.protobuf.DoubleValue" [{:type "number"} :double]
   "google.protobuf.Timestamp"   [{:type "string" :format "date-time"} :string]
   "google.protobuf.Duration"    [{:type "string"} :string]
   "google.protobuf.Struct"      [{:type "object"} [:map-of :keyword :any]]
   "google.protobuf.Value"       [{} :any]
   "google.protobuf.ListValue"   [{:type "array"} [:vector :any]]
   "google.protobuf.Empty"       [{:type "object" :additionalProperties false}
                                  [:map {:closed true}]]
   "google.protobuf.FieldMask"   [{:type "string"} :string]
   "google.protobuf.Any"         [{:type "object"
                                   :properties {(keyword "@type") {:type "string"}}
                                   :required ["@type"]}
                                  [:map [(keyword "@type") :string]]]})

(defn- message-fields [entry] (get-in entry [:message "field"]))

(defn- strip-name [field] (d/strip-dot (get field "typeName")))

(defn- referenced-messages
  "Full names of the messages the fields of `entry` point at, a well-known
   type left out: its JSON form is fixed and it is never hoisted."
  [entry]
  (distinct (keep #(when (and (= "TYPE_MESSAGE" (get % "type"))
                              (not (get well-known (strip-name %))))
                     (strip-name %))
                  (message-fields entry))))

(defn- reaches?
  "True when message `from` reaches `target` through fields; `seen` breaks
   a cycle."
  [index from target seen]
  (and (not (contains? seen from))
       (boolean
        (when-let [entry (d/message index from)]
          (some #(or (= % target) (reaches? index % target (conj seen from)))
                (referenced-messages entry))))))

(defn recursive?
  "True when message full name `name` reaches itself through fields, so its
   schema needs a definition and a reference."
  [index name]
  (reaches? index name name #{}))

(defn- reachable
  "Every message full name reachable from `name`, itself included."
  [index name]
  (loop [pending [name] seen #{}]
    (if-let [n (peek pending)]
      (if (contains? seen n)
        (recur (pop pending) seen)
        (recur (into (pop pending) (referenced-messages (d/message index n)))
               (conj seen n)))
      seen)))

(defn- hoisted
  "The recursive message names reachable from `entry`, sorted."
  [index entry]
  (filterv (partial recursive? index) (sort (reachable index (:name entry)))))

(defn- map-field?
  "True when `field` is a `map<K,V>` field: repeated, of a map entry
   message."
  [index field]
  (and (= "TYPE_MESSAGE" (get field "type"))
       (d/repeated? field)
       (some-> (d/message index (strip-name field)) d/map-entry-message?)))

(defn- map-value-field
  "The `value` field of the map entry message of `field`, or nil."
  [index field]
  (some #(when (= "value" (get % "name")) %)
        (message-fields (d/message index (strip-name field)))))

(defn- oneof-groups
  "The jsonNames of each real (not synthetic proto3 optional) oneof of
   `entry`, in field order."
  [entry]
  (-> (reduce (fn [acc f]
                (if (d/real-oneof? f)
                  (update acc (get f "oneofIndex") (fnil conj []) (d/json-name f))
                  acc))
              (array-map)
              (message-fields entry))
      vals
      vec))

;; -----------------------------------------------------------------------------
;; JSON Schema

(declare json-body)

(defn- json-type
  "JSON Schema of `field`'s own type: scalar, enum by value name,
   well-known type, or message; a hoisted message is a $ref into `refs`."
  [index field refs]
  (let [t (get field "type")
        n (strip-name field)]
    (cond
      (get scalars t) (first (get scalars t))

      (= "TYPE_ENUM" t)
      (let [vs (some-> (d/enum index n) d/enum-values)]
        (cond-> {:type "string"} (seq vs) (assoc :enum vs)))

      (get well-known n) (first (get well-known n))

      :else
      (let [e (d/message index n)]
        (cond
          (nil? e)           {}
          (contains? refs n) {:$ref (get refs n)}
          :else              (json-body index e refs))))))

(defn- json-field
  "JSON Schema of `field`: a map field an object of its value schema, a
   repeated field an array of its items, any other its own type."
  [index field refs]
  (cond
    (map-field? index field)
    {:type "object"
     :additionalProperties (if-let [vf (map-value-field index field)]
                             (json-field index vf refs)
                             {})}

    (d/repeated? field) {:type "array" :items (json-type index field refs)}

    :else (json-type index field refs)))

(defn- json-properties
  "The properties map of `entry`, in field order, each property described by
   its field's leading comment."
  [index entry refs]
  (into (array-map)
        (map-indexed (fn [i f]
                       (let [k (d/json-name f)]
                         [(keyword k)
                          (cond-> (json-field index f refs)
                            (d/field-comment entry i)
                            (assoc :description (d/field-comment entry i)))])))
        (message-fields entry)))

(defn- json-oneof
  "The `not`/`required` clauses keeping each oneof to at most one arm."
  [groups]
  (mapcat (fn [arms]
            (for [i (range (count arms))
                  j (range (inc i) (count arms))]
              {:not {:required [(nth arms i) (nth arms j)]}}))
          groups))

(defn- json-body
  "The JSON Schema object of `entry` inside `refs`."
  [index entry refs]
  (let [clauses (seq (json-oneof (oneof-groups entry)))]
    (cond-> {:type "object"
             :properties (json-properties index entry refs)
             :additionalProperties false}
      clauses (assoc :allOf (vec clauses)))))

(defn ->json-schema
  "JSON Schema object of message `entry`: type object, properties by
   jsonName, additionalProperties false, no property required, each oneof at
   most one arm. A recursive message is hoisted into $defs and reached by
   $ref."
  [index entry]
  (let [names (hoisted index entry)
        refs  (into {} (map (fn [n] [n (str "#/$defs/" n)])) names)]
    (cond-> (json-body index entry refs)
      (seq names) (assoc :$defs (into (array-map)
                                      (map (fn [n]
                                             [(keyword n)
                                              (json-body index (d/message index n) refs)]))
                                      names)))))

;; -----------------------------------------------------------------------------
;; malli

(declare malli-body)

(defn- malli-type
  "Malli form of `field`'s own type; a hoisted message is a :ref into
   `refl`."
  [index field refl]
  (let [t (get field "type")
        n (strip-name field)]
    (cond
      (get scalars t) (second (get scalars t))

      (= "TYPE_ENUM" t) (let [vs (some-> (d/enum index n) d/enum-values)]
                          (if (seq vs) (into [:enum] vs) :string))

      (get well-known n) (second (get well-known n))

      :else
      (let [e (d/message index n)]
        (cond
          (nil? e)           :any
          (contains? refl n) [:ref (get refl n)]
          :else              (malli-body index e refl))))))

(defn- malli-field
  "Malli form of `field`: a map field a :map-of, a repeated field a
   :vector, any other its own type."
  [index field refl]
  (cond
    (map-field? index field)
    [:map-of :keyword (if-let [vf (map-value-field index field)]
                        (malli-field index vf refl)
                        :any)]

    (d/repeated? field) [:vector (malli-type index field refl)]

    :else (malli-type index field refl)))

(defn- described
  "Malli form `form` carrying a :description property when `description` is
   present; a bare type keyword becomes a vector carrying the property."
  [form description]
  (if-not description
    form
    (let [[tag & more] (if (vector? form) form [form])]
      (if (map? (first more))
        (into [tag (assoc (first more) :description description)] (rest more))
        (into [tag {:description description}] more)))))

(defn- at-most-one
  "The :fn form refusing a map that sets two arms of one oneof."
  [arms]
  (let [ks (set (map keyword arms))]
    [:fn {:error/message (str "at most one of " (str/join ", " arms)
                              " may be set")}
     (fn [m] (<= (count (filter ks (keys m))) 1))]))

(defn- malli-body
  "The malli form of `entry`: a closed map of its optional properties, each
   oneof constrained to at most one arm."
  [index entry refl]
  (let [entries (mapv (fn [i f]
                        [(keyword (d/json-name f))
                         {:optional true}
                         (described (malli-field index f refl)
                                    (d/field-comment entry i))])
                      (range)
                      (message-fields entry))
        groups  (oneof-groups entry)
        map-form (into [:map {:closed true}] entries)]
    (if (seq groups)
      (into [:and map-form] (map at-most-one) groups)
      map-form)))

(defn ->malli
  "Malli form of message `entry`: a closed map of its optional properties,
   each described by its field's comment, each oneof at most one arm. A
   recursive message rides a :schema registry keyed by
   autonomous.protobuf/<name>."
  [index entry]
  (let [names (hoisted index entry)
        refl  (into {} (map (fn [n] [n (keyword "autonomous.protobuf" n)])) names)
        body  (malli-body index entry refl)]
    (if (seq names)
      [:schema {:registry (into {} (map (fn [n]
                                          [(get refl n)
                                           (malli-body index (d/message index n) refl)]))
                                names)}
       body]
      body)))

(defn object-message?
  "True when the JSON form of message `entry` is an object, which is what a
   tool takes. A wrapper, a Timestamp or a ListValue is not."
  [entry]
  (let [[json] (get well-known (:name entry))]
    (or (nil? json) (= "object" (:type json)))))

(defn- advertised
  "JSON Schema `json` of a request with oneofs `groups`, as model APIs accept
   it for a tool: several refuse allOf, anyOf or oneOf at the root of an input
   schema, so the root says its oneofs in words. The malli form still refuses
   a second arm."
  [json groups]
  (cond-> (dissoc json :allOf)
    (seq groups)
    (assoc :description
           (str/join " " (map #(str "At most one of " (str/join ", " %) " may be set.")
                              groups)))))

(defn message-schema
  "The schema of request message `entry` as a tool spec takes it: :input is
   the malli form the runtime validates arguments with, :json-schema is the
   JSON Schema an agent is advertised (proto3 JSON's shapes, which malli's
   own output would not keep)."
  [index entry]
  (if-let [[json malli] (get well-known (:name entry))]
    {:input malli :json-schema json}
    {:input (->malli index entry)
     :json-schema (advertised (->json-schema index entry) (oneof-groups entry))}))
