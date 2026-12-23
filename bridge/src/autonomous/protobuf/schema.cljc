(ns autonomous.protobuf.schema
  "A protobuf message descriptor to JSON Schema and to the malli form that
   validates an agent's arguments against it. Pure and total: a construct
   malli cannot say becomes :any, never an exception.

     ->json-schema   message entry -> JSON Schema object: type object,
                     properties by jsonName, additionalProperties false
     ->malli         message entry -> closed malli map, every property
                     optional, each oneof at most one arm

   Both are projections of the same Shapes (autonomous.protobuf.shape),
   which the descriptor is read into once:

     entry --read-schema--> Shapes --shape->json--> JSON Schema
                                   --shape->malli-> malli form

   The JSON Schema is keyword-keyed like the rest of this repo's schemas
   (autonomous.domain.affordance, malli.json-schema). Values follow proto3
   JSON (autonomous.protobuf.leaf); an enum is its value name, and an object
   key of a map is spelled as its key type.

   No property is required: proto3 has no required field and an absent
   scalar reads as its default. A message the schema defines once is in
   $defs and reached by $ref (malli: a :schema registry of
   autonomous.protobuf/<name> and :ref). A field's leading comment becomes
   its property description."
  (:require [autonomous.protobuf.leaf :as leaf]
            [autonomous.protobuf.shape :as shape]
            [clojure.string :as str]))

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
  (schema->json (shape/read-schema index entry)))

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
   (if key-pattern [:and :keyword (leaf/spelled key-pattern key-text)] :keyword)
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
  (schema->malli (shape/read-schema index entry)))

;; -----------------------------------------------------------------------------
;; The request message of a tool

(defn object-message?
  "L1 Promote: true when the JSON form of message `entry` is an object, which
   is what a tool takes. A wrapper, a Timestamp or a ListValue is not."
  [entry]
  (let [{:keys [json]} (get leaf/well-known (:name entry))]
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
  (if-let [{:keys [json malli]} (get leaf/well-known (:name entry))]
    {:input malli :json-schema json}
    (let [schema (shape/read-schema index entry)]
      {:input       (schema->malli schema)
       :json-schema (advertised (schema->json schema) (:oneofs (:body schema)))})))
