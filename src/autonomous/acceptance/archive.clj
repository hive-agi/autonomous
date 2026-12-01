(ns autonomous.acceptance.archive
  "Durable run reservations and receipt publication at the JVM host boundary."
  (:require [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]))

(def ^:private receipt-query
  '{:find [?r]
    :in [?run]
    :where [[?r :fact/run ?run]
            [?r :fact/kind :receipt]
            [?r :receipt/id ?run]]})

(def ^:private receipt-attributes
  [:receipt/id :receipt/case :receipt/verdict :receipt/body :receipt/claim :receipt/pin])

(defn archive-port?
  "A query and atomic writer with a lock shared by hosts using this store.
   Query takes [query inputs] and returns matching fact rows. Write takes
   [run-id facts] and commits the batch atomically."
  [{:keys [lock query store-facts!]}]
  (and (some? lock) (fn? query) (fn? store-facts!)))

(defn- refusal [type message run-id]
  (answer/refusal type message {:run/id run-id}))

(defn- lookup [{:keys [query]} run-id]
  (try
    (let [rows (query receipt-query [run-id])]
      (case (count rows)
        0 (refusal :archive/missing "no archived run with this identity" run-id)
        1 (answer/ok (select-keys (ffirst rows) receipt-attributes))
        (refusal :archive/ambiguous "the run has multiple archived rows" run-id)))
    (catch Exception _
      (refusal :archive/read-failed "could not read the archived run" run-id))))

(defn- read-receipt [row run-id]
  (cond
    (:receipt/body row)
    (try
      (let [saved (wire/read-edn (:receipt/body row))]
        (if (and (= receipt/receipt-format (:receipt/format saved))
                 (= run-id (:receipt/run saved)))
          (answer/ok saved)
          (refusal :archive/invalid "archived receipt identity disagrees with its row" run-id)))
      (catch Exception _
        (refusal :archive/invalid "archived receipt body is invalid" run-id)))

    (:receipt/claim row)
    (refusal :archive/run-incomplete "the run has a reservation without a sealed receipt" run-id)

    :else
    (refusal :archive/invalid "archived run row is invalid" run-id)))

(defn fetch
  "Read a sealed receipt by run identity through the evidence store query port."
  [archive run-id]
  (answer/bind (lookup archive run-id) #(read-receipt % run-id)))

(defn- write-confirmed! [{:keys [store-facts!] :as archive} row facts]
  (let [run-id (:receipt/id row)]
    ;; The transport can fail after committing. Confirmation decides the outcome.
    (try (store-facts! run-id facts) (catch Exception _ nil))
    (let [confirmed (lookup archive run-id)]
      (if (= row (:ok confirmed))
        confirmed
        (answer/refusal :archive/write-failed "the archive write could not be confirmed"
                        {:run/id run-id :archive/outcome (answer/outcome confirmed)})))))

(defn reserve!
  "Claim a run ID durably before dispatch. Share the backing store's lock across
   host callers. A reserved ID remains consumed until it has a sealed receipt."
  [{:keys [lock] :as archive} {:keys [plan] :run/keys [id case]}]
  (cond
    (not (and (some? id) (some? case) (map? plan)))
    (refusal :archive/invalid-reservation "a reservation requires a run, case and plan" id)

    (not (archive-port? archive))
    (refusal :archive/invalid-port "archive requires a shared lock, query and atomic write" id)

    :else
    (locking lock
      (let [existing (lookup archive id)]
        (cond
          (answer/ok? existing)
          (refusal :archive/run-id-used "the durable store already recorded this run ID" id)

          (= :archive/missing (answer/outcome existing))
          (let [claim {:receipt/id id :receipt/case case :receipt/pin (receipt/pin plan)
                       :receipt/claim (str (random-uuid))}]
            (write-confirmed! archive claim [claim]))

          :else existing)))))

(defn- indexed-facts [saved]
  (let [run-id (:receipt/run saved)
        envelope {:receipt/id run-id
                  :receipt/case (:receipt/case saved)
                  :receipt/verdict (:receipt/verdict saved)
                  :receipt/body (wire/print-edn saved)}
        facts (concat [envelope] (:receipt/checks saved)
                      (:receipt/observations saved) (:receipt/sensors saved))]
    ;; Datahike cannot index nil attributes. The sealed body preserves them.
    (mapv #(into {} (remove (comp nil? val)) %) facts)))

(defn- write-receipt! [archive saved]
  (let [facts (indexed-facts saved)]
    (answer/bind (write-confirmed! archive (first facts) facts)
                 (fn [_] (answer/ok saved)))))

(defn save!
  "Publish a sealed receipt and its evidence atomically. Supply the claim for
   a reserved run. Repeating an identical completed receipt is idempotent."
  ([archive saved] (save! archive nil saved))
  ([{:keys [lock] :as archive} claim saved]
   (let [run-id (:receipt/run saved)]
     (cond
       (not (and (= receipt/receipt-format (:receipt/format saved)) (some? run-id)))
       (refusal :archive/invalid "archive requires a sealed run receipt" run-id)

       (not (archive-port? archive))
       (refusal :archive/invalid-port "archive requires a shared lock, query and atomic write" run-id)

       :else
       (locking lock
         (let [found (lookup archive run-id)
               row (:ok found)]
           (cond
             (:receipt/body row)
             (answer/bind (read-receipt row run-id)
                          (fn [existing]
                            (if (= saved existing)
                              (answer/ok saved)
                              (refusal :archive/run-conflict
                                       "a different receipt already owns the run" run-id))))

             (:receipt/claim row)
             (if (and (= claim row)
                      (= (:receipt/pin row) (:receipt/pin saved))
                      (= (:receipt/case row) (:receipt/case saved)))
               (write-receipt! archive saved)
               (refusal :archive/claim-mismatch "the receipt must match the run reservation" run-id))

             (answer/ok? found)
             (refusal :archive/invalid "archived run row is invalid" run-id)

             (= :archive/missing (answer/outcome found))
             (if claim
               (refusal :archive/claim-missing "the run reservation is missing" run-id)
               (write-receipt! archive saved))

             :else found)))))))
