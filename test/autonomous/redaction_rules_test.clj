(ns autonomous.redaction-rules-test
  "Which keys a path masks, and where: the journal compares keys by name and
   keeps no value whose key it had to cut; a tool's output, a refusal's data
   and an approval request compare keys exactly."
  (:require [autonomous.approval :as approval]
            [autonomous.core :as a]
            [autonomous.decorator :as decorator]
            [autonomous.domain.journal :as journal]
            [autonomous.domain.wire :as wire]
            [autonomous.runtime.registry :as registry]
            [autonomous.support.wait :as wait]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(def ^:private answer-value (atom nil))

(use-fixtures :each
  (fn [t]
    (registry/with-instance (registry/make-runtime)
      #(do (reset! answer-value nil)
           (a/set-app-info! {:name "rules" :description "test app"})
           (a/reg-tool :keep {:description "Answers what the test says" :read-only? true :input [:map]
                              :handler (fn [_ _] (let [v @answer-value] (if (fn? v) (v) v)))})
           (t)))))

(def ^:private rw {:actor "agent-1" :scopes [:read :write]})

(defn- call [args]
  (let [r (a/rpc (merge rw {:op :call :tool "keep" :args args}))]
    (if-let [id (:pending r)]
      (do (wait/await-settled! (wait/bound-state) id)
          (a/rpc (merge rw {:op :poll :id id})))
      r)))

(defn- last-entry []
  (last (filter #(= :autonomous/call (:kind %)) (:entries (:ok (a/rpc (merge rw {:op :journal})))))))

(defn- filled
  "A map whose first entry leaves `room` characters of the journal's text
   bound, then `v` under :pin."
  [room v]
  (let [n (- journal/max-detail-text room 1)]
    (array-map :f (conj (vec (repeat (quot n 1000) (apply str (repeat 1000 "x"))))
                        (apply str (repeat (rem n 1000) "x")))
               :pin v)))

(deftest a-value-whose-key-was-cut-is-not-kept
  (doseq [room   [1 2 3 4]
          secret [4711 true #uuid "6f1c2f5e-0000-4000-8000-00000000abcd"]]
    (testing (str room " characters left, " secret)
      (a/journal-calls! {:args? true :redact [[:pin]]})
      (call (filled room secret))
      (let [e (last-entry)]
        (is (not-any? #{secret} (vals (:args e))))
        (is (= 2 (count (:args e))) "the entry is still seen")
        (is (= (< room 3) (true? (:args/truncated? e)))))
      (a/journal-calls! {:answers? true :redact [[:answer :pin]]})
      (reset! answer-value (filled room secret))
      (call {})
      (let [e (last-entry)]
        (is (not-any? #{secret} (vals (:answer e))))
        (is (= 2 (count (:answer e))))
        (is (= (< room 3) (true? (:answer/truncated? e))))))))

(deftest a-list-cut-on-its-way-to-the-journal-is-marked
  (let [n wire/max-items]
    (a/journal-calls! {:answers? true :errors? true})
    (testing "in an answer"
      (reset! answer-value {:rows (range (* 2 n))})
      (call {})
      (is (= n (count (get-in (last-entry) [:answer :rows]))))
      (is (true? (:answer/truncated? (last-entry)))))
    (testing "in a refusal"
      (reset! answer-value #(throw (ex-info "no" {:rows (range (* 2 n))})))
      (call {})
      (is (= n (count (get-in (last-entry) [:error :data :rows]))))
      (is (true? (:error/truncated? (last-entry)))))
    (testing "one that fits is not"
      (reset! answer-value {:rows (range n)})
      (call {})
      (is (nil? (:answer/truncated? (last-entry)))))))

(def ^:private named {:id "s3cret" :owner/id 7 "id" 8})

(deftest only-the-journal-compares-keys-by-name
  (testing "redact-output"
    (reset! answer-value named)
    (a/decorate! (a/each-tool (decorator/redact-output [[:id]])))
    (is (= {:ok {:id journal/redacted :owner/id 7 "id" 8}} (call {}))))
  (testing "redact-refusal"
    (reset! answer-value #(throw (ex-info "no" named)))
    (a/decorate! (a/each-tool (decorator/redact-refusal [[:id]])))
    (is (= {:id journal/redacted :owner/id 7 "id" 8} (get-in (call {}) [:error :data]))))
  (testing "the arguments shown for approval, and the same call in the journal"
    (let [asker (approval/queue-asker [{:decision :approve :approver "ana"}])]
      (reset! answer-value {:done true})
      (a/journal-calls! {:args? true :redact [[:id]]})
      (a/decorate! (a/each-tool (decorator/require-approval {:asker asker :timeout-ms 1000})))
      (is (= {:ok {:done true}} (call named)))
      (is (= {:id journal/redacted :owner/id 7 "id" 8} (:args (first @(:requests asker)))))
      (is (= {:id journal/redacted :owner/id journal/redacted "id" journal/redacted}
             (:args (last-entry)))))))
