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

(defn- message-entries
  "Entries of message `m` at its own `path` in `file`, nested messages and
   enums included. Every entry carries its file's comment map."
  [file comments prefix path m]
  (let [name (join-name prefix (get m "name"))]
    (concat [{:name name :message m :path path :comments comments}]
            (mapcat (fn [j n] (message-entries file comments name (into path [3 j]) n))
                    (range) (get m "nestedType"))
            (map-indexed (fn [j e]
                           {:name (join-name name (get e "name")) :enum e
                            :path (into path [4 j]) :comments comments})
                         (get m "enumType")))))

(defn- file-types
  "Message and enum entries of `file`: {:messages [...] :enums [...]}, each
   entry carrying its file's comment map."
  [file]
  (let [pkg      (get file "package" "")
        comments (comments-of file)
        entries  (mapcat (fn [i m] (message-entries file comments pkg [4 i] m))
                         (range) (get file "messageType"))]
    {:messages (remove :enum entries)
     :enums    (concat (filter :enum entries)
                       (map-indexed (fn [j e]
                                      {:name (join-name pkg (get e "name")) :enum e
                                       :path [5 j] :comments comments})
                                    (get file "enumType")))}))

(defn- service-methods
  "Method entries of service `s` (index `i`) of `file`."
  [file comments pkg i s]
  (let [svc (join-name pkg (get s "name"))]
    (map-indexed
     (fn [j m]
       (let [path [6 i 2 j]]
         {:name (str svc "/" (get m "name"))
          :service svc
          :method (get m "name")
          :path path
          :file file
          :descriptor m
          :options (get-in m ["options" tool-option-key])
          :comment (get comments path)}))
     (get s "method"))))

(defn file?
  "True when `image` is shaped like a FileDescriptorSet: a map whose
   `file` member is a sequence."
  [image]
  (and (map? image) (sequential? (get image "file"))))

(defn index
  "L2 Collect: the index of `image`: messages and enums by full name and
   methods in image order, each with its file, descriptor, sourceCodeInfo
   path and leading comment."
  [image]
  (let [files (get image "file")
        per   (map (fn [file]
                     (let [comments (comments-of file)
                           pkg      (get file "package" "")
                           types    (file-types file)]
                       {:types types
                        :methods (mapcat (fn [i s] (service-methods file comments pkg i s))
                                         (range) (get file "service"))}))
                   files)]
    {:messages (into {} (map (juxt :name identity))
                     (mapcat (comp :messages :types) per))
     :enums    (into {} (map (juxt :name identity))
                     (mapcat (comp :enums :types) per))
     :methods  (into [] (mapcat :methods) per)}))

(defn message
  "The message entry of full name `name` in `index`, or nil."
  [index name]
  (get (:messages index) name))

(defn enum
  "The enum entry of full name `name` in `index`, or nil."
  [index name]
  (get (:enums index) name))

(defn method
  "The method entry of `name` (\"pkg.Service/Method\") in `index`, or nil."
  [index name]
  (some #(when (= name (:name %)) %) (:methods index)))

(defn field-comment
  "The leading comment of field index `i` of message entry `entry`, or
   nil."
  [entry i]
  (get (:comments entry) (conj (:path entry) 2 i)))

(defn json-name
  "The JSON key of field `field`: its `jsonName` in the image, else the
   field name."
  [field]
  (or (get field "jsonName") (get field "name")))

(defn proto3-optional?
  "True when field `field` carries the proto3 optional presence bit."
  [field]
  (true? (get field "proto3Optional")))

(defn real-oneof?
  "True when `field` is an arm of a oneof that is not the synthetic oneof
   proto3 optional fields get."
  [field]
  (and (some? (get field "oneofIndex")) (not (proto3-optional? field))))

(defn repeated?
  "True when field `field` is `repeated`."
  [field]
  (= "LABEL_REPEATED" (get field "label")))

(defn map-entry-message?
  "True when message entry `entry` is the synthetic map entry of a `map`
   field."
  [entry]
  (true? (get-in entry [:message "options" "mapEntry"])))

(defn enum-values
  "Value names of enum entry `entry`, in declaration order."
  [entry]
  (mapv #(get % "name") (get-in entry [:enum "value"])))
