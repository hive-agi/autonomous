(ns autonomous.conformance-test
  "The conformance runner: its patterns, the reference runtime judged by it,
   and mutants of that runtime it must not call conformant."
  (:require [autonomous.conformance :as conformance]
            [autonomous.conformance.cli :as cli]
            [autonomous.conformance.http :as conformance-http]
            [autonomous.conformance.kit :as kit]
            [autonomous.conformance.pattern :as pattern]
            [autonomous.conformance.report :as report]
            [autonomous.domain.answer :as answer]
            [autonomous.ring.protocol :as endpoint]
            [autonomous.runtime.registry :as registry]
            [autonomous.runtime.rpc :as rpc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]))

(defn- reference
  "A `send` to a fresh reference runtime holding the kit."
  []
  (let [instance (registry/instance)]
    (registry/with-instance instance kit/register!)
    (fn [request] (registry/with-instance instance #(rpc/rpc-json request)))))

(defn- matches? [p v] (nil? (pattern/problem {"id" "p1" "then" 1000} p v)))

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
           [{"$type" "tool-name"} "kit_echo" true]
           [{"$type" "tool-name"} "kit.echo" false]
           [{"$all" [{"a" 1} {"b" {"$type" "any"}}]} {"a" 1 "b" 2} true]
           [{"$all" [{"a" 1} {"b" {"$type" "any"}}]} {"a" 1} false]
           [{"$all" []} 1 true]
           [{"$each" {"n" {"$type" "integer"}}} [{"n" 1} {"n" 2}] true]
           [{"$each" {"n" {"$type" "integer"}}} [{"n" 1} {"n" "2"}] false]
           [{"$each" {}} [] true]
           [{"$each" {}} {} false]
           [{"$distinct" "n"} [{"n" 1} {"n" 2}] true]
           [{"$distinct" "n"} [{"n" 1} {"n" 1}] false]
           [{"$distinct" "n"} [{"n" 1} {}] false]
           [{"$distinct" "n"} [] true]
           [{"$distinct" "n"} ["kit_echo" "kit_add"] false]
           [{"$distinct" "n"} [["n"] nil 1] false]
           [{"$nowhere" "x"} {"a" ["b" {"c" nil}] "n" 1} true]
           [{"$nowhere" "x"} {"a" [{"c" "axb"}]} false]
           [{"$nowhere" "x"} {"a" [{"ax" 1}]} false]
           [{"$nowhere" "\n"} "a\nb" false]
           [{"$without" {"$type" "array"}} {"a" {"b" "c"}} true]
           [{"$without" {"$type" "array"}} {"a" {"b" []}} false]
           [{"$without" {"$type" "array"}} [] false]
           [{"$without" {"n" 1}} [{"m" {"n" 1 "o" 2}}] false]
           [{"$near" [100 5]} 105 true]
           [{"$near" [100 5]} 95.0 true]
           [{"$near" [100 5]} 106 false]
           [{"$near" [100 5]} 94 false]
           [{"$near" [100 5]} "100" false]
           [{"$near" [{"$get" "then"} 5]} 1003 true]
           [{"$near" [{"$get" "then"} 5]} 1 false]
           [{"$near" [{"$get" "nobody-bound-it"} 5]} 0 false]
           [{"$ascending" "n"} [{"n" 1} {"n" 4 "m" 0} {"n" 5}] true]
           [{"$ascending" "n"} [{"n" 1} {"n" 1}] false]
           [{"$ascending" "n"} [{"n" 2} {"n" 1}] false]
           [{"$ascending" "n"} [{"n" 1} {}] false]
           [{"$ascending" "n"} [1 2] false]
           [{"$ascending" "n"} [] true]
           [{"$ascending" "n"} {} false]
           [{"$count" [1 2]} [1] true]
           [{"$count" [1 2]} [1 2] true]
           [{"$count" [1 2]} [] false]
           [{"$count" [1 2]} [1 2 3] false]
           [{"$count" [0 2]} {} false]
           [{"$unlike" "[.]js:[0-9]"} {"a" ["kit.js" {"b" 1}]} true]
           [{"$unlike" "[.]js:[0-9]"} {"a" ["at kit.js:1"]} false]
           [{"$unlike" "[.]js:[0-9]"} {"kit.js:1" nil} false]
           [{"$get" "id"} "p1" true]
           [{"$get" "id"} "p2" false]]]
    (is (= holds? (matches? p v)) (pr-str p v))))

