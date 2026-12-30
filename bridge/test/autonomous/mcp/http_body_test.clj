(ns autonomous.mcp.http-body-test
  "How long a request body may be: counted in bytes, on every way in."
  (:require [autonomous.bridge.client :as client]
            [autonomous.bridge.local :as local]
            [autonomous.mcp.http :as http]
            [autonomous.mcp.http.start :as http-start]
            [autonomous.mcp.server :as server]
            [autonomous.ring :as ring]
            [autonomous.ring.protocol :as protocol]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.io ByteArrayInputStream)
           (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)))

(def ^:private euros-over
  "One byte over the limit, a third of it in characters."
  (str (str/join (repeat (quot http/max-body-bytes 3) "€")) "é"))

(def ^:private euros-within (subs euros-over 1))

(defn- srv []
  (server/server (client/context {:target {:target/kind :local :target/id "app"} :channel (local/channel)})))

(defn- stream [^String s] (ByteArrayInputStream. (.getBytes s "UTF-8")))

(defn- post [body]
  {:request-method :post :uri "/mcp" :remote-addr "127.0.0.1" :headers {} :body body})

(deftest a-request-body-is-measured-in-bytes
  (let [too-big? (fn [body] (boolean (:too-big (http/ring->request (post body)))))
        at-limit (str/join (repeat http/max-body-bytes "x"))]
    (is (false? (too-big? nil)))
    (doseq [[body over?] [["" false] [at-limit false] [(str at-limit "x") true]
                          [euros-within false] [euros-over true]]]
      (is (= over? (too-big? body)))
      (is (= over? (too-big? (stream body)))))
    (is (= "é€" (:body (http/ring->request (post (stream "é€"))))))
    (testing "no more of a stream is read than says that it is too long"
      (let [body (stream (str/join (repeat 4 at-limit)))]
        (is (too-big? body))
        (is (< (* 2 http/max-body-bytes) (.available body)))))))

(deftest every-ring-door-measures-in-bytes
  (doseq [[door handle] {"the endpoint" (http/ring-handler (srv) (http/new-state) {})
                         "the wrap"     (ring/wrap-autonomous (fn [_] {:status 404}) {:routes []})}]
    (testing door
      (is (= [400 400 413 413]
             (map #(:status (handle (post %)))
                  [euros-within (stream euros-within) euros-over (stream euros-over)]))
          "what fits is read, and is no JSON"))))

(deftest the-protocol-endpoint-measures-in-bytes
  (let [handle (protocol/handler {:token "t"})
        over   (str/join (repeat (inc (quot protocol/max-body-bytes 3)) "€"))
        send   (fn [request]
                 (:status (handle (merge {:request-method :post :uri "/autonomous" :remote-addr "127.0.0.1"
                                          :headers {"content-type" "application/json" "authorization" "Bearer t"}}
                                         request))))]
    (is (= [400 400 413 413]
           (map #(send {:body %}) [(subs over 1) (stream (subs over 1)) over (stream over)])))
    (testing "what middleware parsed is measured as it is written back"
      (is (= [200 413] (map #(send {:body-params {:op "ping" :text %}}) ["€" over]))))))

(deftest the-listener-measures-in-bytes
  (let [h (:ok (http-start/start! (srv) {:bind "127.0.0.1" :port 0}))]
    (try
      (let [client (HttpClient/newHttpClient)
            status (fn [body]
                     (.statusCode (.send client
                                         (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" (:port h) "/mcp")))
                                             (.POST (HttpRequest$BodyPublishers/ofString body))
                                             (.build))
                                         (HttpResponse$BodyHandlers/ofString))))]
        (is (= [400 413] (map status [euros-within euros-over]))))
      (finally ((:stop! h))))))
