(ns autonomous.acceptance.trace
  "Bind a projected span to the exact observed response in the receipt."
  (:require [autonomous.acceptance.response :as response]))

(defn check? [check]
  (= :trace-observed (:check/obligation check)))

(defn target? [target route]
  (and (map? target)
       (= #{:trace/request :trace/service} (set (keys target)))
       (string? (:trace/service target))
       (seq (:trace/service target))
       (response/target? (:trace/request target) route)
       (seq (get-in target [:trace/request :request/origin]))))

(defn- request-id [run-id check evidence]
  (:request/correlation
   (response/matching run-id check (get-in check [:check/trace :trace/request])
                      (:check/response-source check) evidence)))

(def ^:private span-keys
  [:trace/id :span/id :span/service :span/status :span/run :span/case :span/check
   :span/operation :span/revision :span/request])

(defn- samples [observe scope]
  (when (fn? observe)
    (try
      (let [spans (observe scope)]
        (when (sequential? spans)
          (into [] (comp (filter map?) (map #(select-keys % span-keys))) spans)))
      (catch #?(:clj Exception :cljs :default) _ nil))))

(defn collect
  "Collect projected spans only after finding a matching dispatched response."
  [observe run-id checks evidence]
  (into evidence
        (keep (fn [{:check/keys [id case step operation revision] :as check}]
                (when-let [request (request-id run-id check evidence)]
                  (when-let [spans (samples observe {:run/id run-id :run/case case :check/id id
                                                     :step/id step :op/id operation
                                                     :contract/version revision :request/id request})]
                    {:evidence/id [run-id id]
                     :evidence/run run-id :evidence/check-id id :evidence/case case
                     :evidence/step step :evidence/operation operation :evidence/revision revision
                     :evidence/request request :evidence/source :harness
                     :evidence/obligation :trace-observed :evidence/provenance :fixture-span
                     :evidence/value spans}))))
        checks))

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

(defn verify [run-id checks evidence]
  (let [by-id (into {} (comp (filter check?) (map (juxt :check/id identity))) checks)]
    (mapv
     (fn [row]
       (if-let [check (get by-id (:evidence/check-id row))]
         (let [raw (dissoc row :evidence/observed)
               request (request-id run-id check evidence)
               bound? (= [run-id (:check/case check) (:check/step check) (:check/operation check)
                          (:check/revision check) request :harness :trace-observed :fixture-span]
                         ((juxt :evidence/run :evidence/case :evidence/step :evidence/operation
                                :evidence/revision :evidence/request :evidence/source
                                :evidence/obligation :evidence/provenance) raw))]
           (if-let [verdict (when bound? (span-verdict run-id check request (:evidence/value raw)))]
             (assoc raw :evidence/observed verdict)
             raw))
         row))
     evidence)))

(defn usable [evidence]
  (filterv #(or (not= :trace-observed (:evidence/obligation %))
                (:evidence/observed %))
           evidence))
