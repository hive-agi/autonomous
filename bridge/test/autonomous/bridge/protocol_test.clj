(ns autonomous.bridge.protocol-test
  "The HTTP binding of the protocol, both ends: the :protocol target and its
   channel against a stub HTTP client, the Ring endpoint against plain
   request maps, and one real round trip judged by the conformance suite."
  (:require [autonomous.bridge.channel :as channel]
            [autonomous.bridge.http :as http]
            [autonomous.bridge.port :as port]
            [autonomous.bridge.protocol :as protocol]
            [autonomous.config :as config]
            [autonomous.conformance :as conformance]
            [autonomous.conformance.kit :as kit]
            [autonomous.conformance.report :as report]
            [autonomous.domain.answer :as answer]
            [autonomous.mcp.json :as json]
            [autonomous.ring.protocol :as endpoint]
            [autonomous.runtime.registry :as registry]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as http-kit]))

;; -----------------------------------------------------------------------------
;; Configuration

(defn- target-of [args]
  (let [{:keys [ok error]} (config/promote {} {} (:opts (config/parse-args args)) nil)]
    (or (:targets ok) (:target ok) error)))

(deftest a-url-is-enough-to-name-a-target
  (is (= {:target/kind :protocol :target/id "app" :url "https://shop.example/autonomous"}
         (target-of ["--url" "https://shop.example/autonomous"])))
  (is (= {:target/kind :protocol :target/id "shop" :url "https://shop.example/a" :token-env "SHOP"}
         (target-of ["--url" "https://shop.example/a" "--token-env" "SHOP" "--target-id" "shop"])))
  (testing "beside other apps it makes a fleet"
    (is (= [[:protocol "shop"] [:nrepl "api"]]
           (map (juxt :target/kind :target/id)
                (target-of ["--url" "https://shop.example/a" "--target-id" "shop"
                            "--port" "7888" "--target-id" "api"]))))))

(deftest a-target-that-would-leak-a-credential-is-refused
  (doseq [args [["--url" "http://shop.example/a" "--token-env" "SHOP"]
                ["--url" "https://user:pw@shop.example/a"]
                ["--url" "https://shop.example/a?key=1"]]]
    (is (= "invalid configuration" (:message (target-of args))) (pr-str args)))
  (testing "a file may not hold the token itself"
    (is (:error (config/promote {:targets [{:channel :protocol :app "shop" :url "https://x" :token "s"}]} {} {} nil)))
    (is (:ok (config/promote {:targets [{:channel :protocol :app "shop" :url "https://x" :token-env "S"}]} {} {} nil)))))

(deftest the-target-wide-token-reference-names-its-variable
  (is (= {:token-env "SHOP"} (http/credential-reference {:token-env "SHOP"} {:actor "ada"})))
  (is (= {:token-env "ADA"} (http/credential-reference {:token-env "SHOP" :credentials {"ada" {:token-env "ADA"}}}
                                                       {:actor "ada"})))
  (is (nil? (http/credential-reference {} {:actor "ada"}))))

;; -----------------------------------------------------------------------------
;; The channel

(defn- stub-client
  "An IHttpClient answering `reply`, an Answer, and keeping each request in
   atom `seen`."
  [seen reply]
  (reify port/IHttpClient
    (-request! [_ req] (swap! seen conj req) reply)
    (-open-stream! [_ _ _] (answer/refusal :channel/stream-refused "none"))))

(defn- secrets [m]
  (reify port/ICredentialSource
    (-resolve-token! [_ {:keys [token-env]}] (answer/ok (get m token-env)))))

(def ^:private target
  {:target/kind :protocol :target/id "shop" :url "https://shop.example/autonomous" :token-env "SHOP"
   :credential-source (secrets {"SHOP" "s3cret"})})

(defn- sent-and-answered [target reply request]
  (let [seen (atom [])
        a    (port/-send (protocol/channel target (stub-client seen reply)) request nil)]
    [@seen a]))

(defn- replied [status body] (answer/ok {:status status :headers {} :body body}))

