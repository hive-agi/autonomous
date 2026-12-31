;; ClojureWasm source-path probe for the portable half of the acceptance slice.
;;
;; `cljw -cp src:test:test-cljc dev/native_probe.clj` runs the PORTABLE suite
;; only: plan_test.cljc reads no file, so it is the half a native host can
;; prove. plan-artifact-test is JVM-only (java.io) and is deliberately not
;; required here.
;;
;; The probe asserts a NONZERO test count, so a namespace that failed to load
;; cannot be mistaken for a passing one.

(require 'autonomous.acceptance.plan-test)
(require '[clojure.test :as t])

(let [{:keys [test pass fail error]} (t/run-tests 'autonomous.acceptance.plan-test)]
  (println "NATIVE-PROBE" {:test test :pass pass :fail fail :error error})
  (System/exit (if (and (pos? (or test 0)) (zero? (+ (or fail 0) (or error 0)))) 0 1)))
