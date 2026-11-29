(ns autonomous.cli-test
  (:require [autonomous.acceptance.export :as export]
            [autonomous.cli :as cli]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is]])
  (:import (java.io File StringWriter)))

(defn- workflow-file []
  (let [f (File/createTempFile "workflow-" ".edn" (doto (File. "target/cli-test") .mkdirs))]
    (spit f (pr-str fixture/writer-workflow))
    f))

(def workflow-edn (pr-str fixture/writer-workflow))

(defn- with-edn-file [value f]
  (let [dir (File. "target/cli-test")]
    (.mkdirs dir)
    (let [file (File/createTempFile "workflow-" ".edn" dir)]
      (try
        (spit file value)
        (f (.getAbsolutePath file))
        (finally (.delete file))))))

(deftest public-plan-dispatch-exports-the-planner-result-as-stable-edn
  (with-edn-file workflow-edn
    (fn [path]
      (let [compiled (export/compile-file path)
            first-output (with-out-str (is (= 0 (cli/dispatch "plan" [path]))))
            second-output (with-out-str (is (= 0 (cli/dispatch "plan" [path]))))
            plan (edn/read-string first-output)]
        (is (= first-output second-output))
        (is (= (:ok compiled) plan))
        (is (= "autonomous.acceptance.plan/1" (:plan/format plan))
            "the CLI delegates to the planner's versioned output")
        (is (= {:cases 1 :steps 3 :checks 3} (:plan/summary plan)))))))

(deftest graph-dispatch-projects-stable-planner-identities
  (with-edn-file workflow-edn
    (fn [path]
      (let [compiled (:ok (export/compile-file path))
            output (with-out-str (is (= 0 (cli/dispatch "graph" [path]))))
            graph (edn/read-string output)
            nodes (:graph/nodes graph)
            edges (:graph/edges graph)
            node-ids (set (map :node/id nodes))
            ids (fn [node-type]
                  (set (map :node/source-id (filter #(= node-type (:node/type %)) nodes))))
            cases (:plan/cases compiled)
            steps (mapcat :case/steps cases)
            checks (mapcat :case/checks cases)]
        (is (= "autonomous.acceptance.graph/1" (:graph/format graph)))
        (is (= (set (map :case/id cases)) (ids :case)))
        (is (= (set (map :step/id steps)) (ids :step)))
        (is (= (set (map :op/id steps)) (ids :operation)))
        (is (= (set (map :check/id checks)) (ids :check)))
        (is (= {:contains 4 :invokes 3 :discharges 3}
               (frequencies (map :edge/type edges))))
        (is (every? (fn [edge]
                      (and (contains? node-ids (:edge/from edge))
                           (contains? node-ids (:edge/to edge))))
                    edges))))))

(deftest public-plan-dispatch-rejects-reader-evaluation-with-a-structured-error
  (let [dir (File. "target/cli-test")
        _ (.mkdirs dir)
        marker (File. dir "reader-eval-marker.txt")
        marker-path (.getAbsolutePath marker)]
    (.delete marker)
    (try
      (with-edn-file (str "#=(spit " (pr-str marker-path) " \"executed\")")
        (fn [path]
          (let [stderr (StringWriter.)
                exit-code (binding [*err* stderr] (cli/dispatch "plan" [path]))
                result (edn/read-string (str stderr))]
            (is (= 2 exit-code))
            (is (= :invalid-workflow (get-in result [:error :type])))
            (is (not (.exists marker))))))
      (finally (.delete marker)))))

(deftest public-plan-dispatch-requires-one-workflow-path
  (let [stderr (StringWriter.)
        exit-code (binding [*err* stderr] (cli/dispatch "plan" []))
        result (edn/read-string (str stderr))]
    (is (= 2 exit-code))
    (is (= :usage (get-in result [:error :type])))))
