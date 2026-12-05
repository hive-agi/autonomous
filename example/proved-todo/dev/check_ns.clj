(ns check-ns
  "Type-check the generated aliases and the two typed boundaries.

   `clojure -M:facets:typed -m check-ns`. Reports every error TypedClojure
   finds, per namespace, and exits non-zero when there are any, so a caller
   can gate on it."
  (:require [typed.clj.checker :as checker]))

(def namespaces
  "The namespaces to check: the generated alias layer and the two
   boundaries that hand values across it."
  '[proved-todo.generated.typed-anns
    proved-todo.generated.codec
    proved-todo.backend])

(defn- check-one
  "The errors `typed.clj.checker/check-ns` reports for `ns-sym`, or [].
   A clean check answers `:ok` -- a keyword, not a collection -- so that is
   read as no errors rather than run through `seq`."
  [ns-sym]
  (try
    (let [r (checker/check-ns ns-sym)]
      (cond
        (nil? r) []
        (keyword? r) []
        :else (vec r)))
    (catch Throwable e
      [(str "CHECK THREW: " (.getMessage e))])))

(defn -main [& _]
  (let [results (mapv check-one namespaces)
        total (reduce + 0 (map count results))]
    (doseq [[ns-sym errors] (map vector namespaces results)]
      (println ns-sym "->" (if (seq errors) (count errors) "clean"))
      (doseq [e errors] (println "  " (pr-str e))))
    (println "TOTAL ERRORS:" total)
    (shutdown-agents)
    (System/exit (if (zero? total) 0 1))))
