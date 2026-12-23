(ns autonomous.domain.wire
  "Values that cross a bridge. Whatever a tool returns must print as EDN and
   read back on the other side of a REPL, a socket or a process boundary.
   Pure."
  (:require #?(:clj  [clojure.edn :as edn]
               :cljs [cljs.reader :as reader])))

(def max-items
  "Longest sequence carried; an infinite seq must not hang a call."
  10000)

(defn- wire-key [k]
  (if (or (keyword? k) (string? k)) k (str k)))

(defn- regex? [x]
  (instance? #?(:clj java.util.regex.Pattern :cljs js/RegExp) x))

(defn- regex-source
  "The pattern text of regex `x`: a printed regex literal is not EDN, and
   JSON Schema's \"pattern\" is this text."
  [x]
  #?(:clj (str x) :cljs (.-source x)))

(defn- scalar?
  "L0 Promote: does `x`, no collection, print and read back as it is?"
  [x]
  (or (nil? x) (string? x) (number? x) (boolean? x) (keyword? x) (symbol? x) (uuid? x) (inst? x)))

(defn ->wire
  "L1 Promote: `x` as data every bridge can print and read back.

   Keeps nil, strings, numbers, booleans, keywords, symbols, uuids, insts and
   collections of them. Records become maps, seqs become vectors of at most
   `max-items`, a regex becomes its pattern text, JavaScript arrays and
   objects become ClojureScript data, and anything else becomes its `str`."
  [x]
  (cond
    (scalar? x)     x
    (regex? x)      (regex-source x)
    (map? x)        (into {} (map (fn [[k v]] [(wire-key k) (->wire v)])) x)
    (set? x)        (into #{} (map ->wire) x)
    (sequential? x) (into [] (comp (take max-items) (map ->wire)) x)
    #?@(:cljs [(array? x) (->wire (vec x))
               (object? x) (->wire (js->clj x))])
    :else           (str x)))

(defn- key-text [k]
  (if (keyword? k) (subs (str k) 1) (str k)))

(defn- non-finite?
  "True for NaN and the infinities. `==` compares the numbers: `=` answers
   true for one boxed NaN and itself."
  [x]
  (and (double? x) (or (not (== x x)) (== x ##Inf) (== x ##-Inf))))

(defn- inst-text
  "L0 Promote: instant `x` in ISO-8601: what its printed form, #inst \"..\",
   holds between the quotes."
  [x]
  (let [s (pr-str x)] (subs s 7 (dec (count s)))))

(defn- scalar->json
  "L1 Promote: `x`, no collection, as a JSON writer accepts it."
  [x]
  (cond
    (keyword? x)               (key-text x)
    (or (symbol? x) (uuid? x)) (str x)
    (inst? x)                  (inst-text x)
    (regex? x)                 (regex-source x)
    (non-finite? x)            (str x)
    :else                      x))

(defn ->json-data
  "L2 Promote: `x` as data any JSON writer accepts unchanged: keywords keep
   their namespace (:todo/add is \"todo/add\"), sets and seqs become vectors,
   uuids and insts become strings, a regex its pattern text, non-finite
   numbers become strings (JSON has none). All shaping happens here, so the
   codec runs with no options: ClojureWasm's write-str takes none and
   refuses lists and sets."
  [x]
  (cond
    (nil? x)  nil
    (map? x)  (into {} (map (fn [[k v]] [(key-text k) (->json-data v)])) x)
    (coll? x) (mapv ->json-data x)
    :else     (scalar->json x)))

(def max-depth
  "Deepest nesting taken from a peer. Whatever walks a value calls itself
   once per level, so a few kilobytes of brackets could end a thread."
  128)

(defn nested-within?
  "L1 Promote: do the collections of `x` nest at most `depth` deep?"
  [depth x]
  (or (not (coll? x))
      (and (pos? depth)
           (every? #(nested-within? (dec depth) %) (if (map? x) (concat (keys x) (vals x)) x)))))

(defn read-edn
  "One EDN value read from string `s`."
  [s]
  #?(:clj (edn/read-string s) :cljs (reader/read-string s)))

(defn print-edn
  "`x` printed as EDN text, unabridged and without metadata or namespace-map
   shorthand, so any EDN reader takes it back."
  [x]
  (binding [*print-length* nil
            *print-level* nil
            *print-meta* false
            *print-namespace-maps* false]
    (pr-str x)))
