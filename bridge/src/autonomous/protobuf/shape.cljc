(ns autonomous.protobuf.shape
  "A protobuf message descriptor read once, into Shapes. Pure and total: a
   type the image does not describe is a Shape too.

     entry --read-schema--> {:body Shape :definitions [[name Shape] ...]}

   A Shape is one of a closed set, told apart by :kind:

     :leaf       :json :malli, the two forms of a scalar or well-known type
                 (autonomous.protobuf.leaf)
     :enum       :values, the value names, none when the image has no enum
     :message    :properties [{:name :description :shape}] and :oneofs, the
                 property names of each oneof
     :reference  :name of a message the schema defines once
     :list       :of, the Shape of an item
     :map        :of, the Shape of a value, and :key-pattern, how a key is
                 spelled, nil when any text is one
     :unknown    a type the image does not describe

   A message is written where it is held, except one the schema defines once
   and refers to: a message that reaches itself through fields, so that the
   schema terminates, and in a large schema one held by several fields, so
   that it stays as small as its messages.

   Public is what autonomous.protobuf.schema needs: `read-schema`."
  (:require [autonomous.protobuf.descriptor :as d]
            [autonomous.protobuf.leaf :as leaf]))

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
    (or (get leaf/scalars type)
        (when (= "TYPE_ENUM" type) (read-enum index name))
        (get leaf/well-known name)
        (read-held index reference? name))))

(declare read-field)

(defn- read-map
  "L1 Promote: the Shape of a map field, read from its map `entry` message."
  [index reference? entry]
  (let [fields (into {} (map (juxt #(get % "name") identity)) (message-fields entry))
        value  (get fields "value")]
    {:kind        :map
     :key-pattern (get leaf/key-patterns (get-in fields ["key" "type"]))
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

(defn read-schema
  "L2 Pipeline: message `entry` read once: :body its Shape, :definitions
   [[name Shape] ...] of the messages it defines once, by name. Public for
   autonomous.protobuf.schema, which projects both."
  [index entry]
  (let [defined (defined-once index entry)
        read    #(read-message index defined %)]
    {:body        (read entry)
     :definitions (mapv (juxt identity #(read (d/message index %))) defined)}))
