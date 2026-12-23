(ns autonomous.protobuf.descriptor
  "A FileDescriptorSet as JSON data (string keys, what `buf build -o
   image.json` writes) read into an index. Pure.

   Names are proto full names without the leading dot: a nested message
   `acme.v1.Widgets.GetReq` keeps its nesting, and a method is
   `acme.v1.Widgets/GetWidget`, the spelling opts :expose takes. A field's
   `typeName` keeps its leading dot in the image and is normalised here.

   The method option of proto/autonomous/v1/options.proto arrives as the
   extension key \"[autonomous.v1.tool]\"; a method without it reads as
   having none."
  (:require [clojure.string :as str]))

(def tool-option-key
  "The extension key an image carries ToolOptions under."
  "[autonomous.v1.tool]")

(defn strip-dot
  "L1 Promote: proto full name `s` without its leading dot."
  [s]
  (if (and (string? s) (str/starts-with? s ".")) (subs s 1) s))

(defn- join-name
  "L1 Promote: full name of `name` inside scope `prefix`."
  [prefix name]
  (if (str/blank? prefix) name (str prefix "." name)))

(defn- comment-text
  "L1 Promote: leading comment `s` as text: the space protoc leaves after
   `//` dropped per line, trailing whitespace trimmed, blank lines kept
   between paragraphs; nil when nothing is left."
  [s]
  (when (string? s)
    (let [text (->> (str/split-lines s)
                    (map #(str/trimr (str/replace % #"^ ?" "")))
                    (str/join "\n")
                    str/trim)]
      (when-not (str/blank? text) text))))

(defn- comments-of
  "L1 Promote: {path comment} of the leading comments of `file`'s
   sourceCodeInfo."
  [file]
  (into {}
        (keep (fn [loc]
                (when-let [c (comment-text (get loc "leadingComments"))]
                  [(vec (get loc "path")) c])))
        (get-in file ["sourceCodeInfo" "location"])))

(defn- located
  "L1 Promote: [path declaration] of each of `declarations`, which are field
   number `tag` of what stands at `path`: the address sourceCodeInfo gives
   them."
  [path tag declarations]
  (map-indexed (fn [i declaration] [(conj path tag i) declaration]) declarations))

(defn- enum-entry
  "L1 Promote: the entry of enum `e` at `path` inside `scope`."
  [comments scope [path e]]
  {:name (join-name scope (get e "name")) :enum e :path path :comments comments})

(defn- message-entries
  "L1 Promote: the entries of message `m` at `path` inside `scope`: its own,
   then those of its nested messages and enums. Every entry carries its
   file's comment map."
  [comments scope [path m]]
  (let [full-name (join-name scope (get m "name"))]
    (concat [{:name full-name :message m :path path :comments comments}]
            (mapcat #(message-entries comments full-name %) (located path 3 (get m "nestedType")))
            (map #(enum-entry comments full-name %) (located path 4 (get m "enumType"))))))

(defn- package
  "L1 Promote: the package `file` declares, empty when it declares none."
  [file]
  (get file "package" ""))

(defn- file-types
  "L1 Promote: the message and enum entries of `file` with its `comments`."
  [[file comments]]
  (concat (mapcat #(message-entries comments (package file) %) (located [] 4 (get file "messageType")))
          (map #(enum-entry comments (package file) %) (located [] 5 (get file "enumType")))))

(defn- method-entry
  "L1 Promote: the entry of method `m` at `path` of `service` in `file`."
  [[file comments] service [path m]]
  {:name       (str service "/" (get m "name"))
   :service    service
   :method     (get m "name")
   :path       path
   :file       file
   :descriptor m
   :options    (get-in m ["options" tool-option-key])
   :comment    (get comments path)})

(defn- service-methods
  "L1 Promote: the method entries of service `s` at `path` of a file."
  [[file :as commented] [path s]]
  (let [service (join-name (package file) (get s "name"))]
    (map #(method-entry commented service %) (located path 2 (get s "method")))))

(defn- file-methods
  "L1 Promote: the method entries of every service of a file."
  [[file :as commented]]
  (mapcat #(service-methods commented %) (located [] 6 (get file "service"))))

(defn- by-name
  "L1 Promote: {full-name entry} of `entries`."
  [entries]
  (into {} (map (juxt :name identity)) entries))

(defn file?
  "L1 Promote: true when `image` is shaped like a FileDescriptorSet: a map
   whose `file` member is a sequence."
  [image]
  (and (map? image) (sequential? (get image "file"))))

(defn index
  "L3 Collect: the index of `image`: messages and enums by full name and
   methods in image order, each with its descriptor, sourceCodeInfo path and
   comments."
  [image]
  (let [files (mapv (juxt identity comments-of) (get image "file"))
        types (mapcat file-types files)]
    {:messages (by-name (remove :enum types))
     :enums    (by-name (filter :enum types))
     :methods  (into [] (mapcat file-methods) files)}))

(defn message
  "L1 Promote: the message entry of full name `name` in `index`, or nil."
  [index name]
  (get (:messages index) name))

(defn enum
  "L1 Promote: the enum entry of full name `name` in `index`, or nil."
  [index name]
  (get (:enums index) name))

(defn method
  "L1 Promote: the method entry of `name` (\"pkg.Service/Method\") in `index`,
   or nil."
  [index name]
  (some #(when (= name (:name %)) %) (:methods index)))

(defn field-comment
  "L1 Promote: the leading comment of field index `i` of message entry
   `entry`, or nil."
  [entry i]
  (get (:comments entry) (conj (:path entry) 2 i)))

(defn json-name
  "L1 Promote: the JSON key of field `field`: its `jsonName` in the image,
   else the field name."
  [field]
  (or (get field "jsonName") (get field "name")))

(defn proto3-optional?
  "L1 Promote: true when field `field` carries the proto3 optional presence
   bit."
  [field]
  (true? (get field "proto3Optional")))

(defn real-oneof?
  "L1 Promote: true when `field` is an arm of a oneof that is not the
   synthetic oneof proto3 optional fields get."
  [field]
  (and (some? (get field "oneofIndex")) (not (proto3-optional? field))))

(defn repeated?
  "L1 Promote: true when field `field` is `repeated`."
  [field]
  (= "LABEL_REPEATED" (get field "label")))

(defn map-entry-message?
  "L1 Promote: true when message entry `entry` is the synthetic map entry of
   a `map` field."
  [entry]
  (true? (get-in entry [:message "options" "mapEntry"])))

(defn enum-values
  "L1 Promote: value names of enum entry `entry`, in declaration order."
  [entry]
  (mapv #(get % "name") (get-in entry [:enum "value"])))
