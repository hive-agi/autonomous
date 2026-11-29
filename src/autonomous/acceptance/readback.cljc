(ns autonomous.acceptance.readback
  "Join a response to database, application-state and rendered observations of its record.
   The same identity comparisons apply when sealing a run and replaying its evidence."
  (:require [autonomous.domain.answer :as answer]))

(def ^:private route-keys [:request/method :request/origin :request/path])

(def browser-view-obligations #{:app-state :rendered})

(defn browser-view? [check]
  (and (:check/readback check)
       (contains? browser-view-obligations (:check/obligation check))))

(defn persistence-check? [check]
  (and (:check/readback check) (not (browser-view? check))))

(defn unchanged-target?
  "Whether a readback compares a protected record before and after a direct request."
  [target]
  (= :before-action (:readback/record-source target)))

(defn- uuid-text? [id]
  (and (string? id)
       (re-matches #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" id)))

(defn- has-target? [target]
  (let [{:readback/keys [record-id record-source version-precision]} target]
    (and (or (nil? version-precision)
             (and (= :browser-response record-source) (= :microseconds version-precision)))
         (case record-source
           :browser-response (and (not (contains? target :readback/version))
                                  (or (not (contains? target :readback/record-id))
                                      (uuid-text? record-id)))
           :before-action (and (some? record-id) (not (contains? target :readback/version)))
           nil (and (some? record-id) (some? (:readback/version target)))
           false))))

(defn target?
  "A joined read requires a concrete route and one record identity source.
   The record can be declared, projected from a response, or read before dispatch.
   A response target may pin the expected UUID and use microsecond precision
   for a storage driver that discards nanoseconds below one microsecond."
  [target route]
  (let [request (:readback/request target)]
    (and (map? target)
         (keyword? (:request/method request))
         (string? (:request/origin request))
         (string? (:request/path request))
         (= [(:route/method route) (:route/path route)]
            [(:request/method request) (:request/path request)])
         (has-target? target))))

(defn- timestamp-parts [version]
  (when (string? version)
    (next (re-matches #"([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})(?:\.([0-9]{1,9}))?Z"
                      version))))

(defn- microsecond-key [[second fraction]]
  [second (subs (str fraction "000000") 0 6)])

(defn- matching-version? [target expected persisted]
  (if (= :microseconds (:readback/version-precision target))
    (let [response (timestamp-parts expected)
          stored (timestamp-parts persisted)]
      (and response stored
           (every? #{\0} (drop 6 (second stored)))
           (= (microsecond-key response) (microsecond-key stored))))
    (= expected persisted)))

(defn- request-record [target browser]
  (if (= :browser-response (:readback/record-source target))
    (let [{:record/keys [id version] :as record} (:response/record browser)
          status (:request/status browser)
          expected-id (:readback/record-id target)]
      (when (and (int? status) (<= 200 status 299)
                 (uuid-text? id)
                 (or (nil? expected-id) (= expected-id id))
                 (timestamp-parts version))
        record))
    {:record/id (:readback/record-id target)
     :record/version (:readback/version target)}))

(defn- record-query [run-id check id]
  {:run/id run-id :step/id (:check/step check) :op/id (:check/operation check)
   :contract/version (:check/revision check) :record/id id})

(defn- before-query [run-id check]
  (assoc (record-query run-id check (get-in check [:check/readback :readback/record-id]))
         :readback/phase :before))

(defn- lookup [run-id check evidence]
  (let [{:readback/keys [request] :as target} (:check/readback check)
        {:check/keys [response case step operation revision]} check
        direct? (unchanged-target? target)
        source (if direct? :api :browser)
        request-key (if direct? :api/request :browser/request)
        matches (filterv #(= (:check/id response) (:evidence/check-id %)) evidence)
        row (first matches)
        observed (get-in row [:evidence/value request-key])
        capture (get-in row [:evidence/value :browser/capture])
        request-id (:request/correlation observed)
        {:record/keys [id version] :as record} (request-record target observed)]
    (when (and record
               (= 1 (count matches))
               (= [run-id case step operation revision source :route-answered :dispatch]
                  ((juxt :evidence/run :evidence/case :evidence/step :evidence/operation
                         :evidence/revision :evidence/source :evidence/obligation
                         :evidence/provenance) row))
               (= :ok (:evidence/observed row))
               (or direct? (and (= 1 (:matching capture)) (= 0 (:dropped capture))))
               (= (:expect/status response) (:request/status observed))
               (= (select-keys request route-keys) (select-keys observed route-keys))
               (some? request-id)
               (= request-id (:evidence/request row)))
      {:query (cond-> (assoc (record-query run-id check id) :request/id request-id)
                direct? (assoc :readback/phase :after))
       :version version})))

(defn- fetch-result [read! check query]
  (try
    (let [result (read! query)]
      (cond
        (nil? result) (answer/ok nil)
        (map? result) (answer/ok (select-keys result [:readback/identity :readback/record]))
        :else (answer/refusal :readback/invalid
                              "readback must return a map or nil"
                              {:check/id (:check/id check)})))
    (catch #?(:clj Exception :cljs :default) _
      (answer/refusal :readback/failed "independent readback raised an exception"
                      {:check/id (:check/id check)}))))

(defn before
  "Collect independent baseline reads before dispatch for protected records.
   The lookup identifies the run and record and carries :readback/phase :before."
  [read! run-id checks]
  (reduce
   (fn [result check]
     (answer/bind
      result
      (fn [snapshots]
        (if (and (fn? read!) (unchanged-target? (:check/readback check)))
          (answer/bind (fetch-result read! check (before-query run-id check))
                       #(answer/ok (assoc snapshots (:check/id check) %)))
          (answer/ok snapshots)))))
   (answer/ok {})
   checks))

(defn- evidence-row [run-id check request-id result]
  {:evidence/id [run-id (:check/id check) request-id]
   :evidence/check-id (:check/id check)
   :evidence/case (:check/case check)
   :evidence/step (:check/step check)
   :evidence/obligation (:check/obligation check)
   :evidence/source :db
   :evidence/provenance :readback
   :evidence/value result})

(defn collect
  "Read independently after a matching browser or direct API response.
   read! returns {:readback/identity lookup :readback/record record-or-nil}.
   A nil result means the instrument was unavailable. A map with an explicit
   nil record means the query found no row. A direct API adapter supplies its
   observed method, origin, path, status and correlation in :api/request
   under :observed/value. The correlation must match :observed/request.
   Protected-record checks carry :readback/phase :after and seal the preceding
   snapshot alongside the result."
  ([read! run-id checks evidence] (collect read! run-id checks evidence {}))
  ([read! run-id checks evidence snapshots]
   (reduce
    (fn [result check]
      (answer/bind
       result
       (fn [rows]
         (let [query (when (:check/readback check) (:query (lookup run-id check evidence)))
               baseline (get snapshots (:check/id check))
               fetched (if (and query (fn? read!))
                         (fetch-result read! check query)
                         (answer/ok nil))]
           (answer/bind
            fetched
            (fn [after]
              (let [snapshot (cond-> after (some? baseline) (assoc :readback/before baseline))]
                (answer/ok
                 (cond-> rows (some? snapshot)
                   (conj (evidence-row run-id check (:request/id query) snapshot)))))))))))
    (answer/ok evidence)
    checks)))

(defn- record-state [query record]
  (when (and (map? record)
             (= (:record/id query) (:record/id record))
             (some? (:record/version record))
             (contains? record :record/value))
    (select-keys record [:record/id :record/version :record/value])))

(defn- unchanged-verdict [run-id check query result record]
  (let [baseline (:readback/before result)
        before (before-query run-id check)]
    (when (= before (:readback/identity baseline))
      (when-let [state (record-state before (:readback/record baseline))]
        (if (nil? record)
          :fail
          (when-let [after (record-state query record)]
            (if (= state after) :ok :fail)))))))

(defn- verdict
  [run-id check {:keys [query version]} {reported :readback/identity record :readback/record :as result}]
  (when (and query (= query reported) (contains? result :readback/record))
    (cond
      (unchanged-target? (:check/readback check))
      (unchanged-verdict run-id check query result record)

      (nil? record) :fail

      (matching-version? (:check/readback check) version
                         (:record/version (record-state query record)))
      (if (= (get-in check [:check/declared :expect/value]) (:record/value record))
        :ok
        :fail))))

(defn- view-verdict [run-id check {:keys [query version]} row]
  (let [view (get-in row [:evidence/value :browser/view])
        record (record-state query view)
        rendered? (= :rendered (:check/obligation check))]
    (when (and query record
               (= [run-id (:check/case check) (:check/step check) (:check/operation check)
                   (:check/revision check) (:check/obligation check) :browser :browser-view]
                  ((juxt :evidence/run :evidence/case :evidence/step :evidence/operation
                         :evidence/revision :evidence/obligation :evidence/source
                         :evidence/provenance) row))
               (= (:request/id query) (:evidence/request row) (:view/correlation view))
               (or (not rendered?) (boolean? (:view/visible? view))))
      (if (and (= version (:record/version record))
               (= (get-in check [:check/declared :expect/value]) (:record/value record))
               (or (not rendered?) (:view/visible? view)))
        :ok
        :fail))))

(defn- verify-db-row [run-id check target unique? row]
  (let [result (:evidence/value row)
        observed (when (and unique? (= :db (:evidence/source row))
                            (= :readback (:evidence/provenance row)))
                   (verdict run-id check target result))
        reported (:readback/identity result)]
    (cond-> (assoc row
                   :evidence/run (:run/id reported)
                   :evidence/operation (:op/id reported)
                   :evidence/step (:step/id reported)
                   :evidence/revision (:contract/version reported)
                   :evidence/request (:request/id reported))
      observed (assoc :evidence/observed observed))))

(defn verify
  "Re-evaluate joined views and database rows from their raw evidence."
  [run-id checks evidence]
  (let [joined (into {} (keep #(when (:check/readback %) [(:check/id %) %])) checks)
        counts (frequencies (map :evidence/check-id evidence))]
    (mapv
     (fn [row]
       (let [id (:evidence/check-id row)]
         (if-let [check (get joined id)]
           (let [target (lookup run-id check evidence)
                 unique? (= 1 (get counts id))
                 row (dissoc row :evidence/observed)]
             (if (browser-view? check)
               (if-let [observed (when unique? (view-verdict run-id check target row))]
                 (assoc row :evidence/observed observed)
                 row)
               (verify-db-row run-id check target unique? row)))
           row)))
     evidence)))

(defn usable
  "Supply only evaluated joined rows to the diagnosis. The receipt retains
   unevaluated readbacks so their raw identity can be inspected."
  [checks evidence]
  (let [joined (into #{} (comp (filter :check/readback) (map :check/id)) checks)]
    (filterv #(or (:evidence/observed %) (not (contains? joined (:evidence/check-id %))))
             evidence)))
