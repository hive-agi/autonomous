(ns autonomous.acceptance.response-evidence
  "Collect and replay observations tied to a dispatched response."
  (:require [autonomous.acceptance.response :as response]))

(defn target? [target route request-key service-key]
  (and (map? target)
       (= #{request-key service-key} (set (keys target)))
       (string? (get target service-key))
       (seq (get target service-key))
       (response/target? (get target request-key) route)
       (seq (get-in target [request-key :request/origin]))))

(defn- request-id [{:keys [target-path]} run-id check evidence]
  (:request/correlation
   (response/matching run-id check (get-in check target-path)
                      (:check/response-source check) evidence)))

(defn- samples [observe scope sample-keys]
  (when (fn? observe)
    (try
      (let [rows (observe scope)]
        (when (sequential? rows)
          (into [] (comp (filter map?) (map #(select-keys % sample-keys))) rows)))
      (catch #?(:clj Exception :cljs :default) _ nil))))

(defn- context [run-id {:check/keys [case id step operation revision]} request]
  {:run/id run-id :run/case case :check/id id
   :step/id step :op/id operation :contract/version revision :request/id request})

(defn- binding-row [{:keys [source obligation provenance]} run-id
                    {:check/keys [id case step operation revision]} request]
  {:evidence/run run-id :evidence/check-id id :evidence/case case
   :evidence/step step :evidence/operation operation :evidence/revision revision
   :evidence/request request :evidence/source source
   :evidence/obligation obligation :evidence/provenance provenance})

(defn collect
  "Collect projections only after matching the actual response."
  [{:keys [obligation sample-keys] :as spec} observe run-id checks evidence]
  (into evidence
        (comp
         (filter #(= obligation (:check/obligation %)))
         (keep (fn [check]
                 (when-let [request (request-id spec run-id check evidence)]
                   (when-let [rows (samples observe (context run-id check request) sample-keys)]
                     (assoc (binding-row spec run-id check request)
                            :evidence/id [run-id (:check/id check)]
                            :evidence/value rows))))))
        checks))

(defn verify
  "Derive verdicts from the bound projections, including on replay."
  [{:keys [obligation verdict] :as spec} run-id checks evidence]
  (let [by-id (into {} (comp (filter #(= obligation (:check/obligation %)))
                            (map (juxt :check/id identity))) checks)]
    (mapv (fn [row]
            (if-let [check (get by-id (:evidence/check-id row))]
              (let [raw (dissoc row :evidence/observed)
                    request (request-id spec run-id check evidence)
                    binding (binding-row spec run-id check request)]
                (if-let [result (when (and request (= binding (select-keys raw (keys binding))))
                                  (verdict run-id check request (:evidence/value raw)))]
                  (assoc raw :evidence/observed result)
                  raw))
              (if (= obligation (:evidence/obligation row))
                (dissoc row :evidence/observed)
                row)))
          evidence)))

(defn usable [obligation evidence]
  (filterv #(or (not= obligation (:evidence/obligation %)) (:evidence/observed %))
           evidence))
