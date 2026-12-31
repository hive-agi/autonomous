(ns autonomous.openapi-codec-test
  "Codec trifectas (encode, decode) and the invoke path through the
   runtime with a stub HTTP fn. Fixtures from autonomous.openapi-test."
  (:require [autonomous.mcp.json :as json]
            [autonomous.openapi-test :as fx]
            [autonomous.openapi.codec :as codec]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [hive-test.trifecta :refer [deftrifecta]]))

(def base fx/base)
(def uuid fx/uuid)
(def loan fx/loan)
(def op-of #'fx/op-of)
(def json-resp #'fx/json-resp)
(def problem-409 fx/problem-409)

;; -----------------------------------------------------------------------------
;; encode

(defn encode-case [[op-id args]] (codec/encode (op-of op-id) base args))

(deftrifecta encode-trifecta
  autonomous.openapi-codec-test/encode-case
  {:golden-path "test/golden/openapi/encode.edn"
   :cases {:list-empty   ["listLoans" {}]
           :list-filters ["listLoans" {:state "on_loan" :page 2 :renewals 1 :size nil}]
           :get          ["getLoan" {:id uuid}]
           :get-escapes  ["getLoan" {:id "a b/c"}]
           :write-off    ["writeOffLoan" {:id uuid :reason "fell into the canal"}]
           :settle       ["settleFine" {:id uuid :settledOn "2026-11-10" :received "3.50"}]}
   :gen (gen/tuple (gen/elements ["listLoans" "getLoan" "writeOffLoan" "settleFine"])
                   (gen/map (gen/elements [:id :state :page :reason :received :junk])
                            (gen/one-of [gen/string-alphanumeric gen/small-integer gen/boolean])))
   :pred (fn [{:keys [method url headers]}]
           (and (keyword? method) (str/starts-with? url base) (not (str/includes? url "{"))
                (map? headers) (not (str/includes? url "junk"))))
   :mutations [["drops the query" (fn [[op args]] (update (codec/encode (op-of op) base args) :url #(first (str/split % #"\?"))))]
               ["sends no body" (fn [[op args]] (assoc (codec/encode (op-of op) base args) :body nil))]
               ["unescaped path" (fn [[op args]] (let [r (codec/encode (op-of op) base args)]
                                                   (cond-> r (:id args) (assoc :url (str base "/loans/" (:id args))))))]]})

;; -----------------------------------------------------------------------------
;; decode

(defn decode-case [[op-id resp]] (codec/decode (op-of op-id) resp))

(def ^:private decode* codec/decode)

(deftrifecta decode-trifecta
  autonomous.openapi-codec-test/decode-case
  {:golden-path "test/golden/openapi/decode.edn"
   :cases {:ok-declared      ["getLoan" (json-resp 200 loan)]
           :ok-list          ["listLoans" (json-resp 200 {:loans [loan] :paging {:number 1 :size 25 :count 1}})]
           :ok-wrong-shape   ["getLoan" (json-resp 200 {:id 7})]
           :ok-undeclared    ["getLoan" (json-resp 201 loan)]
           :ok-bad-json      ["getLoan" (json-resp 200 "{nope")]
           :problem-409      ["writeOffLoan" problem-409]
           :problem-400      ["writeOffLoan" (json-resp 400 {:type "t" :title "Validation Error" :status 400
                                                              :detail "reason too short"
                                                              :errors [{:field "reason" :message "min 10"}]}
                                                         "application/problem+json")]
           :not-found-plain  ["getLoan" {:status 404 :headers {"content-type" "text/plain"} :body "no such loan"}]
           :unauthorized     ["getLoan" {:status 401 :headers {} :body ""}]
           :server-error     ["getLoan" (json-resp 503 {:message "upstream down"})]
           :transport-failed ["getLoan" {:error (ex-info "connection refused" {})}]
           :no-status        ["getLoan" {}]}
   :gen (gen/tuple (gen/elements ["listLoans" "getLoan" "writeOffLoan"])
                   (gen/hash-map :status (gen/one-of [(gen/choose 100 599) (gen/return nil) gen/string-alphanumeric])
                                 :headers (gen/elements [{} {"content-type" "application/json"} {"content-type" "application/problem+json"}])
                                 :body (gen/one-of [gen/string (gen/return nil) (gen/return "{\"detail\":\"x\"}")])))
   :pred (fn [a] (= 1 (count (select-keys a [:ok :error]))))
   :num-tests 300
   :mutations [["every 2xx is ok" (fn [[op r]] (if (<= 200 (or (:status r) 0) 299) {:ok (:body r)} (decode* (op-of op) r)))]
               ["loses the message" (fn [[op r]] (let [x (decode* (op-of op) r)] (cond-> x (:error x) (assoc-in [:error :message] "error"))))]
               ["no schema check" (fn [[op r]] (if (= 200 (:status r))
                                                 {:ok (try (json/read-json (:body r)) (catch Exception _ nil))}
                                                 (decode* (op-of op) r)))]]})

(deftest refusals-carry-the-servers-message
  (let [x (codec/decode (op-of "writeOffLoan") problem-409)]
    (is (= :openapi/conflict (get-in x [:error :type])))
    (is (str/includes? (get-in x [:error :message]) "loan has already ended"))
    (is (= 409 (get-in x [:error :data :status])))))
