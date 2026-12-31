(ns autonomous.bridge.ws-strata-test
  "The pure strata under the websocket bridge: a frame as text (ws.codec),
   who may join (ws.hello), which connection answers (ws.hub) and how a link
   ends. Private helpers are reached through their vars; nothing here opens
   a socket."
  (:require [autonomous.bridge.auth :as auth]
            [autonomous.bridge.port :as port]
            [autonomous.bridge.ws :as ws]
            [autonomous.bridge.ws.codec :as codec]
            [autonomous.bridge.ws.hello :as hello]
            [autonomous.bridge.ws.hub :as hub]
            [autonomous.domain.wire :as wire]
            [autonomous.mcp.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private runtime-grant @#'hello/runtime-grant)
(def ^:private runtime-of @#'hello/runtime-of)
(def ^:private ordered @#'hub/ordered)
(def ^:private conn-named @#'hub/conn-named)
(def ^:private request-frame @#'hub/request-frame)
(def ^:private settled-answer @#'hub/settled-answer)
(def ^:private welcome-frame @#'ws/welcome-frame)
(def ^:private welcome-conn @#'ws/welcome-conn)

(defn- refusal [a] (get-in a [:error :type]))

;; -----------------------------------------------------------------------------
;; Hello

(deftest runtime-grant-needs-the-runtime-scope-itself
  (is (= {:actor "todo" :scopes [:runtime]}
         (:ok (runtime-grant {:actor "todo" :scopes [:runtime]}))))
  (testing ":admin does not stand in for :runtime"
    (is (= :auth/unauthorized
           (refusal (runtime-grant {:actor "todo" :scopes [:admin :read :write]})))))
  (is (= :auth/unauthorized (refusal (runtime-grant {:actor "todo"})))))

(deftest runtime-of-normalizes-the-proposed-row
  (is (= {:runtime/id "tab-1" :runtime/kind :browser :runtime/label "tab"}
         (runtime-of {:runtime/id "tab-1" :runtime/kind :browser :runtime/label "tab"}
                     (constantly "fresh"))))
  (testing "an invalid or absent id takes the fresh one"
    (is (= "fresh" (:runtime/id (runtime-of {:runtime/id "bad id!"} (constantly "fresh")))))
    (is (= "fresh" (:runtime/id (runtime-of {} (constantly "fresh"))))))
  (testing "a non-keyword kind is :unknown, a missing label is the default"
    (let [row (runtime-of {:runtime/kind "browser"} (constantly "fresh"))]
      (is (= :unknown (:runtime/kind row)))
      (is (= "websocket runtime" (:runtime/label row)))))
  (testing "a label is cut at 120 characters"
    (is (= 120 (count (:runtime/label (runtime-of {:runtime/label (apply str (repeat 300 "x"))}
                                                  (constantly "fresh"))))))))

;; -----------------------------------------------------------------------------
;; Hub

(deftest ordered-and-conn-named-pick-by-age-then-id
  (let [conns {"b" {:runtime/id "b" :since 2} "a" {:runtime/id "a" :since 2}
               "z" {:runtime/id "z" :since 1}}
        rows  (ordered conns)]
    (is (= ["z" "a" "b"] (map :runtime/id rows)))
    (is (= {:runtime/id "b" :since 2} (:ok (conn-named rows "b"))))
    (is (= {:runtime/id "7" :since 1}
           (:ok (conn-named (ordered {"7" {:runtime/id "7" :since 1}}) 7)))
        "an integer id addresses the runtime of that name")
    (let [a (conn-named rows "nope")]
      (is (= :channel/unknown-runtime (refusal a)))
      (is (= ["z" "a" "b"] (get-in a [:error :data :known]))))))

(deftest request-and-welcome-frames-name-what-they-carry
  (is (= {:ws/type :request :id 7 :request "{:op :ping}"} (request-frame codec/edn 7 {:op :ping})))
  (is (= {:ws/type :request :id 7 :request {:op :ping}} (request-frame codec/json 7 {:op :ping})))
  (let [rt {:runtime/id "tab-1"}]
    (is (= {:ws/type :welcome :target "todo" :runtime/id "tab-1"} (welcome-frame codec/edn "todo" rt)))
    (is (= {:ws/type :welcome :target "todo" :runtime/id "tab-1" :protocol 1}
           (welcome-frame codec/json "todo" rt)))))

(deftest welcome-conn-merges-the-grant-with-the-link
  (let [link (atom {})
        io   {:send! identity :close! identity :codec codec/edn}
        conn (welcome-conn {:runtime/id "r" :runtime/kind :node} link io 42)]
    (is (= {:runtime/id "r" :runtime/kind :node :since 42 :link link
            :send! identity :close! identity :codec codec/edn}
           conn))))

(deftest settled-answer-turns-a-silent-promise-into-a-timeout-refusal
  (let [conn {:runtime/id "r"}]
    (is (= {:ok :pong} (settled-answer {:ok :pong} conn 200)))
    (is (= {:pending "p"} (settled-answer {:pending "p"} conn 200)) "a pending passes through")
    (let [a (settled-answer ::hub/timeout conn 200)]
      (is (= :channel/timeout (refusal a)))
      (is (= "runtime r did not answer within 200 ms" (get-in a [:error :message]))))))

;; -----------------------------------------------------------------------------
;; Codec

(deftest an-edn-answer-travels-as-text-and-everything-else-is-refused
  (is (= {:ok 1} (codec/-answer codec/edn :call "{:ok 1}")))
  (doseq [carried ["(+ 1 2)" "{:ok 1 :error 2}" 42 nil "{:ok"]]
    (is (= :channel/bad-answer (refusal (codec/-answer codec/edn :call carried))) (pr-str carried))))

(deftest a-json-answer-travels-as-data-and-is-read-by-the-op-it-answers
  (is (= {:ok {:entries [{:kind :autonomous/call}]}}
         (codec/-answer codec/json :journal {"ok" {"entries" [{"kind" "autonomous/call"}]}})))
  (is (= {:ok {:entries [{:kind "autonomous/call"}]}}
         (codec/-answer codec/json :call {"ok" {"entries" [{"kind" "autonomous/call"}]}})))
  (is (= :channel/bad-answer (refusal (codec/-answer codec/json :call "{\"ok\":1}")))))

(defn- brackets
  "Text of `n` arrays inside each other between `before` and `after`."
  [before n after]
  (str before (str/join (repeat n "[")) (str/join (repeat n "]")) after))

(defn- depth
  "How many arrays `x` is, inside each other."
  [x]
  (count (take-while vector? (iterate first x))))

(deftest a-frame-is-one-map-that-names-its-type
  (is (= {:ok {:ws/type :hello}} (codec/read-frame "{:ws/type :hello}")))
  (is (= {:ok {:ws/type :hello}} (codec/read-frame "{\"ws/type\":\"hello\"}")))
  (doseq [text ["{:a" "nil" "{:ws/type \"hello\"}" 42 nil (str/join (repeat 300000 " "))
                "{\"ws/type\":" "{\"ws/type\":\"hello\"}{}" "{\"a\":1}"]]
    (is (= :ws/bad-frame (refusal (codec/read-frame text))) (pr-str (take 40 (str text))))))

(deftest a-frame-nests-only-as-deep-as-the-bridge-walks
  (let [deepest (dec wire/max-depth)]
    (testing "at the limit it is read, and what was read can be walked"
      (doseq [text [(brackets "{:ws/type :hello :x " deepest "}")
                    (brackets "{\"ws/type\":\"hello\",\"x\":" deepest "}")]]
        (is (= deepest (depth (:x (:ok (codec/read-frame text)))))))
      (is (string? (json/write (codec/-answer codec/json :call
                                              (:ok (json/read-one (brackets "{\"ok\":" deepest "}"))))))))
    (testing "one level more is refused, and so is any number"
      (doseq [n [(inc deepest) 3000 200000]
              text [(brackets "{:ws/type :hello :x " n "}") (brackets "{\"ws/type\":\"hello\",\"x\":" n "}")]]
        (is (= :ws/bad-frame (refusal (codec/read-frame text))) (str n)))
      (is (= :channel/bad-answer
             (refusal (codec/-answer codec/edn :call (brackets "{:ok " (inc deepest) "}"))))))))

(deftest a-frame-is-measured-in-bytes
  (let [frame (fn [s] (str "{\"ws/type\":\"hello\",\"x\":\"" s "\"}"))
        room  (- codec/max-frame-bytes (count (frame "")))
        euros (quot room 3)]
    (is (= {:ws/type :hello} (select-keys (:ok (codec/read-frame (frame (str/join (repeat euros "€"))))) [:ws/type])))
    (is (= :ws/bad-frame (refusal (codec/read-frame (frame (str/join (repeat (inc euros) "€"))))))
        "too long, though in characters it is a third of the limit")))

;; -----------------------------------------------------------------------------
;; Links

(def ^:private entries [(auth/token-entry "aut_rt" "app" [:runtime])])

(defn- joined!
  "A link on `hubs` that said hello as runtime \"r\": {:link :opts :sent
   :closed}."
  [hubs]
  (let [opts   {:authenticate (ws/authenticator entries) :hubs hubs :hello-timeout-ms 0}
        sent   (atom [])
        closed (atom [])
        link   (ws/open-link opts {:send!  #(swap! sent conj (wire/read-edn %))
                                   :close! (fn [code _reason] (swap! closed conj code))})]
    (ws/on-text! opts link (pr-str {:ws/type :hello :token "aut_rt" :runtime/id "r"}))
    {:link link :opts opts :sent sent :closed closed}))

(deftest a-runtime-that-sends-a-bad-frame-leaves-the-directory
  (let [hubs (atom {})
        ch   (ws/channel {:target/kind :ws :target/id "app" :timeout-ms 5000} hubs)
        {:keys [link opts closed]} (joined! hubs)
        asked (future (port/-send ch {:op :ping} "r"))]
    (is (= ["r"] (map :runtime/id (:ok (port/-runtimes ch)))))
    (while (empty? @(:pending (get @hubs "app"))) (Thread/sleep 5))
    (ws/on-text! opts link "not a frame")
    (is (= [4400] @closed))
    (is (= [] (:ok (port/-runtimes ch))) "it is gone at once")
    (is (= :channel/runtime-left (refusal (deref asked 2000 nil))) "and what it owed is refused")
    (testing "nothing it says afterwards is heard, and its socket may close twice"
      (ws/on-text! opts link (pr-str {:ws/type :hello :token "aut_rt" :runtime/id "r"}))
      (ws/on-close! link)
      (is (= [] (:ok (port/-runtimes ch))))
      (is (= [4400] @closed)))))

(deftest a-request-longer-than-a-frame-is-refused-before-it-is-sent
  (doseq [[kind hello] {:edn  (pr-str {:ws/type :hello :token "aut_rt" :runtime/id "r"})
                        :json "{\"ws/type\":\"hello\",\"token\":\"aut_rt\",\"runtime/id\":\"r\"}"}]
    (testing (name kind)
      (let [hubs   (atom {})
            ch     (ws/channel {:target/kind :ws :target/id "app" :timeout-ms 5000} hubs)
            opts   {:authenticate (ws/authenticator entries) :hubs hubs :hello-timeout-ms 0}
            sent   (atom [])
            closed (atom [])
            link   (ws/open-link opts {:send!  #(swap! sent conj %)
                                       :close! (fn [code _reason] (swap! closed conj code))})
            ask    (fn [text] (port/-send ch {:op :call :tool "t" :args {:text text}} "r"))]
        (ws/on-text! opts link hello)
        (let [other (future (port/-send ch {:op :ping} "r"))
              _     (while (< (count @sent) 2) (Thread/sleep 5))
              a     (deref (future (ask (str/join (repeat (quot codec/max-frame-bytes 2) "é")))) 4000 nil)]
          (is (= :bad-request (refusal a)))
          (is (str/includes? (str (get-in a [:error :message])) "a frame may hold"))
          (is (= 2 (count @sent)) "the runtime hears nothing of it")
          (is (= [] @closed))
          (is (not (realized? other)) "a request on its way still waits for its answer")
          (ws/on-text! opts link (case kind
                                   :edn  (pr-str {:ws/type :response :id 1 :answer "{:ok :pong}"})
                                   :json "{\"ws/type\":\"response\",\"id\":1,\"answer\":{\"ok\":\"pong\"}}"))
          (is (contains? #{{:ok :pong} {:ok "pong"}} (deref other 2000 nil)) "and gets it")
          (is (= ["r"] (map :runtime/id (:ok (port/-runtimes ch))))))))))

(deftest a-request-as-long-as-a-frame-is-sent
  (let [sent    (atom [])
        text-of (fn [s] (codec/-write codec/json (request-frame codec/json 1 {:op :call :args {:text s}})))
        room    (- codec/max-frame-bytes (count (text-of "")))
        ask     (fn [n] (@#'hub/ask! {:send! #(swap! sent conj (count %)) :codec codec/json :runtime/id "r"} 1
                                     {:op :call :args {:text (str/join (repeat n "x"))}}
                                     (deliver (promise) {:ok 1}) 100))]
    (is (= {:ok 1} (ask room)))
    (is (= :bad-request (refusal (ask (inc room)))))
    (is (= [codec/max-frame-bytes] @sent))))

(deftest a-second-hello-changes-nothing
  (let [hubs (atom {})
        ch   (ws/channel {:target/kind :ws :target/id "app"} hubs)
        {:keys [link opts sent closed]} (joined! hubs)]
    (ws/on-text! opts link (pr-str {:ws/type :hello :token "aut_rt" :runtime/id "other"}))
    (is (= ["r"] (map :runtime/id (:ok (port/-runtimes ch)))))
    (is (= 1 (count @sent)))
    (is (= [] @closed))))
