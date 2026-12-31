(ns autonomous.protobuf.leaf
  "The leaves of a message: the protobuf types that JSON Schema and malli
   each say in one form. Pure data and the rules of spelling behind it.

   A leaf is {:kind :leaf :json <JSON Schema> :malli <malli form>}, the
   simplest Shape of autonomous.protobuf.shape. Two tables hold them all:
   `scalars` by proto type name and `well-known` by message full name.
   `key-patterns` says how the key of a map is spelled.

   Values follow proto3 JSON: 64-bit ints accept an integer or a decimal
   string, float and double a number or \"NaN\", \"Infinity\" or
   \"-Infinity\", bytes a base64 string, Timestamp and Duration strings,
   Struct and Value any JSON value, the wrappers their scalar, FieldMask a
   string.

   Public is what the layers above need: the three tables and `spelled`.")

(defn- leaf
  "L1 Promote: the Shape of a type said by `json` and by `malli`."
  [json malli]
  {:kind :leaf :json json :malli malli})

(def ^:private text (leaf {:type "string"} :string))

(def ^:private flag (leaf {:type "boolean"} :boolean))

(def ^:private base64 (leaf {:type "string" :contentEncoding "base64"} :string))

;; -----------------------------------------------------------------------------
;; How a value is spelled as text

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

(defn spelled
  "L1 Promote: the malli form of a value whose text, by `->text`, is spelled
   as `pattern`. Public for autonomous.protobuf.schema, which holds the keys
   of a map to their pattern."
  [pattern ->text]
  [:fn {:error/message (str "should match " pattern)} #(spelled? pattern (->text %))])

(def key-patterns
  "proto map key type -> how such a key is spelled as a JSON object key. A
   string key has no rule. Public for autonomous.protobuf.shape, which reads
   the rule into the Shape of a map."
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

;; -----------------------------------------------------------------------------
;; Numbers
;;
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

;; -----------------------------------------------------------------------------
;; The tables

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

(def scalars
  "proto scalar type name -> Shape. Public for autonomous.protobuf.shape,
   which reads the type of a field with it."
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

(def well-known
  "Well-known message full name -> Shape, the wrappers included. Public for
   autonomous.protobuf.shape, which reads a held message with it, and for
   autonomous.protobuf.schema, where a request may be one itself."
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
