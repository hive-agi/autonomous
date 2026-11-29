(ns autonomous.acceptance.readback
  "Join a browser response to an independent persisted read of the declared
   record. The host owns the query. This namespace owns the identity comparison
   and applies it both when sealing a run and when replaying its evidence."
  (:require [autonomous.domain.answer :as answer]))

(def ^:private route-keys [:request/method :request/origin :request/path])

(defn- has-target? [target]
  (case (:readback/record-source target)
    :browser-response (not-any? #(contains? target %) [:readback/record-id :readback/version])
    nil (and (some? (:readback/record-id target)) (some? (:readback/version target)))
    false))

(defn target?
  "A joined read requires a concrete request and one record identity source.
   The record can be declared up front or projected from the browser response."
  [target route]
  (let [request (:readback/request target)]
    (and (map? target)
         (keyword? (:request/method request))
         (string? (:request/origin request))
         (string? (:request/path request))
         (= [(:route/method route) (:route/path route)]
            [(:request/method request) (:request/path request)])
         (has-target? target))))

(defn- request-record [target browser]
  (if (= :browser-response (:readback/record-source target))
    (let [{:record/keys [id version] :as record} (:response/record browser)
          status (:request/status browser)]
      (when (and (int? status) (<= 200 status 299)
                 (string? id)
                 (re-matches #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" id)
                 (string? version)
                 (re-matches #"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,9})?Z" version))
        record))
    {:record/id (:readback/record-id target)
     :record/version (:readback/version target)}))

(defn- lookup [run-id check evidence]
  (let [{:readback/keys [request] :as target} (:check/readback check)
        {:check/keys [response step operation revision]} check
        matches (filterv #(= (:check/id response) (:evidence/check-id %)) evidence)
        row (first matches)
        browser (get-in row [:evidence/value :browser/request])
        capture (get-in row [:evidence/value :browser/capture])
        request-id (:request/correlation browser)
        {:record/keys [id version] :as record} (request-record target browser)]
    (when (and record
               (= 1 (count matches))
               (= [run-id step operation revision :browser :route-answered]
                  ((juxt :evidence/run :evidence/step :evidence/operation
                         :evidence/revision :evidence/source :evidence/obligation) row))
               (= :ok (:evidence/observed row))
               (= 1 (:matching capture))
               (= 0 (:dropped capture))
               (= (:expect/status response) (:request/status browser))
               (= (select-keys request route-keys) (select-keys browser route-keys))
               (some? request-id)
               (= request-id (:evidence/request row)))
      {:query {:run/id run-id :step/id step :op/id operation :contract/version revision
               :request/id request-id :record/id id}
       :version version})))

(defn- fetch-row [read! check query]
  (try
    (if-let [result (read! query)]
      (if (map? result)
        (answer/ok
         {:evidence/id [(:run/id query) (:check/id check) (:request/id query)]
          :evidence/check-id (:check/id check)
          :evidence/case (:check/case check)
          :evidence/step (:check/step check)
          :evidence/obligation (:check/obligation check)
          :evidence/source :db
          :evidence/provenance :readback
          :evidence/value (select-keys result [:readback/identity :readback/record])})
        (answer/refusal :readback/invalid
                        "readback must return a map or nil"
                        {:check/id (:check/id check)}))
      (answer/ok nil))
    (catch #?(:clj Exception :cljs :default) _
      (answer/refusal :readback/failed "independent readback raised an exception"
                      {:check/id (:check/id check)}))))

(defn collect
  "Call read! once for each joined check with a matching browser response.
   The lookup includes the run, step, operation, revision, request id and record
   key. read! returns {:readback/identity lookup :readback/record record-or-nil}
   from an independent query. A nil result means the instrument was unavailable.
   A map with an explicit nil record means the query found no row."
  [read! run-id checks evidence]
  (reduce
   (fn [result check]
     (answer/bind
      result
      (fn [rows]
        (if-let [query (and (:check/readback check) (fn? read!)
                            (:query (lookup run-id check evidence)))]
          (answer/bind (fetch-row read! check query)
                       #(answer/ok (cond-> rows (some? %) (conj %))))
          (answer/ok rows)))))
   (answer/ok evidence)
   checks))

(defn- verdict
  [check {:keys [query version]} {reported :readback/identity record :readback/record :as result}]
  (when (and query (= query reported) (contains? result :readback/record))
    (cond
      (nil? record) :fail
      (and (map? record)
           (= (:record/id query) (:record/id record))
           (= version (:record/version record))
           (contains? record :record/value))
      (if (= (get-in check [:check/declared :expect/value]) (:record/value record))
        :ok
        :fail))))

(defn verify
  "Recheck raw joined rows. Keep unusable observations for inspection without
   awarding a verdict. Normalize valid claims from the reported identity."
  [run-id checks evidence]
  (let [joined (into {} (keep #(when (:check/readback %) [(:check/id %) %])) checks)
        counts (frequencies (map :evidence/check-id evidence))]
    (mapv
     (fn [row]
       (let [id (:evidence/check-id row)]
         (if-let [check (get joined id)]
           (let [target (lookup run-id check evidence)
                 result (:evidence/value row)
                 observed (when (and (= 1 (get counts id))
                                     (= :db (:evidence/source row))
                                     (= :readback (:evidence/provenance row)))
                            (verdict check target result))
                 reported (:readback/identity result)]
             (cond-> (assoc (dissoc row :evidence/observed)
                            :evidence/run (:run/id reported)
                            :evidence/operation (:op/id reported)
                            :evidence/step (:step/id reported)
                            :evidence/revision (:contract/version reported)
                            :evidence/request (:request/id reported))
               observed (assoc :evidence/observed observed)))
           row)))
     evidence)))

(defn usable
  "Supply only evaluated joined rows to the diagnosis. The receipt retains
   unevaluated readbacks so their raw identity can be inspected."
  [checks evidence]
  (let [joined (into #{} (comp (filter :check/readback) (map :check/id)) checks)]
    (filterv #(or (:evidence/observed %) (not (contains? joined (:evidence/check-id %))))
             evidence)))
