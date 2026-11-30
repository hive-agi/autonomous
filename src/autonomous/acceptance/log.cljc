(ns autonomous.acceptance.log
  "Verify a projected log entry for the observed response."
  (:require [autonomous.acceptance.response-evidence :as response-evidence]))

(defn check? [check]
  (= :log-observed (:check/obligation check)))

(defn target? [target route]
  (response-evidence/target? target route :log/request :log/service))

(def ^:private line-fields
  [:log/run :log/case :log/check :log/operation :log/revision :log/request :log/service])

(defn- line-verdict [run-id check request lines]
  (when (and (sequential? lines) (every? map? lines))
    (let [expected [run-id (str (:check/case check)) (:check/id check)
                    (:check/operation check) (:check/revision check) request
                    (get-in check [:check/log :log/service])]]
      (when (some #(= expected (mapv % line-fields)) lines) :ok))))

(def ^:private spec
  {:obligation :log-observed :source :log :provenance :fixture-log
   :target-path [:check/log :log/request]
   :sample-keys line-fields :verdict line-verdict})

(defn collect [observe run-id checks evidence]
  (response-evidence/collect spec observe run-id checks evidence))

(defn verify [run-id checks evidence]
  (response-evidence/verify spec run-id checks evidence))

(defn usable [evidence]
  (response-evidence/usable :log-observed evidence))
