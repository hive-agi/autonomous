(ns autonomous.specified-machine-test
  (:require [autonomous.domain.answer :as answer]
            [autonomous.specified-machine :as machine]
            [autonomous.specified-machine.reference :as reference]
            [autonomous.specified-machine.contract :as contract]
            [autonomous.spi :as spi]
            [clojure.test :refer [deftest is]]))

(deftest reference-implementation-satisfies-the-port-contract
  (contract/run-contract! reference/todo))

(deftest a-cut-or-masked-refusal-never-replays-as-tested
  (let [{:keys [port]} (reference/todo)
        error  (:error (machine/-model-step port :todo/add {:status :empty} {:title :blank}))
        entry  {:seq 1 :kind :autonomous/call :tool "todo_add" :args {:title "blank"}
                :outcome (:type error) :error error}
        status (fn [e] (:status (machine/replay port {:epoch 1 :seq 1 :entries [e]})))]
    (is (= :tested (status entry)) "the whole refusal replays")
    (is (= :incomplete (status (assoc entry :error/truncated? true))))
    (is (= :incomplete (status (assoc entry :error "<redacted>"))))
    (is (= :incomplete (status (assoc-in entry [:error :data] "<redacted>"))))))

(deftest invalid-description-refuses-before-surface-install
  (let [{:keys [port]} (reference/todo)
        missing (reify machine/MachinePort
                  (-description [_] {:id :todo/list :operations {}})
                  (-model-step [_ _ _ _] (answer/ok {}))
                  (-transact! [_ _ _] (answer/ok {}))
                  (-evidence [_] {:currency :missing}))]
    (is (= :specified-machine/invalid-description
           (get-in (spi/derive-surface :specified-machine/source missing {})
                   [:error :type])))
    (is (= :current (:currency (machine/-evidence
                               (reify machine/MachinePort
                                 (-description [_] (machine/-description port))
                                 (-model-step [_ op state input]
                                   (machine/-model-step port op state input))
                                 (-transact! [_ decide grant]
                                   (machine/-transact! port decide grant))
                                 (-evidence [_] {:currency :current :assurance {:todo/add :tested}}))))))))
