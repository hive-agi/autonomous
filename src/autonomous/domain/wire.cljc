(ns autonomous.domain.wire
  "Values that cross a bridge. Whatever a tool returns must print as EDN and
   read back on the other side of a REPL, a socket or a process boundary.
   Pure."
  (:require [clojure.walk :as walk]
            #?(:clj  [clojure.edn :as edn]
               :cljs [cljs.reader :as reader])))

(def max-items
  "Longest sequence carried; an infinite seq must not hang a call."
  10000)

(defn- wire-key [k]
  (if (or (keyword? k) (string? k)) k (str k)))

(defn ->wire
  "`x` as data every bridge can print and read back.

   Keeps nil, strings, numbers, booleans, keywords, symbols, uuids, insts and
   collections of them. Records become maps, seqs become vectors of at most
   `max-items`, JavaScript arrays and objects become ClojureScript data, and
   anything else becomes its `str`."
  [x]
  (cond
    (or (nil? x) (string? x) (number? x) (boolean? x) (keyword? x)
        (symbol? x) (uuid? x) (inst? x)) x
    (map? x)        (into {} (map (fn [[k v]] [(wire-key k) (->wire v)])) x)
    (set? x)        (into #{} (map ->wire) x)
    (sequential? x) (into [] (comp (take max-items) (map ->wire)) x)
    #?@(:cljs [(array? x) (->wire (vec x))
               (object? x) (->wire (js->clj x))])
    :else           (str x)))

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

(defn- prints-as-itself?
  "True when keyword or symbol `x` prints as text that every EDN reader
   takes back as `x` and nothing else."
  [x]
  (or (and (simple-name? (name x))
           (or (nil? (namespace x)) (simple-name? (namespace x))))
      (and (every? name-char? (str x))
           (try (= x (read-edn (pr-str x)))
                (catch #?(:clj Exception :cljs :default) _unreadable false)))))

(defn- odd-name?
  "True for a keyword or symbol whose text is not EDN: printed, it would read
   back as something else, or as several things."
  [x]
  (and (or (keyword? x) (symbol? x)) (not (prints-as-itself? x))))

(defn- name-text [x]
  (if (keyword? x) (subs (str x) 1) (str x)))

(defn print-edn
  "`x` printed as EDN text, unabridged and without metadata or namespace-map
   shorthand, so any EDN reader takes it back.

   A keyword or symbol whose text is not EDN is printed as the string of
   that text. JSON object keys arrive as keywords, whatever they hold, and a
   printer escapes only strings."
  [x]
  (binding [*print-length* nil
            *print-level* nil
            *print-meta* false
            *print-namespace-maps* false]
    (pr-str (if (some odd-name? (tree-seq coll? seq x))
              (walk/postwalk #(if (odd-name? %) (name-text %) %) x)
              x))))
