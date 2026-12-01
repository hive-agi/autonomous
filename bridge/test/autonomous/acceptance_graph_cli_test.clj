(ns autonomous.acceptance-graph-cli-test
  (:require [autonomous.acceptance.dot :as dot]
            [autonomous.acceptance.export :as export]
            [autonomous.cli :as cli]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [autonomous.acceptance.planos-fixture :as fixture])
  (:import (java.io File StringWriter)))

(defn- workflow-file []
  (let [f (File/createTempFile "acceptance-graph-" ".edn" (doto (File. "target/cli-test") .mkdirs))]
    (spit f (pr-str fixture/writer-workflow))
    f))

(deftest graph-default-remains-the-canonical-edn-output
  (let [f (workflow-file)]
    (try
      (let [out (with-out-str (is (= 0 (cli/dispatch "graph" [(.getPath f)]))))]
        (is (= (export/plan-graph (:ok (export/compile-file (.getPath f))))
               (edn/read-string out)))
        (is (str/ends-with? out "\n")))
      (finally (.delete f)))))

(deftest styled-dot-is-stable-escaped-and-covers-canonical-edges
  (let [f (workflow-file)]
    (try
      (let [compiled (:ok (export/compile-file (.getPath f)))
            graph (export/plan-graph compiled)
            first-dot (dot/graph->dot graph)
            second-dot (dot/graph->dot graph)]
        (is (= first-dot second-dot))
        (is (= (count (:graph/edges graph)) (count (re-seq #" -> " first-dot))))
        (is (str/includes? first-dot "#eaf2ff"))
        (is (str/includes? first-dot "1  CREATE"))
        (is (< (.indexOf first-dot "1  CREATE") (.indexOf first-dot "2  UPDATE")))
        (is (< (.indexOf first-dot "2  UPDATE") (.indexOf first-dot "3  DELETE")))
        (is (str/includes? first-dot "reference.v1/create-group"))
        (is (str/includes? first-dot "Expected HTTP 201"))
        (is (str/includes? (dot/graph->dot {:graph/nodes [{:node/id :w :node/type :workflow
                                                           :node/source-id "quote\\\"\nline"}]
                                             :graph/edges []})
                           "quote\\\\\\\"\\nline")))
      (finally (.delete f)))))

(deftest graph-cli-rejects-unknown-and-repeated-options-without-stdout
  (doseq [args [["input.edn" "--format" "unknown"]
                ["input.edn" "--format" "dot" "--format" "png"]]]
    (let [stdout (StringWriter.)
          stderr (StringWriter.)
          code (binding [*out* stdout *err* stderr]
                 (cli/dispatch "graph" args))]
      (is (= 2 code))
      (is (= "" (str stdout)))
      (is (pos? (count (str stderr)))))))

(defn- graphviz-available?
  "True when a Graphviz `dot` binary starts on this host."
  []
  (try
    (zero? (.waitFor (.start (doto (ProcessBuilder. ^java.util.List ["dot" "-V"])
                               (.redirectErrorStream true)))))
    (catch java.io.IOException _ false)))

(deftest graph-cli-renders-a-real-png-without-writing-binary-to-stdout
  (let [f (workflow-file)
        output (File. "target/codex-acceptance-smoke/planos-acceptance.png")
        out (StringWriter.)
        stderr (StringWriter.)]
    (.mkdirs (.getParentFile output))
    (.delete output)
    (try
      (let [code (binding [*out* out *err* stderr]
                   (cli/dispatch "graph" [(.getPath f) "--format" "png" "--output" (.getPath output)]))]
        (is (= "" (str out)))
        (if (graphviz-available?)
          (do
            (is (= 0 code))
            (is (> (.length output) 8))
            (with-open [in (java.io.FileInputStream. output)]
              (is (= [137 80 78 71 13 10 26 10]
                     (mapv #(bit-and 0xff %) (repeatedly 8 #(.read in)))))))
          ;; A host without Graphviz: the CLI refuses with its own exit code,
          ;; says why, and leaves no file behind.
          (do
            (is (= 3 code))
            (is (str/includes? (str stderr) "Graphviz"))
            (is (not (.exists output))))))
      (finally (.delete f) (.delete output)))))