(deftest a-request-is-posted-as-json-with-the-bridges-token
  (let [[[req :as reqs] a] (sent-and-answered target (replied 200 "{\"ok\":{\"sku\":\"x\"}}")
                                              {:op :call :tool "t" :args {:n 1} :actor "ada" :scopes #{:write}})]
    (is (= {:ok {:sku "x"}} a))
    (is (= 1 (count reqs)))
    (is (= [:post "https://shop.example/autonomous"] ((juxt :method :url) req)))
    (is (= "Bearer s3cret" (get-in req [:headers "authorization"])))
    (is (= {"op" "call" "tool" "t" "args" {"n" 1} "actor" "ada" "scopes" ["write"]} (json/read-data (:body req))))))

(deftest a-configured-token-that-is-unset-sends-nothing
  (let [[reqs a] (sent-and-answered (assoc target :credential-source (secrets {})) (replied 200 "{\"ok\":1}") {:op :ping})]
    (is (= [] reqs))
    (is (= :channel/credential-unset (get-in a [:error :type])))))

(deftest what-comes-back-is-an-answer-or-a-refusal
  (doseq [[reply type]
          [[(replied 200 "<html>") :channel/bad-answer]
           [(replied 200 "") :channel/bad-answer]
           [(replied 200 "{\"ok\":1,\"pending\":\"p\"}") :channel/bad-answer]
           [(replied 401 "{\"error\":{\"type\":\"auth/unauthorized\",\"message\":\"m\"}}") :auth/unauthorized]
           [(replied 500 "{\"ok\":1}") :channel/http-status]
           [(replied 302 "") :channel/http-status]
           [(replied 502 "<html>") :channel/http-status]
           [(answer/refusal :channel/outcome-unknown "late") :channel/outcome-unknown]]]
    (is (= type (get-in (second (sent-and-answered target reply {:op :ping})) [:error :type])) (pr-str reply))))

(deftest the-url-is-the-one-runtime
  (let [ch (protocol/channel (assoc target :url "https://shop.example/a") (stub-client (atom []) (replied 200 "{\"ok\":1}")))]
    (is (= [{:runtime/id "endpoint" :runtime/kind :protocol :runtime/label "autonomous protocol at shop.example/a"}]
           (:ok (port/-runtimes ch))))
    (is (= {:ok 1} (port/-send ch {:op :ping} "endpoint")))
    (is (= :channel/unknown-runtime (get-in (port/-send ch {:op :ping} "tab") [:error :type])))
    (is (satisfies? port/IRuntimeChannel (channel/make target)))))

;; -----------------------------------------------------------------------------
;; The Ring endpoint

(defn- kit-instance []
  (doto (registry/instance) (registry/with-instance kit/register!)))

(def ^:private json-headers {"content-type" "application/json; charset=utf-8"})
(def ^:private bearer (assoc json-headers "authorization" "Bearer s3cret"))

(defn- post [headers body]
  {:request-method :post :uri "/autonomous" :remote-addr "203.0.113.9" :headers headers
   :body (java.io.ByteArrayInputStream. (.getBytes (str body) "UTF-8"))})

(deftest the-endpoint-serves-the-bridge-and-refuses-everyone-else
  (let [handle (endpoint/handler {:token "s3cret" :instance (kit-instance)})
        ping   "{\"op\":\"ping\"}"]
    (doseq [[request status]
            [[(post bearer ping) 200]
             [(post bearer "{\"op\":\"nope\"}") 200]
             [(post bearer "not json") 400]
             [(post bearer "") 400]
             [(post bearer (str ping ping)) 400]
             [(post bearer (apply str (repeat 1000000 "["))) 400]
             [(post json-headers ping) 401]
             [(post (assoc json-headers "authorization" "Bearer s3cres") ping) 401]
             [(post (assoc json-headers "authorization" "Bearer ") ping) 401]
             [(post (assoc bearer "origin" "https://evil.example") ping) 403]
             [(post (assoc bearer "content-type" "text/plain") ping) 415]
             [(post (dissoc bearer "content-type") ping) 415]
             [(assoc (post bearer ping) :request-method :get) 405]
             [(post bearer (apply str (repeat (inc (* 4 1024 1024)) "x"))) 413]]]
      (let [reply (handle request)
            a     (json/read-data (:body reply))]
        (is (= status (:status reply)) (pr-str (:headers request)))
        (is (= 1 (count (select-keys a ["ok" "error"]))) "always an Answer")
        (is (= "application/json" (get-in reply [:headers "Content-Type"])))))
    (testing "the async arity answers the same"
      (is (= 200 (:status (let [p (promise)] (handle (post bearer ping) #(deliver p %) #(deliver p %)) @p)))))
    (testing "a body past the limit is not read to its end"
      (let [read-bytes (atom 0)
            endless    (proxy [java.io.InputStream] []
                         (close [] nil)
                         (read ([] (swap! read-bytes inc) 32)
                           ([_bytes _from length] (swap! read-bytes + length) length)))]
        (is (= 413 (:status (handle (assoc (post bearer "") :body endless)))))
        (is (< @read-bytes (* 3 endpoint/max-body-bytes)))))
    (testing "middleware may have parsed the body already"
      (is (= 200 (:status (handle (assoc (post bearer "") :body-params {:op "ping"}))))))))

(deftest an-endpoint-asked-to-serves-its-own-host-without-a-token
  (let [handle (endpoint/handler {:loopback? true :instance (kit-instance)})]
    (doseq [[addr headers status] [["127.0.0.1" {} 200] ["203.0.113.9" {} 403] [nil {} 403]
                                   ["127.0.0.1" {"x-forwarded-for" "203.0.113.9"} 403]
                                   ["127.0.0.1" {"Forwarded" "for=203.0.113.9"} 403]]]
      (is (= status (:status (handle (assoc (post (merge json-headers headers) "{\"op\":\"ping\"}") :remote-addr addr))))
          (pr-str addr headers)))))

(deftest a-missing-token-never-opens-the-endpoint
  (doseq [opts [nil {} {:loopback? false} {:token nil} {:token ""} {:token "  "} {:token nil :loopback? true}]]
    (is (thrown? clojure.lang.ExceptionInfo (endpoint/handler opts)) (pr-str opts))
    (is (thrown? clojure.lang.ExceptionInfo (endpoint/wrap-protocol identity opts)) (pr-str opts))))

(deftest the-middleware-takes-its-path-and-no-other
  (let [app (endpoint/wrap-protocol (constantly {:status 404 :body "app"}) {:token "s3cret" :instance (kit-instance)})]
    (is (= 200 (:status (app (post bearer "{\"op\":\"ping\"}")))))
    (is (= "app" (:body (app (assoc (post bearer "") :uri "/autonomous/x")))))))

(deftest a-bridge-drives-an-app-over-real-http
  (let [stop (http-kit/run-server (endpoint/handler {:token "s3cret" :instance (kit-instance)})
                                  {:ip "127.0.0.1" :port 0})
        url  (str "http://127.0.0.1:" (:local-port (meta stop)) "/autonomous")]
    (try
      (let [report (conformance/run-suite (conformance/channel-send (channel/make (assoc target :url url)) nil))]
        (is (report/conformant? report) (str/join "\n" (report/lines report)))
        (is (every? #{:passed} (map :status report)) "every level, async and lease included"))
      (finally (stop)))))
