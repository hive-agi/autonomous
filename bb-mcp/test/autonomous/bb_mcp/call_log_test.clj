(ns autonomous.bb-mcp.call-log-test
  "bb-mcp's log writer is wrapped as it stands now, also when bb-mcp's core
   was loaded again since."
  (:require [autonomous.bb-mcp.call-log :as call-log]
            [bb-mcp.core]
            [bb-mcp.tool :as tool]
            [bb-mcp.tool-sources :as tool-sources]
            [clojure.test :refer [deftest is]]))

(def ^:private writer (resolve 'bb-mcp.core/log-tool-call))

(defn- named [n] (tool/native-tool {:name n :description "" :schema {}} (constantly {:result ""})))

(deftest a-writer-defined-again-is-wrapped-again
  (let [before  @writer
        written (atom [])
        id      ::tools]
    (tool-sources/register! id (constantly [(call-log/unlogged (named "app")) (named "plain")]))
    (try
      (is (true? (call-log/install!)))
      (alter-var-root writer (constantly (fn [n & _] (swap! written conj n))))
      (is (true? (call-log/install!)))
      (is (true? (call-log/install!)))
      (@writer "app" {} {})
      (@writer "plain" {} {})
      (is (= ["plain"] @written) "an app's call is not logged, any other once")
      (finally
        (tool-sources/unregister! id)
        (alter-var-root writer (constantly before))))))
