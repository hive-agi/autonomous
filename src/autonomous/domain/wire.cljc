(ns autonomous.domain.wire
  "Values that cross a bridge. Whatever a tool returns must print as EDN and
   read back on the other side of a REPL, a socket or a process boundary.
   Pure."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            #?(:clj  [clojure.edn :as edn]
               :cljs [cljs.reader :as reader])))

(def max-items
  "Longest sequence carried; an infinite seq must not hang a call."
  10000)

(defn whole-text
  "L0 Promote: text `s` with U+FFFD for each surrogate that lacks its other
   half: such a one has no UTF-8 form, so no socket can carry it. ClojureWasm
   strings hold none."
  [s]
  #?(:cljw s
     :cljs (.replace s (js/RegExp. "[\\ud800-\\udfff]" "gu") "\ufffd")
     :clj  (str/replace s #"[\ud800-\udfff]" "\ufffd")))

(defn- unit-at
  "L0 Promote: the number of character `i` of `s`."
  [s i]
  #?(:cljs (.charCodeAt s i) :default (int (nth s i))))

(defn cut-text
  "L1 Promote: the first `n` characters of `s`, or one fewer when the cut
   would come between the two halves of one."
  [s n]
  (cond
    (<= (count s) n)                                      s
    (and (pos? n)
         (<= 0xD800 (unit-at s (dec n)) 0xDBFF)
         (<= 0xDC00 (unit-at s n) 0xDFFF))                (subs s 0 (dec n))
    :else                                                 (subs s 0 n)))

(defn exception-data
  "What `->wire` makes of exception `x`: {:class :message}, with :data when it carries
   ex-data. nil when `x` is no exception."
  [x]
  (when (instance? #?(:clj Throwable :cljs js/Error) x)
    (let [data (ex-data x)]
      (cond-> {:class   #?(:clj  (.getName (class x))
                           :cljs (if (instance? ExceptionInfo x) "ExceptionInfo" (str (.-name x))))
               :message (ex-message x)}
        (some? data) (assoc :data data)))))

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

(defn cut?
  "L0: is vector `x` a list that `->wire` cut at `max-items`? Its metadata
   says so; equality and printing do not see it."
  [x]
  (true? (::cut? (meta x))))

(defn- bounded
  "L0: the first `max-items` of sequence `x`, each through `f`, as a vector
   that is `cut?` when there were more."
  [f x]
  (let [v (into [] (comp (take max-items) (map f)) x)]
    (if (or (cut? x) (and (= max-items (count v)) (seq (drop max-items x))))
      (with-meta v {::cut? true})
      v)))

(def max-depth
  "Deepest nesting taken from a peer. Whatever walks a value calls itself
   once per level, so a few kilobytes of brackets could end a thread."
  128)

(defn- shallow?
  "L1: do the collections and the exceptions `->wire` would keep of `x` nest
   at most `depth` deep?"
  [depth x]
  (let [x (or (exception-data x) x)]
    (or (not (coll? x))
        (and (pos? depth)
             (every? #(shallow? (dec depth) %)
                     (if (map? x) (concat (keys x) (vals x)) (take max-items x)))))))

(defn- exception->wire
  "L1 Promote: exception `x` as its `exception-data` through `f`, or as the text
   \"class: message\" when its data nests deeper than `max-depth`."
  [f x]
  (let [data (exception-data x)]
    (if (shallow? max-depth data)
      (f data)
      (str (:class data) ": " (:message data)))))

(defn ->wire
  "L1 Promote: `x` as data every bridge can print and read back.

   Keeps nil, strings, numbers, booleans, keywords, symbols, uuids, insts and
   collections of them. Records become maps, seqs become vectors of at most
   `max-items` (`cut?` when there were more), a regex becomes its pattern
   text, JavaScript arrays and objects become ClojureScript data, and
   anything else becomes its `str`."
  [x]
  (cond
    (scalar? x)     x
    (regex? x)      (regex-source x)
    (map? x)        (into {} (map (fn [[k v]] [(wire-key k) (->wire v)])) x)
    (set? x)        (into #{} (map ->wire) x)
    (sequential? x) (bounded ->wire x)
    #?@(:cljs [(array? x) (->wire (vec x))
               (object? x) (->wire (js->clj x))])
    (exception-data x) (exception->wire ->wire x)
    :else           (str x)))

(defn- name-text
  "L0 Promote: all of the text of `x`, a keyword's without its colon."
  [x]
  (if (keyword? x) (subs (str x) 1) (str x)))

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
    (string? x)                (whole-text x)
    (keyword? x)               (whole-text (name-text x))
    (symbol? x)                (whole-text (str x))
    (uuid? x)                  (str x)
    (inst? x)                  (inst-text x)
    (regex? x)                 (whole-text (regex-source x))
    (non-finite? x)            (str x)
    :else                      x))

