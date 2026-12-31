(ns autonomous.domain.whole
  "Whether a value's wire form (autonomous.domain.wire/->wire) is the whole
   of it: nothing cut, no two parts made one, no part without a text of its
   own. What a human approves must be. Pure."
  (:require [autonomous.domain.wire :as wire]
            [clojure.string :as str]))

(def ^:private text-classes
  "The classes whose text says all their objects hold."
  #{"java.lang.Character" "java.net.URI" "java.net.URL" "java.io.File"
    "java.time.DayOfWeek" "java.time.Duration" "java.time.LocalDate" "java.time.LocalDateTime"
    "java.time.LocalTime" "java.time.Month" "java.time.MonthDay" "java.time.OffsetDateTime"
    "java.time.OffsetTime" "java.time.Period" "java.time.Year" "java.time.YearMonth"
    "java.time.ZoneOffset" "java.time.ZoneRegion" "java.time.ZonedDateTime"})

(defn- text-object?
  "L0 host: is `x` an object whose text is all of it?"
  [x]
  #?(:cljs false
     :default (contains? text-classes (str/replace (str (class x)) #"^class " ""))))

(defn- text-problem
  "L0: :unwritable when text `s` has no UTF-8 form."
  [s]
  (when (not= s (wire/whole-text s)) {:problem :unwritable}))

(defn- scalar-problem
  "L0: why `x`, no collection, has no whole wire form, or nil."
  [x]
  (cond
    (or (string? x) (keyword? x) (symbol? x) (text-object? x)) (text-problem (str x))
    (or (nil? x) (number? x) (boolean? x) (uuid? x) (inst? x)) nil
    :else                                                      {:problem :no-data}))

(defn- key-problem
  "L0: why map key `k` has no whole text, or nil. The wire turns a key that
   is neither keyword nor string into its text."
  [k]
  (if (or (nil? k) (coll? k) (inst? k)) {:problem :no-data} (scalar-problem k)))

(defn- merged-problem
  "L0: :same-text when two of `parts` are one as `f` writes them."
  [f parts]
  (when (< (count (into #{} (map f) parts)) (count parts)) {:problem :same-text}))

(defn- as-coll
  "L0 host: a JavaScript array or object as a ClojureScript collection, one
   level deep; any other `x` as it is."
  [x]
  #?(:cljs (cond (array? x)  (vec x)
                 (object? x) (into {} (map (fn [k] [k (unchecked-get x k)])) (js-keys x))
                 :else       x)
     :default x))

(defn problem
  "L1 Promote: nil when `x` in wire form is the whole of `x`, else
   {:problem kw}, with the :limit it passed when there is one:
     :too-many-items  a list longer than wire/max-items
     :too-deep        collections nested deeper than wire/max-depth
     :same-text       two map keys or set items with one wire form
     :unwritable      text with half a character, which has no UTF-8 form
     :no-data         an object whose text does not say what it holds"
  ([x] (problem wire/max-depth x))
  ([depth x]
   (let [x (as-coll x)]
     (cond
       (not (or (map? x) (set? x) (sequential? x))) (scalar-problem x)
       (zero? depth)   {:problem :too-deep :limit wire/max-depth}
       (map? x)        (or (some key-problem (keys x))
                           (some #(problem (dec depth) %) (vals x))
                           (merged-problem #(if (keyword? %) % (str %)) (keys x)))
       (set? x)        (or (some #(problem (dec depth) %) x)
                           (merged-problem wire/->wire x))
       (seq (drop wire/max-items x)) {:problem :too-many-items :limit wire/max-items}
       :else           (some #(problem (dec depth) %) x)))))

(defn explain
  "L1: a `problem` in words, naming its limit."
  [{:keys [problem limit]}]
  (case problem
    :too-many-items (str "a list holds more than " limit " items")
    :too-deep       (str "the values nest more than " limit " deep")
    :same-text      "two map keys or set items have the same text"
    :unwritable     "a text holds half a character"
    :no-data        "a value is not data"))
