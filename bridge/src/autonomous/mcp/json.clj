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

(defn read-one
  "Ok of the one JSON value text `s` is, object keys as strings, or a
   :json/unreadable refusal: not JSON, more after the value, or nested too
   deep to read. For text from a peer, which may be anything."
  [s]
  (try
    (let [in    (PushbackReader. (StringReader. s) 64)
          value (json/read in)]
      (if (= ::end (json/read in :eof-error? false :eof-value ::end))
        (answer/ok value)
        (answer/refusal :json/unreadable "more than one JSON value")))
    (catch Exception _not-json (answer/refusal :json/unreadable "not JSON"))
    (catch StackOverflowError _too-deep (answer/refusal :json/unreadable "nested too deep"))))
