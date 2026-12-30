(ns autonomous.conformance.pattern
  "What a conformance case expects of an answer, as data (doc/protocol.md,
   \"Patterns\"). A pattern is JSON: an object matches by the keys it names,
   an array element by element, and anything else when it is equal. An
   object whose one key starts with $ is an operator; each is a method of
   `operator-problem`. Pure.

   `bound` holds the values earlier steps kept, by name."
  (:require [autonomous.domain.naming :as naming]
            [clojure.string :as str]))

(def absent
  "What a mismatch found where an object lacks a key."
  ::absent)

(defn- operator
  "L0 Promote: the [name operand] of `p` when it is an operator, else nil."
  [p]
  (when (and (map? p) (= 1 (count p)))
    (let [[k v] (first p)]
      (when (and (string? k) (str/starts-with? k "$")) [k v]))))

(defn substitute
  "L1 Promote: pattern or request `x` with every {\"$get\": name} replaced by
   the value of that name in `bound`."
  [bound x]
  (let [[op operand] (operator x)]
    (cond
      (= "$get" op)   (get bound operand)
      (map? x)        (update-vals x #(substitute bound %))
      (sequential? x) (mapv #(substitute bound %) x)
      :else           x)))

;; =============================================================================
;; Matching
;; =============================================================================

(defn- mismatch
  "L0 Promote: where `actual` is not what was `expected`."
  [path expected actual]
  {:path path :expected expected :actual actual})

(defn- unless
  "L0 Promote: nil when `holds?`, else the mismatch."
  [holds? path expected actual]
  (when-not holds? (mismatch path expected actual)))

(defmulti ^:private operator-problem
  "L2 Promote: as `problem`, for operator [name operand] by its name."
  (fn [_bound _path [op _operand] _v] op))

(declare problem)

(defn- object-problem
  "L2 Promote: as `problem`, for object `p`: the keys it names, no others."
  [bound path p v]
  (if (map? v)
    (some (fn [[k pk]] (problem bound (conj path k) pk (get v k absent))) p)
    (mismatch path p v)))

(defn- array-problem
  "L2 Promote: as `problem`, for array `p`: as long as `v`, one by one."
  [bound path p v]
  (if (and (sequential? v) (= (count p) (count v)))
    (some (fn [[i pi vi]] (problem bound (conj path i) pi vi)) (map vector (range) p v))
    (mismatch path p v)))

(defn- same?
  "L0 Promote: are `p` and `v` one JSON value? 1 and 1.0 are."
  [p v]
  (if (and (number? p) (number? v)) (== p v) (= p v)))

(defn problem
  "L2 Promote: nil when JSON value `v` matches pattern `p`, else the first
   {:path :expected :actual} where it does not."
  ([bound p v] (problem bound [] p v))
  ([bound path p v]
   (cond
     (= absent v)    (mismatch path p v)
     (operator p)    (operator-problem bound path (operator p) v)
     (map? p)        (object-problem bound path p v)
     (sequential? p) (array-problem bound path p v)
     :else           (unless (same? p v) path p v))))

;; =============================================================================
;; Operators that hold patterns: the innermost difference is the problem
;; =============================================================================

(defn- matches?
  "L2 Promote: does `v` match pattern `p`?"
  [bound p v]
  (nil? (problem bound p v)))

(defn- held?
  "L2 Promote: does an element of array `v` match pattern `p`?"
  [bound p v]
  (boolean (some #(matches? bound p %) v)))

(defmethod operator-problem "$all" [bound path [_ patterns] v]
  (some #(problem bound path % v) patterns))

(defmethod operator-problem "$each" [bound path [op p] v]
  (if (sequential? v)
    (some (fn [[i x]] (problem bound (conj path i) p x)) (map-indexed vector v))
    (mismatch path {op p} v)))

(defmethod operator-problem "$or" [bound path [op patterns] v]
  (unless (some #(matches? bound % v) patterns) path {op patterns} v))

(defmethod operator-problem "$has" [bound path [op patterns] v]
  (unless (and (sequential? v) (every? #(held? bound % v) patterns)) path {op patterns} v))

(defmethod operator-problem "$lacks" [bound path [op patterns] v]
  (unless (and (sequential? v) (not-any? #(held? bound % v) patterns)) path {op patterns} v))

(defn- values-in
  "L0 Promote: JSON value `v` and every value inside it, at any depth."
  [v]
  (tree-seq coll? #(if (map? %) (vals %) (seq %)) v))

(defmethod operator-problem "$without" [bound path [op p] v]
  (unless (not-any? #(matches? bound p %) (values-in v)) path {op p} v))

;; =============================================================================
;; Operators that look at the value itself
;; =============================================================================

(defn- whole?
  "L0 Promote: is `x` a number without a fraction, however it is written?"
  [x]
  (or (integer? x) (and (number? x) (== x (Math/rint (double x))))))

(def ^:private json-types
  {"string"    string?
   "number"    number?
   "integer"   whole?
   "boolean"   boolean?
   "object"    map?
   "array"     sequential?
   "null"      nil?
   "any"       (constantly true)
   "tool-name" naming/valid-tool-name?})

(defn- distinct-at?
  "L0 Promote: does every object of `rows` hold a value of its own under `k`?"
  [k rows]
  (and (every? #(and (map? %) (contains? % k)) rows)
       (or (empty? rows) (apply distinct? (map #(get % k) rows)))))

(defn- ascending-at?
  "L0 Promote: do the numbers of `rows` under `k` grow from each to the next?"
  [k rows]
  (let [ns (map #(get % k) rows)]
    (and (every? number? ns) (or (empty? ns) (apply < ns)))))

(defn- near?
  "L0 Promote: is number `v` at most `n` away from number `m`?"
  [m n v]
  (and (number? m) (number? v) (<= (- n) (- v m) n)))

(defn- texts-in
  "L0 Promote: every string and object key in JSON value `v`, at any depth."
  [v]
  (filter string? (tree-seq coll? seq v)))

(defmethod operator-problem "$type" [_ path [op t] v]
  (unless ((json-types t) v) path {op t} v))

(defmethod operator-problem "$get" [bound path [_ k] v]
  (unless (= (get bound k) v) path (get bound k) v))

(defmethod operator-problem "$near" [bound path [op operand] v]
  (let [[m n] (substitute bound operand)]
    (unless (near? m n v) path {op [m n]} v)))

(defmethod operator-problem "$distinct" [_ path [op k] v]
  (unless (and (sequential? v) (distinct-at? k v)) path {op k} v))

(defmethod operator-problem "$ascending" [_ path [op k] v]
  (unless (and (sequential? v) (ascending-at? k v)) path {op k} v))

(defmethod operator-problem "$nowhere" [_ path [op text] v]
  (unless (not-any? #(str/includes? % text) (texts-in v)) path {op text} v))

(defmethod operator-problem "$unlike" [_ path [op regex] v]
  (unless (not-any? #(re-find (re-pattern regex) %) (texts-in v)) path {op regex} v))

(defmethod operator-problem "$count" [_ path [op [least most]] v]
  (unless (and (sequential? v) (<= least (count v) most)) path {op [least most]} v))

;; =============================================================================
;; What is no pattern here
;; =============================================================================

(defn- known?
  "L2 Promote: can operator [name operand] be asked here?"
  [[op operand]]
  (and (contains? (methods operator-problem) op)
       (or (not= "$type" op) (contains? json-types operand))))

(defn unknown
  "L3 Promote: every operator inside JSON value `x`, a file of cases, that
   this runner does not know: a mistake of the file or a later version's,
   and no fault of the runtime."
  [x]
  (into [] (remove #(if-let [o (operator %)] (known? o) true)) (values-in x)))
