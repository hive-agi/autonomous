(ns hive.acceptance-replay-preview.fixture
  "Connect a host-owned fixture observer to a named acceptance target.")

(defn readiness-port
  "Build the target's :readiness port. The host supplies its pinned fixture
   plan, Compose observation function, and a fresh engine health query.
   A successful query may return an empty health map for a missing service."
  [fixture observe health!]
  (fn [{:run/keys [id case] :as request}]
    (let [health (health! request)]
      (when (map? health)
        (let [observed (observe fixture {:run id :health health})]
          (when (map? observed)
            (merge {:fixture/run id :fixture/case case} observed)))))))
