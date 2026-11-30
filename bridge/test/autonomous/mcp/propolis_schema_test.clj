(ns autonomous.mcp.propolis-schema-test
  "MCP projections consumed from propolis are checked against its revision schemas."
  (:require [autonomous.mcp.protocol :as protocol]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [propolis.mcp.results :as results]
            [propolis.mcp.schema :as schema]))

(def sample-tool
  {:name "lookup"
   :description "Find a record"
   :input-schema {:type "object" :properties {"id" {:type "string"}} :required ["id"]}
   :read-only? true
   :destructive? false
   :idempotent? true
   :open-world? false
   :event-args [:not-projected]
   :args->event :not-projected
   :result :not-projected
   :result-sub :not-projected
   :result-path [:not-projected]
   :settle :not-projected
   :stub-fx :not-projected
   :async? true
   :frame :not-projected
   :tool-id :not-projected})

(def sample-resource
  {:uri "autonomous://records"
   :name "records"
   :mime "application/json"})

(defn project-list-tools [tools]
  {:tools (mapv protocol/->mcp-tool tools)})

(defn valid-for-revision? [contract revision value]
  (m/validate (schema/schema-for contract revision) value))

(deftest manifest-projections-are-schema-valid-for-supported-revisions
  (let [tool (protocol/->mcp-tool sample-tool)
        resource (protocol/->mcp-resource sample-resource)]
    (is (not (contains? tool :title)))
    (is (= "Find a record" (:description tool)))
    (is (= {:readOnlyHint true
            :destructiveHint false
            :idempotentHint true
            :openWorldHint false}
           (:annotations tool)))
    (is (not-any? #(contains? tool %) [:event-args :args->event :result :result-sub
                                       :result-path :settle :stub-fx :async? :frame :tool-id]))
    (is (= {:uri "autonomous://records" :name "records" :mimeType "application/json"}
           resource))
    (doseq [revision protocol/supported-versions]
      (testing (str "manifest definitions for " revision)
        (is (valid-for-revision? :tool revision tool))
        (is (valid-for-revision? :resource revision resource))
        (is (valid-for-revision? :list-tools-result revision {:tools [tool]}))))))

(deftest protocol-results-are-schema-valid-for-supported-revisions
  (doseq [revision protocol/supported-versions]
    (testing (str "MCP result contracts for " revision)
      (let [tool-result (protocol/tool-result {:ok {:found true}} revision)
            resource-result (protocol/resource-contents "autonomous://records"
                                                        {:ok {:mime "application/json"
                                                              :value {:records []}}}
                                                        revision)
            initialize-result (protocol/initialize-result revision
                                                          {:name "records" :description "Record API"}
                                                          "0.2.3")
            list-result (results/list-tools-result revision
                                                   (mapv protocol/->mcp-tool [sample-tool]))]
        (is (valid-for-revision? :call-tool-result revision tool-result))
        (is (valid-for-revision? :read-resource-result revision resource-result))
        (is (valid-for-revision? :initialize-result revision initialize-result))
        (is (valid-for-revision? :list-tools-result revision list-result))))))
