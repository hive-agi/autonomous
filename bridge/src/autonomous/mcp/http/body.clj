(ns autonomous.mcp.http.body
  "The text of an HTTP request body, measured in bytes, whichever server or
   middleware hands it over."
  (:require [clojure.java.io :as io])
  (:import (java.nio.charset StandardCharsets)))

(defn- string-text
  "L0 Promote: string `s`, or nil when it is over `limit` bytes in UTF-8. No
   text has fewer bytes than characters."
  [limit ^String s]
  (when (and (<= (count s) limit)
             (<= (alength (.getBytes s StandardCharsets/UTF_8)) limit))
    s))

(defn- stream-text
  "L0 Collect: the UTF-8 text of `body`, or nil when it is over `limit` bytes:
   no more than one byte past the limit is read."
  [limit body]
  (with-open [in (io/input-stream body)]
    (let [bytes (.readNBytes in (inc limit))]
      (when (<= (alength bytes) limit) (String. bytes StandardCharsets/UTF_8)))))

(defn bounded-text
  "L1 Collect: the text of request body `body` (nil, a string, a stream, a file
   or bytes), or nil when it is over `limit` bytes."
  [limit body]
  (cond (nil? body)    ""
        (string? body) (string-text limit body)
        :else          (stream-text limit body)))
