(ns autonomous.bridge.ws-json-test
  "A runtime that speaks JSON over the websocket: the codec its first frame
   chooses, the protocol version it may name, and the whole conformance
   suite through a fake socket. EDN runtimes are autonomous.bridge.ws-test."
  (:require [autonomous.bridge.auth :as auth]
            [autonomous.bridge.port :as port]
            [autonomous.bridge.ws :as ws]
            [autonomous.bridge.ws.codec :as codec]
            [autonomous.conformance :as conformance]
            [autonomous.conformance.kit :as kit]
            [autonomous.conformance.report :as report]
            [autonomous.domain.wire :as wire]
            [autonomous.mcp.json :as json]
            [autonomous.runtime.registry :as registry]
            [autonomous.runtime.rpc :as rpc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private entries [(auth/token-entry "aut_kit" "kit" [:runtime])])

(defn- kit-answer
  "(fn [request] answer), JSON data both, of a fresh runtime holding the kit."
  []
  (let [instance (registry/instance)]
    (registry/with-instance instance kit/register!)
    (fn [request] (registry/with-instance instance #(rpc/rpc-json request)))))

(defn- peer!
  "A socket on `hubs` whose far end answers each :request through `answer`
   as JSON text, or not at all when that is nil. Answers {:say! :sent
   :closed}."
  [hubs answer]
  (let [opts   {:authenticate (ws/authenticator entries) :hubs hubs :hello-timeout-ms 0}
        sent   (atom [])
        closed (atom nil)
        link   (promise)
        say!   (fn [text] (ws/on-text! opts @link text))
        send!  (fn [text]
                 (swap! sent conj text)
                 (when (and answer (= codec/json (codec/codec-of text)))
                   (let [f (json/read-data text)]
                     (when (= "request" (get f "ws/type"))
                       (future (say! (json/write {"ws/type" "response" "id" (get f "id")
                                                  "answer" (answer (get f "request"))})))))))]
    (deliver link (ws/open-link opts {:send! send! :close! (fn [code reason] (reset! closed [code reason]))}))
    {:say! say! :sent sent :closed closed}))

(defn- hello [& {:as more}]
  (json/write (merge {"ws/type" "hello" "token" "aut_kit" "runtime/id" "r1" "runtime/kind" "js"} more)))

(defn- channel! [hubs]
  (ws/channel {:target/kind :ws :target/id "kit" :timeout-ms 3000} hubs))

(deftest a-frame-shows-its-codec
  (doseq [[text expected] [["{\"ws/type\":\"hello\"}" codec/json] ["  {\n \"a\": 1}" codec/json]
                           ["{:ws/type :hello}" codec/edn] ["{}" codec/edn] ["" codec/edn] ["[1]" codec/edn]
                           ["#=(+ 1 1)" codec/edn]]]
    (is (identical? expected (codec/codec-of text)) (pr-str text))))

(deftest a-json-runtime-is-welcomed-and-asked-in-json
  (let [hubs (atom {})
        ch   (channel! hubs)
        p    (peer! hubs (kit-answer))]
    ((:say! p) (hello))
    (is (= {"ws/type" "welcome" "target" "kit" "runtime/id" "r1" "protocol" 1} (json/read-data (first @(:sent p)))))
    (is (= [{:runtime/id "r1" :runtime/kind :js :runtime/label "websocket runtime"}] (:ok (port/-runtimes ch))))
    (is (= {:ok {:actor "ada"}} (port/-send ch {:op :call :tool "kit_whoami" :actor "ada" :scopes #{:read}} "r1")))
    (is (= {"op" "call" "tool" "kit_whoami" "actor" "ada" "scopes" ["read"]}
           (get (json/read-data (last @(:sent p))) "request"))
        "the request is an object of the frame, not text inside it")))

(deftest a-json-runtime-passes-the-whole-suite
  (let [hubs (atom {})
        ch   (channel! hubs)]
    ((:say! (peer! hubs (kit-answer))) (hello))
    (let [report (conformance/run-suite (conformance/channel-send ch nil))]
      (is (every? #{:passed} (map :status report)) (str/join "\n" (report/lines report))))))

(deftest an-edn-runtime-still-hears-edn
  (let [hubs (atom {})
        _    (channel! hubs)
        p    (peer! hubs identity)]
    ((:say! p) (pr-str {:ws/type :hello :token "aut_kit" :runtime/id "r1"}))
    (is (= {:ws/type :welcome :target "kit" :runtime/id "r1"} (wire/read-edn (first @(:sent p))))
        "exactly the frame it always got")))

(deftest a-refusal-is-written-in-the-codec-it-answers
  (doseq [[text type code] [[(hello "token" "aut_wrong") "auth/unauthorized" 4401]
                            [(hello "token" 7) "auth/unauthorized" 4401]
                            [(hello "token" {"a" 1}) "auth/unauthorized" 4401]
                            [(hello "protocol" 2) "ws/unsupported-protocol" 4406]
                            [(str "{\"a\":" (apply str (repeat 1000000 "["))) "ws/bad-frame" 4400]
                            [(str (hello) (hello)) "ws/bad-frame" 4400]
                            [(hello "protocol" "1") "ws/unsupported-protocol" 4406]
                            ["{\"ws/type\":\"response\",\"id\":1}" "ws/bad-frame" 4400]
                            ["{\"ws/type\":" "ws/bad-frame" 4400]
                            ["{\"hello\":1}" "ws/bad-frame" 4400]]]
    (testing (subs text 0 (min 200 (count text)))
      (let [hubs (atom {})
            _    (channel! hubs)
            p    (peer! hubs identity)]
        ((:say! p) text)
        (is (= code (first @(:closed p))))
        (is (= ["refused" type] ((juxt #(get % "ws/type") #(get-in % ["error" "type"]))
                                 (json/read-data (first @(:sent p))))))))))

(deftest a-runtime-may-name-the-protocol-this-bridge-speaks
  (doseq [named [1 1.0]]
    (let [hubs (atom {})
          ch   (channel! hubs)]
      ((:say! (peer! hubs identity)) (hello "protocol" named))
      (is (= 1 (count (:ok (port/-runtimes ch)))) (str named " is one, however it is written")))))

(deftest a-hostile-edn-frame-is-refused-too
  (let [hubs (atom {})
        _    (channel! hubs)
        p    (peer! hubs identity)]
    ((:say! p) (apply str "{:a " (repeat 1000000 "[")))
    (is (= 4400 (first @(:closed p))))))

(deftest an-answer-that-is-none-is-refused-at-once
  (let [hubs (atom {})
        ch   (channel! hubs)]
    ((:say! (peer! hubs (constantly {"result" 1}))) (hello))
    (is (= :channel/bad-answer (get-in (port/-send ch {:op :ping} nil) [:error :type])))))

(defn- asked!
  "Ping runtime \"r1\" of `ch`, whose far end is `p`: [request-id future-answer]
   once the request is on its way."
  [ch p]
  (let [before (count @(:sent p))
        answer (future (port/-send ch {:op :ping} "r1"))]
    (while (= before (count @(:sent p))) (Thread/sleep 5))
    [(get (json/read-data (last @(:sent p))) "id") answer]))

(defn- arrays
  "JSON text of `n` arrays inside each other."
  [n]
  (str (str/join (repeat n "[")) (str/join (repeat n "]"))))

(deftest an-answer-nested-too-deep-costs-only-its-own-call
  (doseq [n      [127 3000 200000]
          text-of [(fn [id] (str "{\"ws/type\":\"response\",\"id\":" id ",\"answer\":{\"ok\":" (arrays n) "}}"))
                   (fn [id] (str "{\"answer\":{\"]" (str/join (repeat 100000 "\\\"")) "\":" (arrays n)
                                 "},\"id\":" id ",\"ws/type\":\"response\"}"))]]
    (testing (str n " arrays")
      (let [hubs (atom {})
            ch   (channel! hubs)
            p    (peer! hubs nil)]
        ((:say! p) (hello))
        (let [[adas-id adas] (asked! ch p)
              [eves-id eves] (asked! ch p)]
          ((:say! p) (text-of eves-id))
          (is (= :channel/bad-answer (get-in (deref eves 2000 nil) [:error :type])))
          (is (nil? @(:closed p)) "the connection stays")
          ((:say! p) (json/write {"ws/type" "response" "id" adas-id "answer" {"ok" 1}}))
          (is (= {:ok 1} (deref adas 2000 nil)) "and so does every other request on it"))))))

(deftest a-deep-frame-that-names-no-request-is-refused
  (doseq [text [(str "{\"ws/type\":\"response\",\"answer\":" (arrays 3000) "}")
                (str "{\"ws/type\":\"response\",\"id\":" (arrays 3000) "}")
                (str "{\"ws/type\":\"ping\",\"id\":1,\"x\":" (arrays 3000) "}")
                (str "{\"ws/type\":\"response\",\"id\":1,\"answer\":" (arrays 3000))
                (arrays 3000)]]
    (let [hubs (atom {})
          _    (channel! hubs)
          p    (peer! hubs nil)]
      ((:say! p) (hello))
      ((:say! p) text)
      (is (= 4400 (first @(:closed p))) (subs text 0 40)))))
