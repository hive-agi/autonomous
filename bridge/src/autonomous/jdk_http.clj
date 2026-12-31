(ns autonomous.jdk-http
  "Boundary: a java.net.http request of a ring-style one, as every client of
   the bridge builds it (autonomous.bridge.http.jdk, autonomous.openapi.http)."
  (:require [clojure.string :as str])
  (:import (java.net URI)
           (java.net.http HttpClient$Version HttpRequest HttpRequest$BodyPublisher HttpRequest$Builder)
           (java.time Duration)))

(def ^:private restricted
  "Headers java.net.http sets itself and refuses from callers."
  #{"host" "content-length" "connection" "upgrade" "expect"})

(defn- cleartext?
  "L0 Promote: true when `url` names plain http."
  [url]
  (str/starts-with? (str/lower-case url) "http:"))

(defn- versioned
  "L1 Boundary: builder `b` of a request to `url`, which speaks HTTP/1.1 over
   plain http. The client would else offer an upgrade to HTTP/2 with every
   request, and a server that knows no such upgrade may drop the connection
   when it answers before it has read the body: the next request on it then
   fails, although it was a good one. Over https the two agree on a version
   while connecting."
  ^HttpRequest$Builder [^HttpRequest$Builder b url]
  (if (cleartext? url) (.version b HttpClient$Version/HTTP_1_1) b))

(defn- with-headers
  "L1 Boundary: builder `b` with `headers`, but for the ones the client sets
   itself."
  ^HttpRequest$Builder [^HttpRequest$Builder b headers]
  (reduce (fn [^HttpRequest$Builder b [k v]] (.header b (str k) (str v)))
          b
          (remove (comp restricted str/lower-case str key) headers)))

(defn request-builder
  "L2 Boundary: a builder of `method` (a keyword or text) to `url` with
   `headers`, its reply awaited for at most `timeout-ms`."
  ^HttpRequest$Builder [{:keys [url headers]} method ^HttpRequest$BodyPublisher publisher timeout-ms]
  (-> (HttpRequest/newBuilder (URI/create url))
      (.timeout (Duration/ofMillis (long timeout-ms)))
      (.method (str/upper-case (name method)) publisher)
      (versioned url)
      (with-headers headers)))
