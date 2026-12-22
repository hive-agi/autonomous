(ns autonomous.mcp.json
  "EDN to JSON and back, for MCP. Keywords keep their namespace
   (:todo/add is \"todo/add\"), sets become arrays, non-finite numbers
   become strings (JSON has none). Pure."
  (:require [autonomous.domain.wire :as wire]
            [clojure.data.json :as json]))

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
