(ns autonomous.acceptance.archive-model-test
  "TLC safety for one run ID and two host mounts sharing a store lock.

   The durable slot survives a restart. Its receipt and index commit together.
   The host may lose a write response or fail to confirm it. No recovery,
   distributed store lock, or eventual receipt publication is assumed."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-recife.core :as recife]
            [recife.core :as r]
            [recife.helpers :as rh]))

(defn- replay-outcome [slot]
  (case slot
    :unused :missing
    :reserved :incomplete
    :sealed :receipt))

(defn- archive-step [{:keys [action host] :as state}]
  (let [phase (::phase state)
        owner? (= host (::owner state))
        fault (::fault state)]
    (or
     (case action
       :begin
       (when (and (= :idle phase) (= :unused (::slot state)))
         (assoc state ::phase :reserving ::owner host ::answer :none
                ::write-ack :none ::replay :none))

       :persist-reservation
       (when (and owner? (= :reserving phase))
         (assoc state ::phase :confirming ::slot :reserved))

       :miss-reservation
       (when (and owner? (= :reserving phase))
         (assoc state ::phase :idle ::owner :none ::answer :reservation-failed))

       :confirm-reservation
       (when (and owner? (= :confirming phase))
         (assoc state ::phase :admitted))

       :miss-reservation-read
       (when (and owner? (= :confirming phase))
         (assoc state ::phase :idle ::owner :none ::answer :reservation-failed))

       :dispatch
       (when (and owner? (or (= :admitted phase)
                             (and (= :dispatch-too-early fault) (= :reserving phase))))
         (-> state
             (assoc ::phase :dispatched ::unconfirmed-dispatch?
                    (not (and (= :admitted phase) (= :reserved (::slot state)))))
             (update ::dispatches inc)))

       (:publish :publish-lost-ack)
       (when (and owner? (= :dispatched phase))
         (assoc state ::phase :confirming-result ::slot :sealed
                ::indexed? (not= :split-publication fault)
                ::write-ack (if (= :publish action) :received :lost)))

       :miss-publication
       (when (and owner? (= :dispatched phase))
         (assoc state ::phase :idle ::owner :none
                ::answer (if (= :trust-failed-write fault) :saved :incomplete)))

       :confirm-publication
       (when (and owner? (= :confirming-result phase))
         (assoc state ::phase :idle ::owner :none ::answer :saved))

       :miss-publication-read
       (when (and owner? (= :confirming-result phase))
         (assoc state ::phase :idle ::owner :none ::answer :incomplete))

       :restart
       (cond-> (assoc state ::phase :idle ::owner :none ::answer :none
                      ::replay :none ::write-ack :none)
         (pos? (::dispatches state)) (assoc ::restarted-after-dispatch? true)
         (and (= :drop-claim-on-restart fault) (= :reserved (::slot state)))
         (assoc ::slot :unused))

       :replay
       (when (= :idle phase)
         (assoc state ::replay (replay-outcome (::slot state)))))
     state)))

(r/defproc archive-lifecycle
  {:procs #{:storage-boundary} :local {:pc ::step}}
  {[::step {:host #{:host-a :host-b}
            :action #{:begin :persist-reservation :miss-reservation :confirm-reservation
                      :miss-reservation-read :dispatch :publish :publish-lost-ack
                      :miss-publication :confirm-publication :miss-publication-read
                      :restart :replay}}]
   archive-step})

(rh/definvariant dispatch-has-confirmed-claim [state]
  (not (::unconfirmed-dispatch? state)))

(rh/definvariant run-dispatches-at-most-once [state]
  (<= (::dispatches state) 1))

(rh/definvariant archive-success-has-durable-receipt [state]
  (and (= (= :sealed (::slot state)) (::indexed? state))
       (or (not= :saved (::answer state)) (= :sealed (::slot state)))))

(rh/definvariant cannot-confirm-a-lost-ack [state]
  (not (and (= :lost (::write-ack state)) (= :saved (::answer state)))))

(rh/definvariant cannot-replay-an-unfinished-claim-after-restart [state]
  (not (and (::restarted-after-dispatch? state) (= 1 (::dispatches state))
            (= :incomplete (::replay state)))))

(rh/definvariant cannot-report-incomplete-after-durable-commit [state]
  (not (and (= :incomplete (::answer state)) (= :sealed (::slot state))
            (= :receipt (::replay state)))))

(defn- model [fault checks]
  {:name ::archive-lifecycle-model
   :init-state {::fault fault ::phase :idle ::owner :none ::slot :unused
                ::answer :none ::write-ack :none ::replay :none ::indexed? false
                ::restarted-after-dispatch? false ::unconfirmed-dispatch? false ::dispatches 0}
   :components (into [archive-lifecycle] (map first) checks)
   :safety (mapv second checks)})

(def ^:private safety-checks
  [[dispatch-has-confirmed-claim "dispatch-has-confirmed-claim"]
   [run-dispatches-at-most-once "run-dispatches-at-most-once"]
   [archive-success-has-durable-receipt "archive-success-has-durable-receipt"]])

(defn- counterexample [fault check]
  (let [result (recife/check! (model fault [check]))
        trace (get-in result [:details :counterexample])]
    (is (= :fail (:status result)) (pr-str result))
    (is (= :safety (:violation-type trace)) (pr-str result))
    (last (:states trace))))

(deftest durable-run-safety-and-reachable-crash-outcomes
  (let [result (recife/check! (model :none safety-checks))]
    (is (= :ok (:status result)) (pr-str result))
    (is (pos? (get-in result [:details :distinct-states] 0))))
  (let [state (counterexample :none [cannot-confirm-a-lost-ack "cannot-confirm-a-lost-ack"])]
    (is (= [:lost :saved :sealed true]
           ((juxt ::write-ack ::answer ::slot ::indexed?) state))))
  (let [state (counterexample :none [cannot-replay-an-unfinished-claim-after-restart
                                     "cannot-replay-an-unfinished-claim-after-restart"])]
    (is (= [true 1 :reserved :incomplete false]
           ((juxt ::restarted-after-dispatch? ::dispatches ::slot ::replay ::indexed?) state))))
  (let [state (counterexample :none [cannot-report-incomplete-after-durable-commit
                                     "cannot-report-incomplete-after-durable-commit"])]
    (is (= [:incomplete :sealed :receipt true]
           ((juxt ::answer ::slot ::replay ::indexed?) state)))))

(deftest archive-protocol-mutations-have-counterexamples
  (testing "dispatch before confirming the reservation"
    (let [state (counterexample :dispatch-too-early (nth safety-checks 0))]
      (is (= [1 :unused true]
             ((juxt ::dispatches ::slot ::unconfirmed-dispatch?) state)))))
  (testing "restarting drops an unfinished reservation"
    (let [state (counterexample :drop-claim-on-restart (nth safety-checks 1))]
      (is (= [true 2] ((juxt ::restarted-after-dispatch? ::dispatches) state)))))
  (testing "reporting a receipt saved after a failed publication"
    (let [state (counterexample :trust-failed-write (nth safety-checks 2))]
      (is (= [:saved :reserved false] ((juxt ::answer ::slot ::indexed?) state)))))
  (testing "a receipt commits without its indexes"
    (let [state (counterexample :split-publication (nth safety-checks 2))]
      (is (= [:sealed false] ((juxt ::slot ::indexed?) state))))))
