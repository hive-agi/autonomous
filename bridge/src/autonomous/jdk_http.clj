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

(defn- cleartext? [url]
  (str/starts-with? (str/lower-case url) "http:"))

(defn request-builder
  "A builder of `method` (a keyword or text) to `url` with `headers`, its
   reply awaited for at most `timeout-ms`.

   Over plain http it speaks HTTP/1.1. The client would else offer an upgrade
   to HTTP/2 with every request, and a server that knows no such upgrade may
   drop the connection when it answers before it has read the body: the next
   request on it then fails, although it was a good one. Over https the two
   agree on a version while connecting."
  ^HttpRequest$Builder [{:keys [url headers]} method ^HttpRequest$BodyPublisher publisher timeout-ms]
  (let [b (-> (HttpRequest/newBuilder (URI/create url))
              (.timeout (Duration/ofMillis (long timeout-ms)))
              (.method (str/upper-case (name method)) publisher))]
    (when (cleartext? url)
      (.version b HttpClient$Version/HTTP_1_1))
    (doseq [[k v] headers :when (not (restricted (str/lower-case (str k))))]
      (.header b (str k) (str v)))
    b))
