(ns autonomous.mcp.json
  "EDN to JSON and back, for MCP. Keywords keep their namespace
   (:todo/add is \"todo/add\"), sets become arrays, non-finite numbers
   become strings (JSON has none). Pure."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.data.json :as json])
  (:import (java.io PushbackReader StringReader)))

(def ->json-data
  "`x` as data any JSON writer accepts unchanged
   (autonomous.domain.wire/->json-data)."
  wire/->json-data)

(defn write
  "JSON text of EDN `x`."
  [x]
  (json/write-str (->json-data x)))

(defn read-json
  "EDN of JSON text `s`, object keys as keywords."
  [s]
  (json/read-str s :key-fn keyword))

(defn read-data
  "EDN of JSON text `s` exactly as JSON says it: object keys stay strings.
   For JSON documents read as documents (a JSON tool spec, a JSON Schema)."
  [s]
  (json/read-str s))

(defn- unreadable
  "L0 Promote: the refusal of text that is not one JSON value, and `why`."
  [why]
  (answer/refusal :json/unreadable why))

(defn- first-value
  "L1 Collect: Ok of the JSON value text `s` begins with, each object key read
   by `key-fn`, when nothing but space follows it."
  [s key-fn]
  (let [in    (PushbackReader. (StringReader. s) 64)
        value (json/read in :key-fn key-fn)]
    (if (= ::end (json/read in :eof-error? false :eof-value ::end))
      (answer/ok value)
      (unreadable "more than one JSON value"))))

(def ^:private too-deep
  (answer/refusal :json/too-deep "nested too deep"))

(defn- read-bounded
  "L2 Collect: Ok of the one JSON value text `s` is, each object key read by
   `key-fn`, or a refusal: :json/unreadable when it is not JSON or more
   follows the value, :json/too-deep when it nests deeper than anything here
   walks."
  [s key-fn]
  (try
    (answer/let-answer [value (first-value s key-fn)]
      (if (wire/nested-within? wire/max-depth value) (answer/ok value) too-deep))
    (catch Exception _not-json (unreadable "not JSON"))
    (catch StackOverflowError _ too-deep)))

(defn read-one
  "L3 Collect: `read-bounded` with object keys as strings. For text from a
   peer, which may be anything."
  [s]
  (read-bounded s identity))

(defn read-message
  "L3 Collect: `read-bounded` with object keys as keywords: a JSON-RPC
   message from an MCP client, whichever transport it came by."
  [s]
  (read-bounded s keyword))

;; =============================================================================
;; The outline of what is nested too deep
;; =============================================================================

(def ^:private token
  "A string, a run of opening or of closing brackets, or what is between."
  #"(?s)\"(?:[^\"\\]++|\\.)*+\"|[\[{]++|[\]}]++|[^\"\[\]{}]++")

(defn- levels
  "L0 Promote: how many levels deeper it is after `token`."
  [token]
  (case (first token)
    (\[ \{) (count token)
    (\] \}) (- (count token))
    0))

(defn- kept
  "L0 Promote: what the outline has of `token`, which leads from depth
   `before` to depth `after`: null where a second level opens, and nothing
   from there until it closes."
  [token before after]
  (cond
    (< before after) (str (when (zero? before) (first token)) (when (< before 2 (inc after)) "null"))
    (< after before) (when (zero? after) (last token))
    (< before 2)     token))

(defn- outline
  "L1 Promote: JSON text `s` with null for every array and object inside its
   outermost one. One pass that calls nothing once per level, so no depth is
   too deep."
  [s]
  (let [out  (StringBuilder.)
        add! (fn [before token]
               (let [after (+ before (levels token))]
                 (.append out (str (kept token before after)))
                 after))]
    (reduce add! 0 (re-seq token s))
    (str out)))

(defn read-outline
  "L4 Collect: what `read-one` answers for text `s`, with nil for every array
   and object inside the value. For text that is :json/too-deep: what it says
   of itself on its first level can still be told."
  [s]
  (read-one (outline s)))
