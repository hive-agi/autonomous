(ns autonomous.openapi-test
  "The :openapi Source against the invented library's lending document
   (test/fixtures/openapi). No real endpoint is ever called: the
   HTTP fn is a stub that records requests and answers canned responses."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.openapi :as openapi]
            [autonomous.openapi.doc :as doc]
            [autonomous.domain.affordance :as affordance]
            [autonomous.openapi.load :as load]
            [autonomous.mcp.json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def bundle (:ok (load/load-bundle "test/fixtures/openapi/lending.yaml")))

(def base "http://stub.invalid/api/lending")

(def expose
  {"listLoans"    {:scope :lending/read}
   "getLoan"      {:scope :lending/read}
   "writeOffLoan" {:scope :lending/write}
   "settleFine"   {:scope :lending/money}})

(def specs (into {} (:ok (openapi/derive-tools bundle {:prefix "lending" :base-url base :expose expose}))))

(defn- op-of [op-id] (:openapi/operation (specs (keyword "lending" op-id))))

(def list-op (op-of "listLoans"))
(def get-op (op-of "getLoan"))
(def write-off-op (op-of "writeOffLoan"))
(def settle-op (op-of "settleFine"))

(def uuid "550e8400-e29b-41d4-a716-446655440000")

(def loan
  {:id uuid :lentOn "2026-11-10" :dueOn "2026-12-01" :shelfmark "novel"
   :deposit "5.00" :state "on_loan"})

(defn- json-resp [status body & [ct]]
  {:status status :headers {"content-type" (or ct "application/json")}
   :body (if (string? body) body (autonomous.mcp.json/write body))})

(def problem-409
  (json-resp 409 {:type "https://x/problems/conflict" :title "Conflict" :status 409
                  :detail "loan has already ended"} "application/problem+json"))

;; -----------------------------------------------------------------------------
;; $ref resolution

(deftest refs-resolve-within-the-doc-and-into-sibling-files
  (is (= #{"lending.yaml" "common.yaml"} (set (keys (:docs bundle)))))
  (is (empty? (doc/missing-docs bundle)))
  (let [p (doc/resolved bundle {"$ref" "#/components/schemas/Loan"})]
    (is (= "object" (get p "type")))
    (is (= "string" (get-in p ["properties" "id" "type"])) "UUID came from common.yaml")
    (is (= ["reserved" "on_loan" "returned" "written_off"] (get-in p ["properties" "state" "enum"])))))

(deftest refs-that-cycle-or-dangle-become-markers-not-exceptions
  (let [b {:root "a.yaml"
           :docs {"a.yaml" {"components" {"schemas" {"Node" {"type" "object"
                                                             "properties" {"next" {"$ref" "#/components/schemas/Node"}}}}}}}}
        n (doc/resolved b {"$ref" "#/components/schemas/Node"})]
    (is (= {"x-autonomous-cycle" "#/components/schemas/Node"} (get-in n ["properties" "next"])))
    (is (= {"x-autonomous-unresolved" "./gone.yaml#/x"} (doc/resolved b {"$ref" "./gone.yaml#/x"})))
    (is (= #{"gone.yaml"} (set (doc/missing-docs (assoc-in b [:docs "a.yaml" "x"] {"$ref" "./gone.yaml#/x"})))))))

(deftest sibling-keys-of-a-ref-override-the-target
  (let [b (doc/bundle {"d" {"type" "string" "description" "old"}})]
    (is (= {"type" "string" "description" "new"}
           (doc/resolved b {"$ref" "#/d" "description" "new"})))))

(deftest document-names-join-relative-to-the-referring-document
  (is (= "common.yaml" (doc/join-path "lending.yaml" "./common.yaml")))
  (is (= "api/common.yaml" (doc/join-path "api/lending.yaml" "./common.yaml")))
  (is (= "common.yaml" (doc/join-path "api/lending.yaml" "../common.yaml"))))

;; -----------------------------------------------------------------------------
;; opt-in derivation

(deftest only-the-listed-operation-ids-become-tools
  (is (= #{:lending/listLoans :lending/getLoan :lending/writeOffLoan :lending/settleFine}
         (set (keys specs))))
  (let [s (:ok (openapi/surface bundle {:prefix "lending" :base-url base :expose expose}))]
    (is (= #{"lending_listLoans" "lending_getLoan" "lending_writeOffLoan" "lending_settleFine"}
           (set (keys (:tools s)))))
    (is (not-any? #(str/includes? % "lendBook") (keys (:tools s))))))

(deftest scopes-and-read-only-follow-the-expose-map-and-the-method
  (is (= #{:lending/read} (:scopes (specs :lending/listLoans))))
  (is (true? (:read-only? (specs :lending/listLoans))))
  (is (false? (:read-only? (specs :lending/writeOffLoan))))
  (is (= #{:lending/money} (:scopes (specs :lending/settleFine)))))

(deftest a-typo-or-an-empty-list-is-refused-not-ignored
  (is (= :openapi/unknown-operation
         (get-in (openapi/derive-tools bundle {:expose {"listLoan" {}}}) [:error :type])))
  (is (= :openapi/nothing-exposed (get-in (openapi/derive-tools bundle {:expose {}}) [:error :type])))
  (is (= :openapi/unsupported-media
         (get-in (openapi/derive-tools bundle {:expose {"uploadScanSheet" {}}}) [:error :type]))
      "multipart bodies are refused at derivation, not at call time"))

(deftest the-input-schema-joins-params-and-the-json-body
  (let [t (get-in (openapi/surface bundle {:base-url base :expose {"writeOffLoan" {}}}) [:ok :tools "writeOffLoan"])]
    (is (= #{:id :reason} (set (keys (get-in t [:json-schema :properties])))))
    (is (= #{:id :reason} (set (get-in t [:json-schema :required]))))
    (is (answer/refused? (affordance/conform-args t {:id uuid :reason "short"})))
    (is (answer/ok? (affordance/conform-args t {:id uuid :reason "fell into the canal"})))))
