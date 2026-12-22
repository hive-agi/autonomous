(ns autonomous.domain.message
  "The JSON form of the autonomous protocol (doc/protocol.md): the same
   Requests, Answers and frames the EDN wire carries, so a runtime in any
   language can speak them.

   One rule relates the two forms. Writing: a keyword becomes its text
   (:ws/type is \"ws/type\", :unknown-tool is \"unknown-tool\") and a set
   becomes an array (autonomous.domain.wire/->json-data). Reading: an
   object key that is keyword text becomes that keyword again, and so does
   the value of the few fields whose value is a keyword (an op, a scope, an
   error type, a journal kind). Every other string stays a string, so an
   app's own data is never reinterpreted.

   Input is JSON as data (string keys), not text: the platform's own JSON
   parser reads the text. Reading is idempotent. Pure."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.string :as str]))

(def ^:private digits (set "0123456789"))

(def ^:private start-chars
  (set "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ_*+!?$<>=-"))

(def ^:private rest-chars
  (into start-chars "0123456789."))

(defn- segment?
  "True when `s` is a name that does not begin like a number: as EDN has
   it, no digit follows a leading sign."
  [s]
  (let [[a b] (seq s)]
    (and (contains? start-chars a)
         (not (and (contains? #{\- \+} a) (contains? digits b)))
         (every? rest-chars s))))

(defn- keyword-text?
  "True when string `s` prints and reads back as one EDN keyword: a name,
   or a namespace and a name around one slash."
  [s]
  (if-let [i (str/index-of s "/")]
    (and (segment? (subs s 0 i)) (segment? (subs s (inc i))))
    (segment? s)))

(defn- text->keyword
  "The keyword string `x` names; anything that is not keyword text as it is."
  [x]
  (if (and (string? x) (keyword-text? x)) (keyword x) x))

(defn- keyed
  "JSON data `x` with every object key that is keyword text as a keyword."
  [x]
  (cond
    (map? x)        (into {} (map (fn [[k v]] [(text->keyword k) (keyed v)])) x)
    (sequential? x) (mapv keyed x)
    :else           x))

(defn- keyword-at
  "Map `m` with the value of each key of `ks` it holds read as a keyword."
  [m ks]
  (reduce (fn [m k] (if (contains? m k) (update m k text->keyword) m)) m ks))

(defn- within
  "Map `m` with `f` applied to the map at `k`, when there is one."
  [m k f]
  (if (map? (get m k)) (update m k f) m))

(defn read-request
  "The Request in JSON data `json`; not validated (autonomous.runtime.rpc
   does that), and anything but an object is answered as it is."
  [json]
  (let [req (keyed json)]
    (if (map? req)
      (cond-> (keyword-at req [:op])
        (sequential? (:scopes req)) (update :scopes #(into #{} (map text->keyword) %)))
      req)))

(def ^:private entry-fields
  "Fields holding a keyword in one entry of a :journal or :trace answer."
  {:journal [:kind :outcome]
   :trace   [:type :kind :status]})

(defn- read-refusal [error] (keyword-at error [:type]))

(defn- read-entry [op entry]
  (if (map? entry)
    (-> (keyword-at entry (entry-fields op))
        (within :error read-refusal)
        (within :approval #(keyword-at % [:decision])))
    entry))

(defn- read-entries [op a]
  (if (and (entry-fields op) (sequential? (get-in a [:ok :entries])))
    (update-in a [:ok :entries] #(mapv (partial read-entry op) %))
    a))

(defn- answer-shape?
  "True when `a` carries exactly one of :ok, :pending (an id) and :error
   (an object with a message)."
  [a]
  (and (map? a)
       (= 1 (count (select-keys a [:ok :pending :error])))
       (or (contains? a :ok)
           (string? (:pending a))
           (and (map? (:error a)) (string? (:message (:error a)))))))

(defn read-answer
  "The Answer to a request of `op` in JSON data `json`, or a
   :channel/bad-answer refusal when it is not an Answer."
  [op json]
  (let [a (keyed json)]
    (if (answer-shape? a)
      (read-entries op (within a :error read-refusal))
      (answer/refusal :channel/bad-answer "the runtime answered something that is not an Answer"))))

(defn read-frame
  "The websocket frame in JSON data `json`: a map with a keyword :ws/type,
   or nil. The request or answer it carries is still JSON data
   (read-request, read-answer)."
  [json]
  (when (map? json)
    (let [f (into {} (map (fn [[k v]] [(text->keyword k) v])) json)
          f (keyword-at f [:ws/type :runtime/kind])]
      (when (keyword? (:ws/type f))
        (within f :error (comp read-refusal keyed))))))

(def write
  "Request, Answer or frame as JSON data."
  wire/->json-data)
