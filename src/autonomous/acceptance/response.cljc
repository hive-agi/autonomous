(ns autonomous.acceptance.response
  "Identify one observed response for a check's pinned request.")

(def ^:private route-keys [:request/method :request/origin :request/path])

(defn target? [request route]
  (and (keyword? (:request/method request))
       (string? (:request/origin request))
       (string? (:request/path request))
       (= [(:route/method route) (:route/path route)]
          [(:request/method request) (:request/path request)])))

(defn matching
  "Return the one correlated response witnessed by the app adapter."
  [run-id check target source evidence]
  (let [{:check/keys [response step operation revision]} check
        request-key (case source :api :api/request :browser :browser/request nil)
        matches (filterv #(= (:check/id response) (:evidence/check-id %)) evidence)
        row (first matches)
        request (get-in row [:evidence/value request-key])
        capture (get-in row [:evidence/value :browser/capture])
        request-id (:request/correlation request)]
    (when (and request-key (map? request)
               (= 1 (count matches))
               (= [run-id (:check/case check) step operation revision source :route-answered :dispatch]
                  ((juxt :evidence/run :evidence/case :evidence/step :evidence/operation
                         :evidence/revision :evidence/source :evidence/obligation
                         :evidence/provenance) row))
               (= :ok (:evidence/observed row))
               (or (= :api source) (and (= 1 (:matching capture)) (= 0 (:dropped capture))))
               (= (:expect/status response) (:request/status request))
               (= (select-keys target route-keys) (select-keys request route-keys))
               (some? request-id)
               (= request-id (:evidence/request row)))
      request)))
