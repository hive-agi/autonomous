(ns autonomous.protocol-schema-test
  "schema.json is written by hand, for people and generators of any language.
   Here it is held to the malli schemas the bridge enforces, and to every
   message of a conformance run."
  (:require [autonomous.bridge.auth :as auth]
            [autonomous.bridge.port :as port]
            [autonomous.bridge.ws :as ws]
            [autonomous.conformance :as conformance]
            [autonomous.conformance.kit :as kit]
            [autonomous.domain.message :as message]
            [autonomous.domain.schema :as schema]
            [autonomous.mcp.json :as json]
            [autonomous.runtime.registry :as registry]
            [autonomous.runtime.rpc :as rpc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.json-schema :as mjs]))

(def ^:private document (delay (conformance/load-json "schema.json")))

(defn- definition [name] (get-in @document ["$defs" name]))

;; -----------------------------------------------------------------------------
;; A validator of the keywords schema.json uses, and of no other

(def ^:private annotations #{"$schema" "$id" "$defs" "title" "description"})

(defn- type-of? [t v]
  (case t
    "object"  (map? v)
    "array"   (vector? v)
    "string"  (string? v)
    "integer" (or (integer? v) (and (number? v) (== v (Math/floor (double v)))))
    "number"  (number? v)
    "boolean" (boolean? v)
    "null"    (nil? v)))

(declare valid?)

(defn- holds? [s v [k arg]]
  (case k
    "$ref"       (valid? (definition (subs arg (count "#/$defs/"))) v)
    "type"       (boolean (some #(type-of? % v) (if (string? arg) [arg] arg)))
    "const"      (= arg v)
    "oneOf"      (= 1 (count (filter #(valid? % v) arg)))
    "anyOf"      (boolean (some #(valid? % v) arg))
    "required"   (or (not (map? v)) (every? #(contains? v %) arg))
    "properties" (or (not (map? v)) (every? (fn [[p ps]] (or (not (contains? v p)) (valid? ps (get v p)))) arg))
    "items"      (or (not (vector? v)) (every? #(valid? arg %) v))
    "pattern"    (or (not (string? v)) (some? (re-find (re-pattern arg) v)))
    "minimum"    (or (not (number? v)) (>= v arg))
    "maximum"    (or (not (number? v)) (<= v arg))
    "minLength"  (or (not (string? v)) (>= (count v) arg))
    "maxLength"  (or (not (string? v)) (<= (count v) arg))
    (throw (ex-info (str "schema.json uses a keyword this test does not check: " k) {:schema s}))))

(defn- valid? [s v]
  (if (boolean? s)
    s
    (every? #(holds? s v %) (remove (comp annotations key) s))))

(defn- is-valid [name v]
  (is (valid? (definition name) v) (str name " " (json/write v))))

;; -----------------------------------------------------------------------------
;; Against the malli schemas

(defn- malli-json [s] (message/write (mjs/transform s)))

(defn- shape [s] {:keys (set (keys (get s "properties"))) :required (set (get s "required"))})

(deftest every-reference-has-a-definition
  (let [refs (keep #(when (map? %) (get % "$ref")) (tree-seq coll? #(if (map? %) (vals %) (seq %)) @document))]
    (is (seq refs))
    (is (every? #(definition (subs % (count "#/$defs/"))) refs))))

(deftest the-requests-are-those-the-runtime-takes
  (let [by-op (fn [arms] (into {} (map (fn [s] [(get-in s ["properties" "op" "const"]) (shape s)])) arms))]
    (is (= (by-op (get (malli-json schema/Request) "oneOf"))
           (by-op (map #(definition (subs (get % "$ref") (count "#/$defs/"))) (get (definition "Request") "oneOf")))))))

(deftest the-other-messages-hold-what-the-bridge-requires
  (is (= (shape (get-in (malli-json schema/Refusal) ["properties" "error"])) (shape (definition "Refusal"))))
  (is (= (shape (malli-json schema/Caller)) (shape (definition "Caller"))))
  (let [enforced  (malli-json schema/Manifest)
        published (definition "Manifest")
        item      (fn [s k] (get-in s ["properties" k "items"]))]
    (is (= (shape enforced) (shape published)))
    (is (= (:required (shape (item enforced "tools"))) (:required (shape (definition "Tool")))))
    (is (= (:required (shape (item enforced "resources"))) (:required (shape (definition "Resource")))))))

;; -----------------------------------------------------------------------------
;; Against what is said

(defn- reference []
  (let [instance (registry/instance)]
    (registry/with-instance instance kit/register!)
    (fn [request] (registry/with-instance instance #(rpc/rpc-json request)))))

(def ^:private value-of-op
  {"ping" "Pong" "manifest" "Manifest" "read" "ResourceValue" "journal" "JournalPage"})

(deftest every-message-of-a-run-is-in-the-schema
  (let [seen (atom [])
        send (reference)]
    (conformance/run-suite (fn [r] (let [a (send r)] (swap! seen conj [r a]) a)))
    (is (< 40 (count @seen)))
    (doseq [[r a] @seen]
      (is-valid "Answer" a)
      (when-not (contains? #{"bad-request" "unknown-op"} (get-in a ["error" "type"]))
        (is-valid "Request" r))
      (when-let [definition-name (and (contains? a "ok") (value-of-op (get r "op")))]
        (is-valid definition-name (get a "ok"))))
    (testing "a lease is one, unless there is nobody to lease to"
      (doseq [[r a] @seen :when (and (= "lease" (get r "op")) (contains? a "ok"))]
        (is-valid "Lease" (get a "ok"))))))

(deftest every-frame-of-a-link-is-in-the-schema
  (let [hubs   (atom {})
        opts   {:authenticate (ws/authenticator [(auth/token-entry "aut_kit" "kit" [:runtime])])
                :hubs hubs :hello-timeout-ms 0}
        ch     (ws/channel {:target/kind :ws :target/id "kit" :timeout-ms 200} hubs)
        frames (atom [])
        link!  (fn [hello]
                 (let [link (ws/open-link opts {:send! #(swap! frames conj (json/read-data %)) :close! (fn [_ _])})]
                   (is-valid "HelloFrame" hello)
                   (ws/on-text! opts link (json/write hello))))]
    (link! {"ws/type" "hello" "token" "wrong"})
    (link! {"ws/type" "hello" "token" "aut_kit" "protocol" 1 "runtime/id" "r1" "runtime/kind" "js"})
    (port/-send ch {:op :call :tool "t" :args {} :actor "ada" :scopes #{:read}} "r1")
    (is (= ["refused" "welcome" "request"] (map #(get % "ws/type") @frames)))
    (run! #(is-valid "Frame" %) @frames)))

(deftest what-is-wrong-is-not-in-the-schema
  (doseq [[name v] [["Request" {"op" "eval"}] ["Request" {"op" "call"}] ["Request" {"op" "lease" "ttl-ms" 0}]
                    ["Answer" {}] ["Answer" {"ok" 1 "pending" "p"}] ["Answer" {"error" {"type" "t"}}]
                    ["Frame" {"ws/type" "hello"}] ["Frame" {"ws/type" "response" "id" 1 "answer" {"result" 1}}]
                    ["Tool" {"name" "a b" "description" "d" "input-schema" {"type" "object"}}]]]
    (is (not (valid? (definition name) v)) (str name " " (str/trim (json/write v))))))