(deftest a-case-this-runner-cannot-judge-is-told-from-a-runtime-that-fails
  (is (= [] (pattern/unknown (conformance/load-json "conformance.json"))))
  (is (= [{"$tpye" "string"} {"$type" "strnig"}]
         (pattern/unknown {"cases" [{"expect" {"ok" {"$tpye" "string"}}}
                                    {"expect" {"$all" [{"$type" "strnig"} {"$type" "string"}]}}]})))
  (let [err (java.io.StringWriter.)]
    (with-redefs [conformance/load-json (constantly {"levels" [] "cases" [{"expect" {"$tpye" "string"}}]})]
      (is (= 2 (binding [*err* err] (cli/run ["--url" "http://127.0.0.1:1/autonomous"])))))
    (is (str/includes? (str err) "$tpye"))))

(deftest a-mismatch-says-where
  (is (= {:path ["ok" "n" 1] :expected 2 :actual 3}
         (pattern/problem {} {"ok" {"n" [1 2]}} {"ok" {"n" [1 3]}})))
  (testing "inside an operator too"
    (is (= {:path ["n" 1 "a"] :expected 1 :actual 2}
           (pattern/problem {} {"n" {"$all" [{"$each" {"a" 1}}]}} {"n" [{"a" 1} {"a" 2}]})))))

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
        (str/join "\n" (report/lines report)))
    (is (report/conformant? report))))

