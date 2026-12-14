(ns autonomous.specified-machine.reference
  "A small independent reference MachinePort: an unproven finite todo flow."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.specified-machine :as machine]))

(defn todo
  "A fresh host with state, write count and its MachinePort."
  []
  (let [state (atom {:status :empty})
        writes (atom 0)
        operations
        {:todo/add {:description "Add one valid item"
                    :input [:map {:closed true} [:title [:enum :ok :blank]]]}
         :todo/finish {:description "Finish the open item"
                       :input [:map {:closed true}]}}
        port
        (reify machine/MachinePort
          (-description [_]
            {:id :todo/list :operations operations})
          (-model-step [_ operation before input]
            (let [status (:status before)
                  after (case operation
                          :todo/add (when (and (= status :empty) (= (:title input) :ok))
                                      {:status :open})
                          :todo/finish (when (= status :open) {:status :done})
                          nil)
                  why (cond (= :blank (:title input)) :todo/blank
                            (= operation :todo/finish) :todo/not-open
                            (not= :empty status) :todo/already-added
                            :else :todo/unavailable)]
              (if after
                (answer/ok after)
                (answer/refusal why (str "transition refused: " (name why))
                                {:operation operation :before before :after before :input input}))))
          (-transact! [_ decide _grant]
            (loop []
              (let [before @state
                    decision (decide before)]
                (if (answer/refused? decision)
                  decision
                  (let [after (:ok decision)
                        effects {:db after}]
                    (if (compare-and-set! state before (:db effects))
                      (do (swap! writes inc)
                          (answer/ok {:before before :after (:db effects)
                                      :result {:accepted true :effects (keys effects)}}))
                      (recur)))))))
          (-evidence [_] {:currency :missing :assurance {}}))]
    {:port port :state state :writes writes}))
