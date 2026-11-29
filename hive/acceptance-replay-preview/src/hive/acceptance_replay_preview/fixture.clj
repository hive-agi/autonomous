(ns hive.acceptance-replay-preview.fixture
  "Connect a host-owned fixture observer to a named acceptance target."
  (:require [clojure.string :as str]))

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

(defn- request-token [join row]
  (get join :join/request-token (:evidence/request row)))

(defn trace-port
  "Build the target's :trace port from a collector and Compose evidence functions."
  [collect! trace-joins translate]
  (fn [{:run/keys [id case] :as scope}]
    (let [test-id (str case)
          check (:check/id scope)
          selection {:run id :test-ids [test-id]}]
      (when-let [traces (collect! scope)]
        (vec
         (for [trace traces
               span (:trace/spans trace)
               :let [one-span (assoc trace :trace/spans [span])]
               join (trace-joins [one-span] selection)
               row (:evidence (translate {:fixture/joins [join]} id
                                         {:case->check {test-id check}}))]
           {:trace/id (:evidence/trace-id row)
            :span/id (:span/id span)
            :span/service (:span/service span)
            :span/status (:span/status span)
            :span/run (:evidence/run row)
            :span/case (:join/test-id join)
            :span/check (:evidence/check-id row)
            :span/operation (:evidence/operation row)
            :span/revision (:evidence/revision row)
            :span/request (request-token join row)}))))))

(defn log-port
  "Build the target's :log port from a scoped collector and Compose parsers.
   Only the selected line's attribution fields leave this boundary."
  [collect! log-joins translate]
  (fn [{:run/keys [id case] :as scope}]
    (let [test-id (str case)
          check (:check/id scope)
          selection {:run id :test-ids [test-id]}]
      (when-let [logs (collect! scope)]
        (vec
         (distinct
          (for [[service text] (sort-by key logs)
                line (str/split-lines (str text))
                join (log-joins {service line} selection)
                row (:evidence (translate {:fixture/joins [join]} id
                                          {:case->check {test-id check}}))
                :let [request (request-token join row)]
                :when (= (:request/id scope) request)]
            {:log/service (:evidence/service row)
             :log/run (:evidence/run row)
             :log/case (:join/test-id join)
             :log/check (:evidence/check-id row)
             :log/operation (:evidence/operation row)
             :log/revision (:evidence/revision row)
             :log/request request})))))))