(deftest the-clojure-kit-declares-what-kit-json-describes
  (let [listed   (fn [k rows] (into {} (map (fn [t] [(get t k) (select-keys t ["description" "input-schema" "scopes" "name" "mime"])])) rows))
        kit      (conformance/load-json "kit.json")
        manifest (get ((reference) {"op" "manifest" "scopes" ["admin"]}) "ok")
        hints    (fn [rows] (into {} (map (juxt #(get % "name") #(get-in % ["annotations" "readOnlyHint"]))) rows))]
    (is (= (listed "name" (get kit "tools")) (listed "name" (get manifest "tools"))))
    (is (= (hints (get kit "tools")) (hints (get manifest "tools"))))
    (is (= (listed "uri" (map #(dissoc % "scopes") (get kit "resources")))
           (listed "uri" (map #(dissoc % "scopes") (get manifest "resources")))))))

(defn- unsupported [op] {"error" {"type" "unknown-op" "message" (str "unknown op " op)}})

(deftest an-optional-level-may-be-missing-and-core-may-not
  (let [send   (reference)
        core   (fn [request] (if (#{"ping" "manifest" "call"} (get request "op")) (send request) (unsupported (get request "op"))))
        status (fn [report] (into {} (map (juxt :level :status)) report))]
    (testing "a runtime of declared tools alone"
      (let [report (conformance/run-suite core)]
        (is (= {"core" :passed "resources" :unsupported "async" :unsupported "journal" :unsupported "lease" :unsupported}
               (status report)))
        (is (report/conformant? report))))
    (testing "a level asked for by name must be there"
      (let [report (conformance/run-suite core {:levels #{"lease"}})]
        (is (= {"lease" :failed} (status report)))
        (is (not (report/conformant? report)))))
    (testing "nothing shown is not conformance"
      (is (not (report/conformant? [])))
      (is (not (report/conformant? (conformance/run-suite core {:levels #{"no-such-level"}}))))
      (is (not (report/conformant? (conformance/run-suite core {:suite {"levels" [{"level" "core"}] "cases" []}}))))
      (is (not (report/conformant? (conformance/run-suite unsupported)))))))

(defn- holding-up
  "The mutant that refuses `op` while anyone holds the lease, and the case
   that must notice."
  [op case-id]
  [(str "holds up " op " while a lease is held")
   (let [held (atom false)]
     (fn [send r]
       (case (get r "op") "lease" (reset! held true) "release" (reset! held false) nil)
       (if (and @held (= op (get r "op"))) {"error" {"type" "leased" "message" "held"}} (send r))))
   case-id])

(defn- without-message
  "The mutant whose errors of `type` say nothing, and the case that must
   notice."
  [type case-id]
  [(str "refuses with " type " and no message")
   (fn [send r] (let [a (send r)] (cond-> a (= type (get-in a ["error" "type"])) (update "error" dissoc "message"))))
   case-id])

(defn- with-trace
  "The mutant that adds `trace` to the message of a failure, on its one line."
  [trace]
  [(str "answers a stack trace on one line:" trace)
   (fn [send r] (let [a (send r)] (cond-> a (= "tool-threw" (get-in a ["error" "type"])) (update-in ["error" "message"] str trace))))
   "core/a-failing-tool-is-a-refusal"])

(def ^:private mutants
  "What a careless runtime gets wrong: [what (fn [send request] answer)], and
   the case that must notice where that is not plain."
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
    (fn [send r] (let [a (send r)] (if (= "unknown-op" (get-in a ["error" "type"])) {"ok" nil} a)))]
   ["does not say when its manifest changed"
    (fn [send r] (cond-> (send r) (= "ping" (get r "op")) (update "ok" dissoc "version")))]
   ["lists a tool twice"
    (fn [send r] (let [a (send r)] (cond-> a (get-in a ["ok" "tools"]) (update-in ["ok" "tools"] #(conj (vec %) (first %))))))]
   ["names a tool so that no agent can call it"
    (fn [send r] (let [a (send r)] (cond-> a (get-in a ["ok" "tools"]) (update-in ["ok" "tools"] conj {"name" "kit echo" "description" "" "input-schema" {"type" "object"}}))))]
   ["refuses null for args"
    (fn [send r] (if (and (contains? r "args") (nil? (get r "args"))) {"error" {"type" "invalid-args" "message" "null"}} (send r)))]
   ["names in a refusal what the manifest hides"
    (fn [send r] (let [a (send r)]
                   (cond-> a (= "unknown-tool" (get-in a ["error" "type"])) (assoc-in ["error" "data"] {"known" ["kit_admin"]}))))]
   ["checks the arguments before the scopes"
    (fn [send r] (if (and (= "kit_set" (get r "tool")) (= {} (get r "args")))
                   (send (assoc r "scopes" ["admin"] "actor" "ada"))
                   (send r)))]
   ["runs the tool before it checks the arguments"
    (fn [send r] (let [a (send r)]
                   (when (and (= "kit_count" (get r "tool")) (get a "error")) (send (assoc r "args" {"by" 1})))
                   a))]
   ["answers a stack trace"
    (fn [send r] (let [a (send r)] (cond-> a (= "tool-threw" (get-in a ["error" "type"])) (update-in ["error" "message"] str "\n  at kit.js:1"))))]
   ["ignores the scopes of a resource"
    (fn [send r] (send (cond-> r (= "read" (get r "op")) (assoc "scopes" ["admin"]))))]
   ["journals what a call was given"
    (fn [send r] (let [a (send r)]
                   (cond-> a (= "journal" (get r "op"))
                           (update-in ["ok" "entries"] (partial mapv #(assoc % "summary" "text=kit-secret-7c1"))))))]
   ["answers the newest entries first"
    (fn [send r] (let [a (send r)] (cond-> a (get-in a ["ok" "entries"]) (update-in ["ok" "entries"] (comp vec rseq vec)))))]
   ["skips what a slow reader missed"
    (fn [send r] (if (and (= "journal" (get r "op")) (get r "since") (get r "limit"))
                   (update-in (send (dissoc r "limit")) ["ok" "entries"] #(vec (take-last (get r "limit") %)))
                   (send r)))]
   ["shows the journal to anyone"
    (fn [send r] (send (cond-> r (= "journal" (get r "op")) (assoc "scopes" ["read"]))))]
   ["does not journal the end of a call"
    (fn [send r] (let [a (send r)]
                   (cond-> a (get-in a ["ok" "entries"])
                           (update-in ["ok" "entries"] (partial filterv #(not= "autonomous/settled" (get % "kind")))))))]
   ["grants a lease for a day"
    (fn [send r] (let [a (send r)] (cond-> a (and (= "lease" (get r "op")) (get a "ok")) (update-in ["ok" "until"] + 86400000))))]
   ["lets anyone end a lease"
    (fn [send r] (send (cond-> r (= "release" (get r "op")) (assoc "actor" "ada"))))]
   ["holds up only tools that need write"
    (fn [send r] (let [a (send r)]
                   (if (and (= "leased" (get-in a ["error" "type"])) (= "kit_count" (get r "tool"))) {"ok" {"count" 1}} a)))]
   ["holds up a read-only tool with a scope of its own"
    (let [held (atom false)]
      (fn [send r]
        (case (get r "op") "lease" (reset! held true) "release" (reset! held false) nil)
        (if (and @held (= "kit_admin" (get r "tool"))) {"error" {"type" "leased" "message" "held"}} (send r))))]
   ["does not journal the lease"
    (fn [send r] (let [a (send r)]
                   (cond-> a (get-in a ["ok" "entries"])
                           (update-in ["ok" "entries"] (partial filterv #(not (#{"autonomous/lease" "autonomous/release"} (get % "kind"))))))))]
   ["refuses arguments the schema allows"
    (fn [send r] (if (= "" (get-in r ["args" "value"])) {"error" {"type" "invalid-args" "message" "empty"}} (send r)))
    "core/valid-args-are-accepted"]
   ["finds one of a tool's scopes enough"
    (fn [send r] (send (cond-> r (and (= "kit_both" (get r "tool")) (= ["kit/danger"] (get r "scopes")))
                               (assoc "scopes" ["admin"]))))
    "core/every-scope-is-needed"]
   ["takes an empty array of scopes for none named"
    (fn [send r] (send (cond-> r (= [] (get r "scopes")) (dissoc "scopes"))))
    "core/empty-scopes-are-none"]
   ["destroys a settled answer another actor asks for"
    (fn [send r]
      (when (and (= "poll" (get r "op")) (= "eve" (get r "actor"))) (send (assoc r "actor" "ada")))
      (send r))
    "async/a-settled-answer-stays-for-its-owner"]
   ["ties the result of an anonymous call to nobody"
    (fn [send r] (send (cond-> r (nil? (get r "actor")) (assoc "session" "one"))))
    "async/without-an-actor-the-session-owns"]
   ["does not journal a call it refused"
    (fn [send r] (let [a (send r)]
                   (cond-> a (get-in a ["ok" "entries"])
                           (update-in ["ok" "entries"] (partial filterv #(not (#{"forbidden" "invalid-args"} (get % "outcome"))))))))
    "journal/a-refused-call-is-recorded"]
   ["does not let the holder renew the lease"
    (let [held (atom false)]
      (fn [send r]
        (case (get r "op")
          "lease"   (if @held
                      {"error" {"type" "leased" "message" "held"}}
                      (do (reset! held true) (send r)))
          "release" (do (reset! held false) (send r))
          (send r))))
    "lease/the-holder-renews"]
   (holding-up "read" "lease/resources-are-still-read")
   (holding-up "poll" "lease/polls-are-still-answered")
   (holding-up "journal" "lease/the-journal-is-still-read")
   ["answers a stack trace as an array of lines"
    (fn [send r] (let [a (send r)]
                   (cond-> a (= "tool-threw" (get-in a ["error" "type"]))
                           (assoc-in ["error" "data"] {"stack" ["at fail (kit.js:1)" "at call (app.js:9)"]}))))
    "core/a-failing-tool-is-a-refusal"]
   ["reads a null actor as the text null"
    (fn [send r] (send (cond-> r (and (contains? r "actor") (nil? (get r "actor"))) (assoc "actor" "null"))))
    "core/a-null-actor-is-nobody"]
   ["takes every caller without a name for one actor"
    (fn [send r] (send (cond-> r (nil? (get r "actor")) (assoc "actor" "None"))))
    "async/without-an-actor-the-session-owns"]
   ["goes away over an answer nested too deep"
    (fn [send r] (if (= 200 (get-in r ["args" "depth"]))
                   {"error" {"type" "channel/runtime-left" "message" "socket closed"}}
                   (send r)))
    "core/a-deep-answer-costs-only-its-own-call"]
   ["journals the time in seconds"
    (fn [send r] (let [a (send r)]
                   (cond-> a (get-in a ["ok" "entries"])
                           (update-in ["ok" "entries"] (partial mapv #(update % "at" quot 1000))))))
    "lease/is-recorded"]
   ["takes the session of a poll for its actor"
    (fn [send r] (send (cond-> r (and (= "poll" (get r "op")) (get r "session"))
                               (assoc "actor" (str "session " (get r "session"))))))
    "async/an-actor-owns-from-any-session"]
   ["lets a named actor collect what a session started"
    (let [of-session (atom {})]
      (fn [send r]
        (let [a (send r)]
          (when (and (= "call" (get r "op")) (nil? (get r "actor")) (get a "pending"))
            (swap! of-session assoc (get a "pending") (get r "session")))
          (if-let [session (and (= "poll" (get r "op")) (get r "actor") (@of-session (get r "id")))]
            (send (-> r (dissoc "actor") (assoc "session" session)))
            a))))
    "async/a-name-does-not-open-another-session"]
   ["lets a named actor of the session collect what no actor started"
    (let [nobodys (atom #{})]
      (fn [send r]
        (let [a (send r)]
          (when (and (= "call" (get r "op")) (nil? (get r "actor")) (get a "pending"))
            (swap! nobodys conj (get a "pending")))
          (if (and (= "poll" (get r "op")) (get r "actor") (@nobodys (get r "id")))
            (send (dissoc r "actor"))
            a))))
    "async/what-nobody-named-is-for-nobody-named"]
   ["takes an empty name for a name"
    (fn [send r] (send (cond-> r (= "" (get r "actor")) (assoc "actor" "the empty one"))))
    "async/an-empty-name-is-no-name"]
   (without-message "unknown-op" "core/unknown-op")
   (without-message "bad-request" "core/bad-request")
   (without-message "unknown-resource" "resources/unknown")
   (without-message "unknown-pending" "async/unknown-pending")
   ["answers the whole journal when no limit is named"
    (fn [send r] (send (cond-> r (and (= "journal" (get r "op")) (nil? (get r "limit"))) (assoc "limit" 100000))))
    "journal/a-page-is-a-hundred"]
   ["answers ten entries when no limit is named"
    (fn [send r] (send (cond-> r (and (= "journal" (get r "op")) (nil? (get r "limit"))) (assoc "limit" 10))))
    "journal/a-page-is-a-hundred"]
   ["leases for five minutes when no time is named"
    (fn [send r] (send (cond-> r (and (= "lease" (get r "op")) (nil? (get r "ttl-ms"))) (assoc "ttl-ms" 300000))))
    "lease/lasts-a-minute-unless-asked"]
   ["journals the time in seconds and has no lease"
    (fn [send r] (if (#{"lease" "release"} (get r "op"))
                   {"error" {"type" "unknown-op" "message" "no leases here"}}
                   (let [a (send r)]
                     (cond-> a (get-in a ["ok" "entries"])
                             (update-in ["ok" "entries"] (partial mapv #(update % "at" quot 1000)))))))
    "journal/times-are-milliseconds"]
   (with-trace " at fail (kit.js:1:7) at call (app.js:9:3)")
   (with-trace " File \"kit.py\", line 3, in fail")
   (with-trace " | at kit$fail.invoke(kit.clj:12)")])

(def ^:private impatient-suite
  "The suite, waiting one second at most: a mutant that never does what a
   step waits for should not take five."
  (walk/postwalk #(cond-> % (and (map? %) (contains? % "within-ms")) (assoc "within-ms" 1000))
                 (conformance/load-json "conformance.json")))

(deftest a-careless-runtime-is-not-conformant
  (is (report/conformant? (conformance/run-suite (reference) {:suite impatient-suite})) "and a careful one is")
  (doseq [[what mutate case-id] mutants]
    (let [send   (reference)
          report (conformance/run-suite #(mutate send %) {:suite impatient-suite})
          failed (into #{} (comp (mapcat :cases) (remove report/passed?) (map :id)) report)]
      (is (not (report/conformant? report)) what)
      (when case-id (is (contains? failed case-id) what)))))

(defn- default-scopes-left-out
  "Manifest answer `a` without the scopes a reader works out for itself."
  [a]
  (let [plain? (fn [t] (= (get t "scopes") (if (get-in t ["annotations" "readOnlyHint"]) ["read"] ["write"])))]
    (cond-> a
      (get-in a ["ok" "tools"]) (update-in ["ok" "tools"] (partial mapv #(cond-> % (plain? %) (dissoc "scopes")))))))

(defn- an-hour-ahead
  "Answer `a` by a clock that is an hour fast."
  [a]
  (walk/postwalk #(if (and (map-entry? %) (#{"at" "until"} (key %)) (number? (val %)))
                    [(key %) (+ 3600000 (val %))]
                    %)
                 a))

(deftest what-the-protocol-leaves-open-is-no-failure
  (doseq [[what vary]
          [["a clock of its own" (fn [send r] (an-hour-ahead (send r)))]
           ["default scopes left out of the manifest" (fn [send r] (default-scopes-left-out (send r)))]
           ["entries of the app's own in the journal"
            (fn [send r]
              (when (= "call" (get r "op"))
                (send {"op" "call" "tool" "kit_echo" "args" {"text" "tick"} "actor" "clock" "scopes" ["read"]}))
              (send r))]]]
    (let [send   (reference)
          report (conformance/run-suite #(vary send %))]
      (is (report/conformant? report) (str what "\n" (str/join "\n" (report/lines report)))))))

(deftest a-case-that-needs-a-level-the-runtime-lacks-is-left-out
  (let [send   (reference)
        report (conformance/run-suite #(if (= "poll" (get % "op")) (unsupported "poll") (send %)))
        ids    (set (mapcat #(map :id (:cases %)) report))]
    (is (contains? ids "journal/a-call-is-recorded"))
    (is (not (contains? ids "journal/a-pending-call-is-settled")))
    (is (report/conformant? report))))

(deftest a-failure-is-reported-with-what-was-sent-and-found
  (let [send   (reference)
        report (conformance/run-suite (fn [r] (if (= "ping" (get r "op")) {"ok" {"pong" true "protocol" 2}} (send r)))
                                      {:levels #{"core"}})
        text   (str/join "\n" (report/lines report))]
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

(defn- left-out
  "Ids of the HTTP cases that report `row` does not hold."
  [row]
  (reduce disj
          (set (map #(get % "id") (get-in (conformance/load-json "conformance.json") ["http" "cases"])))
          (map :id (:cases row))))

(deftest the-ring-endpoint-is-conformant
  (let [row (judged (endpoint/handler {:token "s3cret"}) bearer)]
    (is (= :passed (:status row)) (str/join "\n" (report/lines [row])))
    (is (= #{"http/own-host-only"} (left-out row))))
  (testing "one that serves its own host alone has no token to check"
    (let [row (judged (endpoint/handler {:loopback? true}) {})]
      (is (= :passed (:status row)) (str/join "\n" (report/lines [row])))
      (is (= #{"http/token-required" "http/token-checked" "http/bearer-in-any-case"} (left-out row))))))

(deftest a-careless-endpoint-is-not
  (let [endpoint (endpoint/handler {:token "s3cret"})
        good     {"authorization" "Bearer s3cret" "content-type" "application/json"}]
    (doseq [[id careless]
            [["http/post-only" #(endpoint (assoc % :request-method :post :body "{\"op\":\"ping\"}"))]
             ["http/no-browser" #(endpoint (update % :headers dissoc "origin"))]
             ["http/json-only" #(endpoint (update % :headers assoc "content-type" "application/json"))]
             ["http/json-with-a-charset" #(if (= "application/json" (get-in % [:headers "content-type"]))
                                            (endpoint %)
                                            (assoc (endpoint (update % :headers dissoc "content-type")) :status 415))]
             ["http/one-request" #(endpoint (update % :body (fn [b] (first (str/split (str b) #" (?=\{)")))))]
             ["http/token-required" #(endpoint (update % :headers (partial merge good)))]
             ["http/token-checked" #(endpoint (update % :headers merge (select-keys good ["authorization"])))]
             ["http/bearer-in-any-case" #(endpoint (cond-> % (not (str/starts-with? (get-in % [:headers "authorization"] "") "Bearer "))
                                                           (update :headers dissoc "authorization")))]
             ["http/token-required" #(update (endpoint %) :body (fn [b] (str/replace (str b) "unauthorized" "no")))]
             ["http/no-browser" #(update (endpoint %) :body (fn [b] (str/replace (str b) "forbidden" "no")))]
             ["http/not-json" #(let [r (endpoint %)] (cond-> r (= 400 (:status r)) (assoc :status 200)))]
             ["http/refusals-are-200" #(let [r (endpoint %)] (cond-> r (= 200 (:status r)) (assoc :status 404)))]
             ["http/not-json" #(let [r (endpoint %)] (cond-> r (= 400 (:status r)) (assoc :body "<html>")))]]]
      (let [row (judged careless bearer)]
        (is (= :failed (:status row)) id)
        (is (some #{id} (map :id (remove (comp #{:passed} :status) (:cases row)))) id)
        (testing "and the report does not print the token"
          (is (not (str/includes? (str/join (report/lines [row])) "s3cret"))))))))

(deftest the-command-separates-its-options-from-the-targets
  (is (= [{:level "core,lease" :wait-ms "10"} ["--url" "http://x" "--token-env" "T"]]
         (cli/split-args ["--level" "core,lease" "--url" "http://x" "--wait-ms" "10" "--token-env" "T"])))
  (testing "a target it cannot make is exit code 2, not a verdict"
    (doseq [args [["--nope"] ["--url" "http://user:pw@x/"] ["--ws" "0" "--token-env" "AUTONOMOUS_TEST_UNSET_VARIABLE"]]]
      (let [err (java.io.StringWriter.)]
        (is (= 2 (binding [*err* err] (cli/run args))) (pr-str args))
        (is (str/includes? (str err) "autonomous conformance:"))
        (is (not (str/includes? (str err) "pw@")) "no secret is printed")))))
