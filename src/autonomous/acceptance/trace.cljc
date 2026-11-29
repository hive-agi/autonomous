(ns autonomous.acceptance.trace
  "Bind a projected span to the exact observed response in the receipt."
  (:require [autonomous.acceptance.response-evidence :as response-evidence]))

(defn check? [check]
  (= :trace-observed (:check/obligation check)))

(defn target? [target route]
  (response-evidence/target? target route :trace/request :trace/service))

(def ^:private span-keys
  [:trace/id :span/id :span/service :span/status :span/run :span/case :span/check
   :span/operation :span/revision :span/request])

(defn- span-verdict [run-id check request spans]
  (when (and request (sequential? spans) (every? map? spans))
    (let [expected [run-id (str (:check/case check)) (:check/id check)
                    (:check/operation check) (:check/revision check) request
                    (get-in check [:check/trace :trace/service])]
          addressable (filter #(and (string? (:trace/id %)) (seq (:trace/id %))
                                    (string? (:span/id %)) (seq (:span/id %)))
                              spans)
          groups (vals (group-by (juxt :trace/id :span/id) addressable))
          identity-of (juxt :span/run :span/case :span/check :span/operation
                            :span/revision :span/request :span/service)
          matches (filter #(every? (fn [span] (= expected (identity-of span))) %) groups)
          statuses (map #(set (map :span/status %)) matches)]
      (cond
        (some #{#{:error}} statuses) :fail
        (some #{#{:ok} #{:unset}} statuses) :ok))))

(def ^:private spec
  {:obligation :trace-observed :source :harness :provenance :fixture-span
   :target-path [:check/trace :trace/request]
   :sample-keys span-keys :verdict span-verdict})

(defn collect [observe run-id checks evidence]
  (response-evidence/collect spec observe run-id checks evidence))

(defn verify [run-id checks evidence]
  (response-evidence/verify spec run-id checks evidence))

(defn usable [evidence]
  (response-evidence/usable :trace-observed evidence))
