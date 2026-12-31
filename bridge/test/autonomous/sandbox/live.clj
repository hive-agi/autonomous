(ns autonomous.sandbox.live
  "Tests that need a real guest: `cljw` on the PATH and
   AUTONOMOUS_SANDBOX_GUEST naming a cljw.wasm (doc/sandbox.md). Without them
   each such test is skipped and says so."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.test :refer [deftest is]]))

(def guest (System/getenv "AUTONOMOUS_SANDBOX_GUEST"))

(defn- cljw? []
  (try (zero? (:exit (shell/sh "cljw" "--version"))) (catch Exception _none false)))

(def missing
  "What a live test lacks here, or nil."
  (cond (nil? guest)                    "AUTONOMOUS_SANDBOX_GUEST is not set"
        (not (.exists (io/file guest))) (str guest " does not exist")
        (not (cljw?))                   "cljw is not on the PATH"))

(defmacro deflive
  "A deftest that runs only when a guest can."
  {:clj-kondo/lint-as 'clojure.test/deftest}
  [test-name & body]
  `(deftest ~test-name
     (if missing
       (do (println "SKIPPED" '~test-name "-" missing) (is (some? missing)))
       (do ~@body))))
