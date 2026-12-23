(ns autonomous.jdk-http-test
  "What the bridge's two HTTP clients put on the wire, seen by a real
   http-kit server on 127.0.0.1."
  (:require [autonomous.bridge.http.jdk :as jdk]
            [autonomous.bridge.port :as port]
            [autonomous.openapi.http :as openapi]
            [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as hk]))

(deftest no-client-offers-an-upgrade
  (let [seen (atom [])
        srv  (hk/run-server (fn [req] (swap! seen conj (:headers req)) {:status 200 :body "{}"})
                            {:ip "127.0.0.1" :port 0 :legacy-return-value? false})
        req  {:method :post :url (str "http://127.0.0.1:" (hk/server-port srv) "/")
              :headers {"x-mine" "1" "Upgrade" "h2c" "Connection" "upgrade"} :body "{}"}]
    (try
      (is (= 200 (get-in (port/-request! (jdk/client) (assoc req :rpc-id 1)) [:ok :status])))
      (is (= 200 (:status (openapi/request! req))))
      (is (= ["1" "1"] (map #(get % "x-mine") @seen)))
      (testing "a server that ignores the offer may drop the connection under the next request"
        (is (not-any? #(or (contains? % "upgrade") (contains? % "http2-settings")) @seen)))
      (finally @(hk/server-stop! srv {:timeout 1000})))))
