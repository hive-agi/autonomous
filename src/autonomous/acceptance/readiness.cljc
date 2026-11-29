(ns autonomous.acceptance.readiness
  "Plan-bound readiness measurements from a per-run fixture port.")

(defn check? [check]
  (= :fixture-ready (:check/obligation check)))

(defn fixture-pin? [pin]
  (when (map? pin)
    (let [{:fixture/keys [id fingerprint services]} pin]
      (and (= #{:fixture/id :fixture/fingerprint :fixture/services} (set (keys pin)))
           (string? id) (seq id)
           (string? fingerprint) (re-matches #"sha256:[0-9a-f]{64}" fingerprint)
           (vector? services) (seq services)
           (every? #(and (string? %) (seq %)) services)
           (= services (vec (distinct services)))))))

(defn sample
  "Keep the identity and readiness report without unrelated fixture telemetry."
  [measurement]
  (when (map? measurement)
    (select-keys measurement [:fixture/run :fixture/case :fixture/identity
                              :fixture/plan-valid? :fixture/observed-at
                              :fixture/readiness :fixture/refusals])))

(defn measured-value
  "Read readiness only from the pinned, observed fixture for this run and case."
  [run-id check measurement]
  (when (map? measurement)
    (let [{:fixture/keys [run case identity plan-valid? observed-at readiness refusals]}
          measurement
          pin (:check/fixture check)]
      (when (and (= run-id run)
                 (= (:check/case check) case)
                 (true? plan-valid?)
                 (integer? observed-at) (pos? observed-at)
                 (or (nil? refusals) (and (sequential? refusals) (empty? refusals)))
                 (map? identity)
                 (map? readiness)
                 (= (select-keys pin [:fixture/id :fixture/fingerprint])
                    (select-keys identity [:fixture/id :fixture/fingerprint])))
        (let [{:readiness/keys [ready? required not-ready]} readiness]
          (when (and (= (:fixture/services pin) required)
                     (map? not-ready)
                     (every? (set required) (keys not-ready))
                     (every? map? (vals not-ready))
                     (boolean? ready?)
                     (= ready? (empty? not-ready)))
            {:expect/ready ready?}))))))
