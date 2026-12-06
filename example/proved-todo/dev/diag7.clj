(ns diag7
  (:require [proved-todo.spec :as spec]
            [hive-domain.core :as domain]
            [hive-domain.evidence :as evidence]
            [hive-domain.flow :as flow]))

(defn- t [label f]
  (let [start (System/currentTimeMillis)
        v (try (f) (catch Throwable e (str "THREW " (.getMessage e))))]
    (println (format "%-22s %6d ms  %s" label (- (System/currentTimeMillis) start)
                     (subs (pr-str v) 0 (min 90 (count (pr-str v))))))))

(defn -main [& _]
  (let [s (spec/spec)]
    (t "flow-violations" #(flow/flow-violations s))
    (t "domain/check" #(domain/check s))
    (t "compile-domain" #(count (:machines (domain/compile-domain s))))
    (t "mutant-report" #(some? (evidence/mutant-report
                                (get-in (domain/compile-domain s) [:machines spec/machine-id]) []))))
  (shutdown-agents))
