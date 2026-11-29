(ns autonomous.acceptance.denial-model-test
  "Bounded refusal law checked by TLC.

   Other records can change while the request runs. The protected record is
   reserved for this case, and its snapshot includes effects for that record."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-recife.core :as recife]
            [recife.core :as r]
            [recife.helpers :as rh]))

(defn- attempt [state]
  (case (::phase state)
    :requested
    (assoc state ::phase :observed-before ::before (::protected state))

    :observed-before
    (let [state (cond-> state
                  (= :emit-effect (::fault state)) (update-in [::protected :effects] inc)
                  (= :bump-version (::fault state)) (update-in [::protected :version] inc))]
      (r/done (assoc state ::phase :answered ::status 403)))

    (r/done state)))

(r/defproc denied-request
  {:procs #{:agent} :local {:pc ::attempt}}
  {::attempt attempt})

(r/defproc unrelated-writer
  {:procs #{:other} :local {:pc ::update-other}}
  {::update-other (fn [state] (update state ::other-record-updated? not))})

(rh/definvariant refusal-preserves-protected-state [state]
  (or (not= 403 (::status state))
      (= (::before state) (::protected state))))

(rh/definvariant refusal-never-answers [state]
  (not= 403 (::status state)))

(defn- model [fault invariant invariant-name]
  {:name ::denied-write
   :init-state {::phase :requested ::status 0 ::fault fault ::before {}
                ::protected {:id :catalog/group-1 :version 4 :value :original :effects 0}
                ::other-record-updated? false}
   :components [denied-request unrelated-writer invariant]
   :safety [invariant-name]})

(deftest the-bounded-refusal-preserves-state-and-can-actually-answer
  (let [safety (recife/check! (model :none refusal-preserves-protected-state
                                   "refusal-preserves-protected-state"))
        reachability (recife/check! (model :none refusal-never-answers
                                         "refusal-never-answers"))
        trace (get-in reachability [:details :counterexample])]
    (is (= :ok (:status safety)) (pr-str safety))
    (is (pos? (or (get-in safety [:details :distinct-states]) 0)))
    (is (= :fail (:status reachability)) (pr-str reachability))
    (is (= :safety (:violation-type trace)))
    (is (some #(and (= 403 (::status %)) (= (::before %) (::protected %))) (:states trace))
        (pr-str reachability))))

(deftest a-403-with-a-side-effect-or-revision-change-has-a-counterexample
  (doseq [[fault field expected] [[:emit-effect :effects 1] [:bump-version :version 5]]]
    (testing (name fault)
      (let [result (recife/check! (model fault refusal-preserves-protected-state
                                        "refusal-preserves-protected-state"))
            trace (get-in result [:details :counterexample])]
        (is (= :fail (:status result)) (pr-str result))
        (is (= :safety (:violation-type trace)))
        (is (some #(and (= 403 (::status %))
                        (= expected (get-in % [::protected field]))
                        (not= (::before %) (::protected %)))
                  (:states trace))
            (pr-str result))))))
