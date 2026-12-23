(ns autonomous.conformance-test
  "The conformance runner: its patterns, the reference runtime judged by it,
   and mutants of that runtime it must not call conformant."
  (:require [autonomous.conformance :as conformance]
            [autonomous.conformance.cli :as cli]
            [autonomous.conformance.http :as conformance-http]
            [autonomous.conformance.kit :as kit]
            [autonomous.domain.answer :as answer]
            [autonomous.ring.protocol :as endpoint]
            [autonomous.runtime.registry :as registry]
            [autonomous.runtime.rpc :as rpc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- reference
  "A `send` to a fresh reference runtime holding the kit."
  []
  (let [instance (registry/instance)]
    (registry/with-instance instance kit/register!)
    (fn [request] (registry/with-instance instance #(rpc/rpc-json request)))))

(defn- matches? [p v] (nil? (conformance/problem {"id" "p1"} p v)))

(deftest patterns
  (doseq [[p v holds?]
          [[{"a" 1} {"a" 1 "b" 2} true]
           [{"a" 1} {"b" 1} false]
           [{"a" nil} {} false]
           [{} {} true]
           [{} [] false]
           [[1 2] [1 2] true]
           [[1] [1 2] false]
           [1 1.0 true]
           [1 true false]
           ["1" 1 false]
           [{"$type" "integer"} 2.0 true]
           [{"$type" "integer"} 2.5 false]
           [{"$type" "string"} nil false]
           [{"$type" "any"} nil true]
           [{"a" {"$type" "any"}} {} false]
           [{"$or" [1 {"a" 1}]} {"a" 1} true]
           [{"$or" [1 2]} 3 false]
           [{"$has" [{"n" 1}]} [{"n" 2} {"n" 1 "m" 0}] true]
           [{"$has" [{"n" 1} {"n" 3}]} [{"n" 1}] false]
           [{"$has" []} {"n" 1} false]
           [{"$lacks" [{"n" 1}]} [{"n" 2}] true]
           [{"$lacks" [{"n" 1}]} [{"n" 1}] false]
           [{"$lacks" [{"n" 1}]} nil false]
           [{"$get" "id"} "p1" true]
           [{"$get" "id"} "p2" false]]]
    (is (= holds? (matches? p v)) (pr-str p v))))

(deftest a-mismatch-says-where
  (is (= {:path ["ok" "n" 1] :expected 2 :actual 3}
         (conformance/problem {} {"ok" {"n" [1 2]}} {"ok" {"n" [1 3]}}))))

(deftest every-case-belongs-to-a-level-and-has-an-id-of-its-own
  (let [{:strs [levels cases]} (conformance/load-json "conformance.json")
        known (set (map #(get % "level") levels))]
    (is (= "core" (get (first levels) "level")))
    (is (every? known (map #(get % "level") cases)))
    (is (apply distinct? (map #(get % "id") cases)))
    (is (every? #(seq (get % "steps")) cases))
    (testing "and calls only what the kit declares"
      (let [declared (into #{"kit_nope"} (map #(get % "name")) (get (conformance/load-json "kit.json") "tools"))]
        (is (every? declared (keep #(get-in % ["request" "tool"]) (mapcat #(get % "steps") cases))))))))

(deftest the-reference-runtime-is-conformant
  (let [report (conformance/run-suite (reference))]
    (is (= {"core" :passed "resources" :passed "async" :passed "journal" :passed "lease" :passed}
           (into {} (map (juxt :level :status)) report))
        (str/join "\n" (conformance/report-lines report)))
    (is (conformance/conformant? report))))

(deftest the-clojure-kit-declares-what-kit-json-describes
  (let [listed   (fn [rows] (into {} (map (fn [t] [(get t "name") (select-keys t ["description" "input-schema" "scopes"])])) rows))
        manifest (get ((reference) {"op" "manifest" "scopes" ["admin"]}) "ok")]
    (is (= (listed (get (conformance/load-json "kit.json") "tools"))
           (listed (get manifest "tools"))))))

(defn- unsupported [op] {"error" {"type" "unknown-op" "message" (str "unknown op " op)}})

(deftest an-optional-level-may-be-missing-and-core-may-not
  (let [send   (reference)
        core   (fn [request] (if (#{"ping" "manifest" "call"} (get request "op")) (send request) (unsupported (get request "op"))))
        status (fn [report] (into {} (map (juxt :level :status)) report))]
    (testing "a runtime of declared tools alone"
      (let [report (conformance/run-suite core)]
        (is (= {"core" :passed "resources" :unsupported "async" :unsupported "journal" :unsupported "lease" :unsupported}
               (status report)))
        (is (conformance/conformant? report))))
    (testing "a level asked for by name must be there"
      (let [report (conformance/run-suite core {:levels #{"lease"}})]
        (is (= {"lease" :failed} (status report)))
        (is (not (conformance/conformant? report)))))
    (testing "nothing shown is not conformance"
      (is (not (conformance/conformant? [])))
      (is (not (conformance/conformant? (conformance/run-suite core {:levels #{"no-such-level"}}))))
      (is (not (conformance/conformant? (conformance/run-suite core {:suite {"levels" [{"level" "core"}] "cases" []}}))))
      (is (not (conformance/conformant? (conformance/run-suite unsupported)))))))

(def ^:private mutants
  "What a careless runtime gets wrong: [what (fn [send request] answer)]."
  [["ignores scopes"
    (fn [send r] (send (assoc r "scopes" ["admin"])))]
   ["grants everything when no scopes are named"
    (fn [send r] (send (update r "scopes" #(or % ["admin"]))))]
   ["forgets the actor"
    (fn [send r] (send (dissoc r "actor")))]
   ["lists tools the caller may not use"
    (fn [send r] (send (cond-> r (= "manifest" (get r "op")) (assoc "scopes" ["admin"]))))]
   ["answers a failure as a result"
    (fn [send r] (let [a (send r)] (if (get a "error") {"ok" nil} a)))]
   ["answers one error type for all"
    (fn [send r] (let [a (send r)] (cond-> a (get a "error") (assoc-in ["error" "type"] "error"))))]
   ["drops the data of a refusal"
    (fn [send r] (update (send r) "error" #(some-> % (dissoc "data"))))]
   ["leaves the value of a resource bare"
    (fn [send r] (let [a (send r)] (if (= "read" (get r "op")) (update a "ok" #(get % "value")) a)))]
   ["does not stop at a lease"
    (fn [send r] (let [a (send r)]
                   (when (= "lease" (get r "op")) (send (assoc r "op" "release")))
                   a))]
   ["lets anyone collect"
    (fn [send r] (if (= "poll" (get r "op")) (send (assoc r "actor" "ada")) (send r)))]
   ["knows every op"
    (fn [send r] (let [a (send r)] (if (= "unknown-op" (get-in a ["error" "type"])) {"ok" nil} a)))]])

(deftest a-careless-runtime-is-not-conformant
  (doseq [[what mutate] mutants]
    (let [send (reference)]
      (is (not (conformance/conformant? (conformance/run-suite #(mutate send %)))) what))))

(deftest a-failure-is-reported-with-what-was-sent-and-found
  (let [send   (reference)
        report (conformance/run-suite (fn [r] (if (= "ping" (get r "op")) {"ok" {"pong" true "protocol" 2}} (send r)))
                                      {:levels #{"core"}})
        text   (str/join "\n" (conformance/report-lines report))]
    (is (str/includes? text "FAILED  core/ping"))
    (is (str/includes? text "at [\"ok\",\"protocol\"] expected 1, found 2"))
    (is (str/ends-with? text "NOT conformant"))))

;; -----------------------------------------------------------------------------
;; The HTTP binding

(def ^:private endpoint-target
  {:target/kind :protocol :target/id "kit" :url "http://127.0.0.1:1/autonomous" :token-env "KIT"})

(defn- through
  "An `exchange!` that hands HTTP requests to Ring handler `handle`."
  [handle]
  (fn [{:keys [method headers body]}]
    (answer/ok (update (handle {:request-method (keyword (str/lower-case method)) :uri "/autonomous"
                                :remote-addr "127.0.0.1" :headers headers :body body})
                       :body str))))

(defn- judged [handle auth]
  (conformance-http/run-http (through handle) endpoint-target auth (conformance/load-json "conformance.json")))

(def ^:private bearer {"authorization" "Bearer s3cret"})

(deftest the-ring-endpoint-is-conformant
  (let [row (judged (endpoint/handler {:token "s3cret"}) bearer)]
    (is (= :passed (:status row)) (str/join "\n" (conformance/report-lines [row])))
    (is (= 7 (count (:cases row)))))
  (testing "one that serves its own host alone has no token to check"
    (let [row (judged (endpoint/handler {}) {})]
      (is (= :passed (:status row)) (str/join "\n" (conformance/report-lines [row])))
      (is (= 5 (count (:cases row)))))))

(deftest a-careless-endpoint-is-not
  (let [endpoint (endpoint/handler {:token "s3cret"})
        good     {"authorization" "Bearer s3cret" "content-type" "application/json"}]
    (doseq [[id careless]
            [["http/post-only" #(endpoint (assoc % :request-method :post :body "{\"op\":\"ping\"}"))]
             ["http/no-browser" #(endpoint (update % :headers dissoc "origin"))]
             ["http/json-only" #(endpoint (update % :headers assoc "content-type" "application/json"))]
             ["http/token-required" #(endpoint (update % :headers (partial merge good)))]
             ["http/token-checked" #(endpoint (update % :headers merge (select-keys good ["authorization"])))]
             ["http/not-json" #(let [r (endpoint %)] (cond-> r (= 400 (:status r)) (assoc :status 200)))]
             ["http/refusals-are-200" #(let [r (endpoint %)] (cond-> r (= 200 (:status r)) (assoc :status 404)))]
             ["http/not-json" #(let [r (endpoint %)] (cond-> r (= 400 (:status r)) (assoc :body "<html>")))]]]
      (let [row (judged careless bearer)]
        (is (= :failed (:status row)) id)
        (is (some #{id} (map :id (remove (comp #{:passed} :status) (:cases row)))) id)
        (testing "and the report does not print the token"
          (is (not (str/includes? (str/join (conformance/report-lines [row])) "s3cret"))))))))

(deftest the-command-separates-its-options-from-the-targets
  (is (= [{:level "core,lease" :wait-ms "10"} ["--url" "http://x" "--token-env" "T"]]
         (cli/split-args ["--level" "core,lease" "--url" "http://x" "--wait-ms" "10" "--token-env" "T"])))
  (testing "a target it cannot make is exit code 2, not a verdict"
    (doseq [args [["--nope"] ["--url" "http://user:pw@x/"] ["--ws" "0" "--token-env" "AUTONOMOUS_TEST_UNSET_VARIABLE"]]]
      (let [err (java.io.StringWriter.)]
        (is (= 2 (binding [*err* err] (cli/run args))) (pr-str args))
        (is (str/includes? (str err) "autonomous conformance:"))
        (is (not (str/includes? (str err) "pw@")) "no secret is printed")))))
