(ns autonomous.acceptance.archive
  "Durable receipt publication at the JVM host boundary."
  (:require [autonomous.acceptance.receipt :as receipt]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]))

(def ^:private receipt-query
  '{:find [?body]
    :in [?run]
    :where [[?r :fact/run ?run]
            [?r :fact/kind :receipt]
            [?r :receipt/id ?run]
            [?r :receipt/body ?body]]})

(defn fetch
  "Read a sealed receipt by run identity through the evidence store query port."
  [{:keys [query]} run-id]
  (try
    (let [rows (query receipt-query [run-id])]
      (case (count rows)
        0 (answer/refusal :archive/missing "no receipt is archived for the run" {:run/id run-id})
        1 (let [saved (wire/read-edn (ffirst rows))]
            (if (and (= receipt/receipt-format (:receipt/format saved))
                     (= run-id (:receipt/run saved)))
              (answer/ok saved)
              (answer/refusal :archive/invalid "archived receipt identity disagrees with its row"
                              {:run/id run-id})))
        (answer/refusal :archive/ambiguous "the run has multiple archived receipts"
                        {:run/id run-id})))
    (catch Exception _
      (answer/refusal :archive/read-failed "could not read the archived receipt"
                      {:run/id run-id}))))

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

(defn save!
  "Publish a receipt returned by `receipt/run` and its indexed facts in one write.
   Repeat the same receipt to retry. Reusing the run for a different receipt
   is refused. Share the backing store's lock across host callers.

   Archive ports take `{:lock store :query fn :store-facts! fn}`.
   Query takes [query inputs]. Write takes [run-id facts] and persists them
   atomically or throws."
  [{:keys [lock store-facts!] :as archive} saved]
  (let [run-id (:receipt/run saved)]
    (cond
      (not (and (= receipt/receipt-format (:receipt/format saved)) (some? run-id)))
      (answer/refusal :archive/invalid "archive requires a sealed run receipt"
                      {:run/id run-id})

      (not (and (some? lock) (fn? store-facts!)))
      (answer/refusal :archive/invalid-port "archive requires a shared lock and an atomic write"
                      {:run/id run-id})

      :else
      (locking lock
        (let [existing (fetch archive run-id)]
          (cond
            (= saved (:ok existing))
            existing

            (answer/ok? existing)
            (answer/refusal :archive/run-conflict "a different receipt already owns the run"
                            {:run/id run-id})

            (= :archive/missing (answer/outcome existing))
            (try
              (store-facts! run-id (indexed-facts saved))
              (let [stored (fetch archive run-id)]
                (if (= saved (:ok stored))
                  stored
                  (answer/refusal :archive/write-failed "archived receipt was not confirmed"
                                  {:run/id run-id :archive/outcome (answer/outcome stored)})))
              (catch Exception _
                (answer/refusal :archive/write-failed "could not archive the sealed receipt"
                                {:run/id run-id})))

            :else existing))))))
