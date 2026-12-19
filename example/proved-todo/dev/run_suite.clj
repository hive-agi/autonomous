(ns run-suite
  "Run the whole proof ladder and report exact counts, then exit.

   `cognitect.test-runner` leaves the JVM up once it has printed: the
   runtime keeps a `defonce` state atom and the agent pool is non-daemon, so
   a plain `-M:facets:test` can sit for minutes after the last assertion.
   This runs the same `clojure.test/run-tests`, reports the summary and the
   exact counts, shuts down, and exits non-zero on any failure or error."
  (:require [clojure.test :as t]
            [proved-todo.full-proof-test]
            [proved-todo.boundary-test]))

(defn -main [& _]
  (let [{:keys [pass fail error test]} (t/run-tests 'proved-todo.full-proof-test
                                                    'proved-todo.boundary-test)]
    (println (format "SUITE RESULT: %d tests, %d assertions, %d failures, %d errors"
                     test (+ pass fail error) fail error))
    (shutdown-agents)
    (flush)
    (System/exit (if (and (zero? fail) (zero? error)) 0 1))))
