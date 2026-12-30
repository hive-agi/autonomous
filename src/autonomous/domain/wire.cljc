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

(defn- wire-key [k]
  (if (or (keyword? k) (string? k)) k (str k)))

(defn exception-data
  "Exception `x` as data: {:class :message}, with :data when it carries
   ex-data. nil when `x` is no exception."
  [x]
  (when (instance? #?(:clj Throwable :cljs js/Error) x)
    (let [data (ex-data x)]
      (cond-> {:class   #?(:clj  (.getName (class x))
                           :cljs (if (instance? ExceptionInfo x) "ExceptionInfo" (str (.-name x))))
               :message (ex-message x)}
        (some? data) (assoc :data data)))))

(defn ->wire
  "`x` as data every bridge can print and read back.

   Keeps nil, strings, numbers, booleans, keywords, symbols, uuids, insts and
   collections of them. Records become maps, seqs become vectors of at most
   `max-items`, an exception becomes its `exception-data`, JavaScript arrays and objects become ClojureScript data, and
   anything else becomes its `str`."
  [x]
  (cond
    (or (nil? x) (string? x) (number? x) (boolean? x) (keyword? x)
        (symbol? x) (uuid? x) (inst? x)) x
    (map? x)        (into {} (map (fn [[k v]] [(wire-key k) (->wire v)])) x)
    (set? x)        (into #{} (map ->wire) x)
    (sequential? x) (into [] (comp (take max-items) (map ->wire)) x)
    (exception-data x) (->wire (exception-data x))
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

(defn- name-text
  "All of the text of keyword or symbol `x`, without a keyword's colon."
  [x]
  (if (keyword? x) (subs (str x) 1) (str x)))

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