(defn ->json-data
  "L2 Promote: `x` as data any JSON writer accepts unchanged: keywords keep
   their namespace (:todo/add is \"todo/add\"), sets and seqs become vectors,
   uuids and insts become strings, a regex its pattern text, non-finite
   numbers become strings (JSON has none), text is whole characters
   (`whole-text`). All shaping happens here, so the codec runs with no
   options: ClojureWasm's write-str takes none and refuses lists and sets."
  [x]
  (cond
    (nil? x)  nil
    (map? x)  (into {} (map (fn [[k v]] [(whole-text (name-text k)) (->json-data v)])) x)
    (coll? x) (mapv ->json-data x)
    :else     (scalar->json x)))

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

(def ^:private letters
  (set "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"))

(def ^:private simple-chars
  (into letters "0123456789-_.?!*"))

(def ^:private name-chars
  "The ASCII characters that may stand in an EDN name."
  (into simple-chars "+$%&=<>:#'/|"))

(defn- simple-name?
  "True when `s` is a name on sight: a letter, then plain characters."
  [s]
  (and (contains? letters (first s)) (every? simple-chars s)))

(defn- space-code?
  "True when code unit `n`, beyond ASCII, is a space, a control or an
   invisible character: some readers end a name there, others do not."
  [n]
  (or (<= 0x80 n 0xA0) (= 0x1680 n) (= 0x180E n) (<= 0x2000 n 0x200F)
      (<= 0x2028 n 0x202F) (<= 0x205F n 0x206F) (= 0x3000 n) (= 0xFEFF n)))

(defn- name-char? [c]
  (let [n #?(:cljs (.charCodeAt c 0) :default (int c))]
    (if (< n 0x80) (contains? name-chars c) (not (space-code? n)))))

(defn- plain?
  "True when `x` is a simple name, or two with one slash between, and that is
   all its text: ClojureScript gives a text with more slashes the first part
   as its name, and prints the whole."
  [x]
  (let [ns-part (namespace x)
        name-part (name x)]
    (and (simple-name? name-part)
         (or (nil? ns-part) (simple-name? ns-part))
         (= (name-text x) (if ns-part (str ns-part "/" name-part) name-part)))))

(defn- slash-between?
  "True when the slash in text `s`, if it has one, stands between two names or
   is a name itself. Hosts read any other slash differently, or not at all."
  [s]
  (let [at (str/index-of s "/")]
    (or (nil? at)
        (= "/" s)
        (let [after (subs s (inc at))]
          (and (pos? at)
               (or (= "/" after)
                   (and (not= "" after) (not (str/includes? after "/")))))))))

(defn- prints-as-itself?
  "True when keyword or symbol `x` prints as text that every EDN reader
   takes back as `x` and nothing else."
  [x]
  (or (plain? x)
      (and (every? name-char? (str x))
           (slash-between? (name-text x))
           (try (= x (read-edn (pr-str x)))
                (catch #?(:clj Exception :cljs :default) _unreadable false)))))

(defn- odd-name?
  "True for a keyword or symbol whose text is not EDN: printed, it would read
   back as something else, or as several things."
  [x]
  (and (or (keyword? x) (symbol? x)) (not (prints-as-itself? x))))

(defn- print-plain
  "L0 Promote: `x` printed unabridged and without metadata or namespace-map
   shorthand."
  [x]
  (binding [*print-length* nil
            *print-level* nil
            *print-meta* false
            *print-namespace-maps* false]
    (pr-str x)))

(defn- with-whole-text
  "L1 Promote: `x` with every string and name in it as `whole-text` has it."
  [x]
  (walk/postwalk (fn [y]
                   (cond (string? y)                    (whole-text y)
                         (or (keyword? y) (symbol? y)) (let [t (name-text y) w (whole-text t)] (if (= t w) y w))
                         :else                          y))
                 x))

(defn print-edn
  "`x` printed as EDN text, unabridged and without metadata or namespace-map
   shorthand, so any EDN reader takes it back.

   A keyword or symbol whose text is not EDN is printed as the string of
   that text. JSON object keys arrive as keywords, whatever they hold, and a
   printer escapes only strings. The text is whole characters (`whole-text`),
   so it has a UTF-8 form."
  [x]
  (let [named (if (some odd-name? (tree-seq coll? seq x))
                (walk/postwalk #(if (odd-name? %) (name-text %) %) x)
                x)
        text  (print-plain named)]
    (if (= text (whole-text text))
      text
      (whole-text (print-plain (with-whole-text named))))))
