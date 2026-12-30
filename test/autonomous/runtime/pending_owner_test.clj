(ns autonomous.runtime.pending-owner-test
  "A parked result is collected only by the caller that started it: the actor
   when the call named one, else the session it came through. Another caller's
   poll is refused and leaves the result where it is."
  (:require [autonomous.core :as a]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.pending :as pending]
            [autonomous.runtime.registry :as registry]
            [autonomous.support.wait :as wait]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]])
  (:import (java.util.concurrent Callable CountDownLatch ExecutorService Executors TimeUnit)))

(def ^:private ana {:actor "ana" :session "s1"})
(def ^:private bia {:actor "bia" :session "s2"})

(deftest the-owner-is-the-actor-or-else-the-session
  (is (= ana (pending/owner-of {:actor "ana" :scopes #{:read} :session "s1"})))
  (testing "an actor that names no one owns nothing; the session does"
    (is (= {:actor nil :session "s1"} (pending/owner-of {:actor "anonymous" :session "s1"})))
    (is (= {:actor nil :session "s1"} (pending/owner-of {:actor "  " :session "s1"})))
    (is (= {:actor nil :session nil} (pending/owner-of {:actor "anonymous"})))))

(deftest who-owns-what
  (testing "an actor's result follows the actor across sessions"
    (is (pending/owns? ana ana))
    (is (pending/owns? ana {:actor "ana" :session "s9"}))
    (is (pending/owns? ana {:actor "ana" :session nil})))
  (testing "and no one else, the same session included"
    (is (not (pending/owns? ana bia)))
    (is (not (pending/owns? ana {:actor "bia" :session "s1"})))
    (is (not (pending/owns? ana {:actor nil :session "s1"}))))
  (testing "a result with no actor belongs to its session, for callers with none"
    (let [owner {:actor nil :session "s1"}]
      (is (pending/owns? owner {:actor nil :session "s1"}))
      (is (not (pending/owns? owner {:actor "ana" :session "s1"})))
      (is (not (pending/owns? owner {:actor nil :session "s2"})))
      (is (not (pending/owns? owner {:actor nil :session nil})))))
  (testing "a result with neither is for a caller with neither"
    (is (pending/owns? {:actor nil :session nil} nil))
    (is (not (pending/owns? nil {:actor "ana" :session nil})))
    (is (not (pending/owns? nil {:actor nil :session "s1"})))))

(deftest every-runtime-knows-the-same-owners
  (doseq [{:strs [says call poll collects]}
          (get (json/read-str (slurp (io/resource "golden/domain/pending-owner.json"))) "rows")]
    (let [party (fn [{:strs [actor session]}] (pending/owner-of {:actor actor :session session}))]
      (is (= collects (pending/owns? (party call) (party poll))) says))))

(defn- in [rt f] (registry/with-instance rt f))

(defn- parked!
  "Park a result for `owner` in `rt`; its id."
  [rt owner]
  (in rt #(registry/park! owner)))

(defn- settled!
  "Park a result for `owner` in `rt` and settle it with Ok `value`; its id."
  [rt owner value]
  (let [id (parked! rt owner)]
    (in rt #(registry/settle! id (answer/ok value)))
    id))

(defn- take! [rt id caller] (in rt #(registry/take-settled! id caller)))

(defn- refusal [a] (get-in a [:error :type]))

(deftest another-caller-is-refused-and-the-owner-still-collects
  (let [rt (registry/make-runtime)
        id (settled! rt ana :done)]
    (is (= :not-owner (refusal (take! rt id bia))))
    (is (= :not-owner (refusal (take! rt id {:actor nil :session "s1"}))))
    (is (= :not-owner (refusal (take! rt id nil))))
    (testing "a refused poll removed nothing"
      (is (= :settled (get-in (registry/-snapshot rt) [:pending id :status]))))
    (is (= (answer/ok :done) (take! rt id ana)))
    (testing "once collected it is gone for everyone, the owner included"
      (is (= :unknown-pending (refusal (take! rt id ana))))
      (is (= :unknown-pending (refusal (take! rt id bia)))))))

(deftest a-running-result-is-refused-to-another-caller-too
  (let [rt (registry/make-runtime)
        id (parked! rt ana)]
    (is (= (answer/pending id) (take! rt id ana)))
    (testing "the refusal does not say whether the result has settled"
      (let [running (take! rt id bia)]
        (in rt #(registry/settle! id (answer/ok :done)))
        (is (= running (take! rt id bia)))
        (is (= :not-owner (refusal running)))))
    (testing "nor who started it"
      (is (not (re-find #"ana|s1" (pr-str (take! rt id bia))))))))

(deftest the-same-actor-collects-from-a-new-session
  (let [rt (registry/make-runtime)
        id (settled! rt ana :done)]
    (is (= (answer/ok :done) (take! rt id {:actor "ana" :session "s9"})))))

(deftest a-result-with-no-actor-is-bound-to-its-session
  (let [rt (registry/make-runtime)
        id (settled! rt {:actor nil :session "s1"} :done)]
    (is (= :not-owner (refusal (take! rt id {:actor nil :session "s2"}))))
    (is (= :not-owner (refusal (take! rt id nil))))
    (is (= (answer/ok :done) (take! rt id {:actor nil :session "s1"})))))

(deftest an-answer-expires-a-running-call-does-not
  (let [ttl     100
        running (pending/entry ana 0)
        ended   (pending/settle running (answer/ok :done) 1000)]
    (is (= {"p1" running} (pending/expire {"p1" running} 1000000 ttl)) "however long it takes")
    (testing "the time to collect counts from the end of the call"
      (is (= {"p1" ended} (pending/expire {"p1" ended} 1100 ttl)))
      (is (= {} (pending/expire {"p1" ended} 1101 ttl))))))

(deftest calls-that-never-end-do-not-pile-up
  (testing "a store with room is left as it is"
    (is (= {"p1" {:at 1 :owner ana}} (pending/with-room {"p1" {:at 1 :owner ana}} ana 2))))
  (testing "of two parked in the same millisecond the first goes"
    (is (= #{"p10"} (set (keys (pending/with-room {"p10" {:at 1 :owner ana} "p9" {:at 1 :owner ana}} ana 2))))))
  (testing "of two answers the one that came first goes, whichever call was made first"
    (let [ended (fn [made at] (pending/settle (pending/entry ana made) (answer/ok nil) at))]
      (is (= #{"p1"} (set (keys (pending/with-room {"p1" (ended 1 9) "p2" (ended 2 5)} ana 2)))))))
  (let [rt (registry/make-runtime)]
    (dotimes [_ (+ 5 registry/max-pending)] (parked! rt ana))
    (is (= registry/max-pending (count (:pending (registry/-snapshot rt)))))))

(defn- started
  "The calls of group `g` of a row, one owner for each."
  [{:strs [by callers n]}]
  (mapcat #(repeat n {:actor % :session nil})
          (if callers (map #(str by "-" %) (range callers)) [by])))

(defn- after-group
  "`state` ({:pending :ids}) after the calls of `[at g]`: group `g`, at time
   `at`. :ids is every id there was, by actor."
  [state [at g]]
  (let [park (fn [{:keys [pending ids]} owner]
               (let [id (str "p" (inc (transduce (map count) + (vals ids))))]
                 {:pending (assoc (pending/with-room pending owner registry/max-pending) id (pending/entry owner at))
                  :ids     (update ids (:actor owner) (fnil conj []) id)}))
        end  (fn [e] (if (= at (:at e)) (pending/settle e (answer/ok nil) at) e))]
    (cond-> (reduce park state (started g))
      (get g "end") (update :pending update-vals end))))

(defn- lost
  "Which results are gone after `groups`: {actor [index ..]}."
  [groups]
  (let [{:keys [pending ids]} (reduce after-group {:pending {} :ids {}} (map-indexed vector groups))]
    (into {} (keep (fn [[actor theirs]]
                     (when-let [gone (seq (keep-indexed (fn [i id] (when-not (pending id) i)) theirs))]
                       [actor (vec gone)])))
          ids)))

(deftest a-full-store-makes-room-by-the-table-all-runtimes-share
  (doseq [{:strs [says calls] expected "lost"}
          (get (json/read-str (slurp (io/resource "golden/domain/pending-room.json"))) "rows")]
    (is (= (update-vals expected (fn [[from to]] (vec (range from to)))) (lost calls)) says)))

(deftest nobody-loses-an-answer-to-the-calls-of-another
  (testing "an actor holds from every session together"
    (is (= #{"b1" "a2"}
           (set (keys (pending/with-room {"b1" {:at 1 :owner bia}
                                          "a1" {:at 2 :owner ana}
                                          "a2" {:at 3 :owner (assoc ana :session "s7")}}
                                         {:actor "eva" :session "s3"} 3))))))
  (testing "an actor and a session of the same name are two callers"
    (is (= #{"a"}
           (set (keys (pending/with-room {"a"  {:at 1 :owner {:actor "x" :session nil}}
                                          "s1" {:at 2 :owner {:actor nil :session "x"}}}
                                         {:actor nil :session "x"} 2))))))
  (let [rt (registry/make-runtime)
        id (settled! rt ana :hers)]
    (dotimes [_ (+ 5 registry/max-pending)] (parked! rt bia))
    (is (= registry/max-pending (count (:pending (registry/-snapshot rt)))))
    (is (= (answer/ok :hers) (take! rt id ana)))))

(def ^:private takers 16)
(def ^:private rounds 200)

(defn- race
  "Answers of `takers` owners and `takers` other callers polling `id` in
   `rt`, all released by one latch: [owner-answers other-answers]."
  [^ExecutorService pool rt id]
  (let [ready (CountDownLatch. (* 2 takers))
        go    (CountDownLatch. 1)
        taker (fn [caller]
                ;; Hinted, so submit takes the Callable overload and the
                ;; future carries the answer.
                (let [^Callable f (fn [] (.countDown ready) (.await go) (take! rt id caller))]
                  (.submit pool f)))
        mine   (mapv (fn [_] (taker ana)) (range takers))
        theirs (mapv (fn [_] (taker bia)) (range takers))
        answer #(.get ^java.util.concurrent.Future % 10 TimeUnit/SECONDS)]
    (.await ready 10 TimeUnit/SECONDS)
    (.countDown go)
    [(mapv answer mine) (mapv answer theirs)]))

(deftest racing-owners-get-the-answer-once-and-racing-strangers-never
  (let [pool (Executors/newFixedThreadPool (* 2 takers))]
    (try
      (let [rt       (registry/make-runtime)
            outcomes (mapv (fn [round] (race pool rt (settled! rt ana {:round round})))
                           (range rounds))]
        (testing "one owner per round receives that round's answer"
          (is (= (mapv (fn [round] [(answer/ok {:round round})]) (range rounds))
                 (mapv (fn [[mine _]] (filterv answer/ok? mine)) outcomes))))
        (testing "every other owner is told the result is gone"
          (is (= #{:unknown-pending}
                 (into #{} (comp (mapcat first) (remove answer/ok?) (map refusal)) outcomes))))
        (testing "another caller never receives an answer, before or after it is taken"
          (is (= #{:not-owner :unknown-pending}
                 (into #{:not-owner :unknown-pending} (comp (mapcat second) (map refusal)) outcomes)))
          (is (not-any? answer/ok? (mapcat second outcomes))))
        (testing "nothing is left parked"
          (is (= {} (:pending (registry/-snapshot rt))))))
      (finally
        (.shutdownNow pool)))))

;; --- through the rpc boundary ------------------------------------------------

(use-fixtures :each (fn [t] (a/reset-registry!) (t)))

(def ^:private state (wait/state-of registry/default-runtime))

(defn- rpc-as [grant req] (a/rpc (merge grant req)))

(deftest a-call-parks-its-result-for-the-grant-that-made-it
  (let [p (promise)
        agent-1 {:actor "agent-1" :scopes [:read :write] :session "s1"}
        agent-2 {:actor "agent-2" :scopes [:read :write :admin] :session "s2"}]
    (a/reg-tool :slow {:description "Slow" :handler (fn [_ _] p)})
    (let [{:keys [pending]} (rpc-as agent-1 {:op :call :tool "slow"})]
      (is (string? pending))
      (is (= {:actor "agent-1" :session "s1"} (get-in @state [:pending pending :owner])))
      (testing "while it runs"
        (is (= :not-owner (refusal (rpc-as agent-2 {:op :poll :id pending}))))
        (is (= :not-owner (refusal (a/rpc {:op :poll :id pending}))) "no actor at all")
        (is (= {:pending pending} (rpc-as agent-1 {:op :poll :id pending}))))
      (deliver p {:done true})
      (wait/await-settled! state pending)
      (testing "once settled: scopes do not make another actor the owner"
        (is (= :not-owner (refusal (rpc-as agent-2 {:op :poll :id pending}))))
        (is (= :not-owner (refusal (a/rpc {:op :poll :id pending :session "s1"})))))
      (testing "the owner collects, from another session as well"
        (is (= {:ok {:done true}}
               (rpc-as (assoc agent-1 :session "s9") {:op :poll :id pending})))))))

(deftest a-call-with-no-actor-parks-its-result-for-its-session
  (let [p (promise)]
    (a/reg-tool :slow {:description "Slow" :read-only? true :handler (fn [_ _] p)})
    (let [{:keys [pending]} (a/rpc {:op :call :tool "slow" :session "s1"})]
      (is (= {:actor nil :session "s1"} (get-in @state [:pending pending :owner])))
      (deliver p :done)
      (wait/await-settled! state pending)
      (is (= :not-owner (refusal (a/rpc {:op :poll :id pending :session "s2"}))))
      (is (= :not-owner (refusal (a/rpc {:op :poll :id pending}))))
      (is (= {:ok :done} (a/rpc {:op :poll :id pending :session "s1"}))))))

(deftest a-resource-read-parks-its-result-for-the-reader
  (a/reg-resource "app://later" {:description "Computed later" :read (fn [_] (future {:n 1}))})
  (let [reader {:actor "agent-1" :scopes [:read]}
        {:keys [pending]} (rpc-as reader {:op :read :uri "app://later"})]
    (wait/await-settled! state pending)
    (is (= :not-owner (refusal (a/rpc {:op :poll :id pending :actor "agent-2"}))))
    (is (= {:n 1} (:ok (rpc-as reader {:op :poll :id pending}))))))
