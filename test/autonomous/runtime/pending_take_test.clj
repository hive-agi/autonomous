(ns autonomous.runtime.pending-take-test
  "A settled result is delivered exactly once.

   `take-settled!` used to read the parked entry and remove it in two steps,
   so two polls arriving together could both receive the answer. The check
   and the removal are now one swap. The race test starts every taker on one
   latch and repeats over many rounds; the sequential tests pin the contract a
   single caller sees."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.runtime.registry :as registry]
            [clojure.test :refer [deftest is testing]])
  (:import (java.util.concurrent Callable CountDownLatch ExecutorService Executors TimeUnit)))

(def ^:private takers 16)
(def ^:private rounds 300)

(defn- settled-id!
  "Park a result in `rt` and settle it with Ok `value`; its id."
  [rt value]
  (registry/with-instance rt
    #(let [id (registry/park!)]
       (registry/settle! id (answer/ok value))
       id)))

(defn- race
  "Answers of `takers` threads calling take-settled! on `id` in `rt`, all
   released by one latch."
  [^ExecutorService pool rt id]
  (let [ready (CountDownLatch. takers)
        go    (CountDownLatch. 1)
        ;; Hinted, so submit takes the Callable overload and the future
        ;; carries the answer; a bare fn is also a Runnable, whose future is nil.
        ^Callable taker (fn []
                          (.countDown ready)
                          (.await go)
                          (registry/with-instance rt #(registry/take-settled! id)))
        tasks (mapv (fn [_] (.submit pool taker)) (range takers))]
    (.await ready 10 TimeUnit/SECONDS)
    (.countDown go)
    (mapv #(.get ^java.util.concurrent.Future % 10 TimeUnit/SECONDS) tasks)))

(deftest concurrent-takers-get-a-settled-answer-exactly-once
  (let [pool (Executors/newFixedThreadPool takers)]
    (try
      (let [rt       (registry/make-runtime)
            outcomes (mapv (fn [round]
                             (let [answers (race pool rt (settled-id! rt {:round round}))]
                               {:delivered (count (filter answer/ok? answers))
                                :refused   (count (filter answer/refused? answers))
                                :payloads  (into #{} (comp (filter answer/ok?) (map :ok)) answers)
                                :refusals  (into #{} (comp (filter answer/refused?)
                                                           (map #(get-in % [:error :type])))
                                                 answers)
                                :round     round}))
                           (range rounds))]
        (testing "every taker answered"
          (is (every? #(= takers (+ (:delivered %) (:refused %))) outcomes)))
        (testing "one taker per round receives the answer"
          (is (= [] (remove #(= 1 (:delivered %)) outcomes))))
        (testing "and it is that round's answer"
          (is (every? #(= #{{:round (:round %)}} (:payloads %)) outcomes)))
        (testing "every other taker is told the result is gone"
          (is (every? #(= #{:unknown-pending} (:refusals %)) outcomes)))
        (testing "nothing is left parked"
          (is (= {} (:pending (registry/-snapshot rt))))))
      (finally
        (.shutdownNow pool)))))

(deftest a-single-caller-sees-pending-then-the-answer-then-nothing
  (let [rt   (registry/make-runtime)
        take #(registry/with-instance rt (fn [] (registry/take-settled! %)))
        id   (registry/with-instance rt #(registry/park!))]
    (testing "a running result stays parked however often it is polled"
      (is (= (answer/pending id) (take id)))
      (is (= (answer/pending id) (take id)))
      (is (= :pending (get-in (registry/-snapshot rt) [:pending id :status]))))
    (registry/with-instance rt #(registry/settle! id (answer/ok :done)))
    (testing "the settled answer is taken once"
      (is (= (answer/ok :done) (take id)))
      (is (= :unknown-pending (get-in (take id) [:error :type]))))
    (testing "an id never parked is unknown, and taking it changes nothing"
      (let [before (registry/-snapshot rt)]
        (is (= :unknown-pending (get-in (take "p999") [:error :type])))
        (is (= before (registry/-snapshot rt)))))))

(deftest taking-one-result-leaves-the-others-parked
  (let [rt (registry/make-runtime)
        a  (settled-id! rt :a)
        b  (settled-id! rt :b)]
    (is (= (answer/ok :a) (registry/with-instance rt #(registry/take-settled! a))))
    (is (= #{b} (set (keys (:pending (registry/-snapshot rt))))))
    (is (= (answer/ok :b) (registry/with-instance rt #(registry/take-settled! b))))))
