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

(deftest a-mark-anywhere-in-an-entry-is-incomplete-before-the-model-steps
  (let [{:keys [port]} (reference/todo)
        steps   (atom 0)
        strict  (reify machine/MachinePort
                  (-description [_] (machine/-description port))
                  (-model-step [_ op state input]
                    (swap! steps inc)
                    (case (:status state) (:empty :open :done) (machine/-model-step port op state input)))
                  (-transact! [_ decide grant] (machine/-transact! port decide grant))
                  (-evidence [_] (machine/-evidence port)))
        error   (:error (machine/-model-step port :todo/add {:status :empty} {:title :blank}))
        refused {:seq 1 :kind :autonomous/call :tool "todo_add" :args {:title "blank"}
                 :outcome (:type error) :error error}
        after   (:ok (machine/-model-step port :todo/add {:status :empty} {:title :ok}))
        done    {:seq 1 :kind :autonomous/call :tool "todo_add" :args {:title "ok"} :outcome :ok
                 :answer {:operation :todo/add :input {:title :ok} :before {:status :empty} :after after}}
        status  (fn [e] (:status (machine/replay strict {:epoch 1 :seq 1 :entries [e]})))]
    (is (= [:tested :tested] (mapv status [refused done])))
    (reset! steps 0)
    (doseq [mark ["<redacted>" "a long tex<cut>"]
            [entry path] [[done [:answer :before]] [done [:answer :before :status]] [done [:answer :after]]
                          [done [:args]] [done [:args :title]] [done [:answer :input :title]]
                          [refused [:error :message]] [refused [:error :type]]
                          [refused [:error :data :before]] [refused [:error :data :before :status]]
                          [refused [:error :data :after :status]] [done [:caller]]]]
      (is (= :incomplete (status (assoc-in entry path mark))) (pr-str path mark)))
    (is (= :incomplete (status (-> done (assoc-in [:answer :before :status] "<redacted>")
                                   (assoc-in [:answer :after :status] "<redacted>")))))
    (is (= :incomplete (status (assoc-in done [:answer :before "k<cut>"] 1))) "a mark in a key counts")
    (is (= 0 @steps) "the model was never asked about a marked entry")
    (is (= :incomplete (status (assoc-in done [:answer :before] nil))) "no state is no evidence")
    (is (= :incomplete (status (assoc-in refused [:error :data :before] nil))))))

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
