(ns autonomous.runtime.registry-test
  "The Surface/Runtime split: a Runtime is a per-instance record behind
   IRuntime, the default runtime is the facade's only global, and the
   surface value carries no runtime state."
  (:require [autonomous.core :as a]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.journal :as journal]
            [autonomous.runtime.registry :as registry]
            [autonomous.surface :as surface]
            [clojure.test :refer [deftest is testing]]))

(def ^:private rw {:actor "agent-1" :scopes #{:read :write}})

(defn- spec [v]
  {:description (str v) :handler (fn [_ _] v)})

(deftest make-runtime-holds-a-surface-and-empty-state
  (let [rt (registry/make-runtime)]
    (is (registry/runtime? rt))
    (is (= surface/empty-surface (registry/-surface rt)))
    (let [snap (registry/-snapshot rt)]
      (is (= {} (:tools snap)))
      (is (= {} (:pending snap)))
      (is (nil? (:lease snap)))
      (is (= 0 (get-in snap [:journal :seq]))))
    (is (= (registry/-snapshot rt) @rt) "deref answers the snapshot")))

(deftest make-runtime-validates-the-surface-loudly
  (is (thrown? clojure.lang.ExceptionInfo
               (registry/make-runtime {:tools {"bad" {:name "bad"}}}))))

(deftest two-runtimes-share-nothing
  (let [ra (registry/make-runtime)
        rb (registry/make-runtime)]
    (registry/with-instance ra #(registry/add-tool! :a/only (spec :a)))
    (registry/with-instance rb #(registry/add-tool! :b/only (spec :b)))
    (is (= #{"a_only"} (set (keys (:tools (registry/-surface ra))))))
    (is (= #{"b_only"} (set (keys (:tools (registry/-surface rb))))))
    (testing "journal, lease and pending are per instance too"
      (registry/with-instance ra #(registry/record! {:kind :t/e}))
      (is (= 1 (get-in (registry/-snapshot ra) [:journal :seq])))
      (is (= 0 (get-in (registry/-snapshot rb) [:journal :seq])))
      (registry/with-instance ra #(registry/acquire-lease! "a" 60000))
      (is (= "a" (:actor (:lease (registry/-snapshot ra)))))
      (is (nil? (:lease (registry/-snapshot rb))))
      (let [id (registry/with-instance ra #(registry/park!))]
        (is (answer/pending? (registry/with-instance ra #(registry/take-settled! id))))
        (is (answer/refused? (registry/with-instance rb #(registry/take-settled! id))))))))

(deftest surface-value-carries-no-runtime-state
  (a/reset-registry!)
  (a/reg-tool :s/one (spec 1))
  (a/journal! {:kind :t/e})
  (let [s (registry/surface-value)]
    (is (surface/surface? s))
    (is (empty? (select-keys s [:journal :lease :pending :epoch :version :next-id])))
    (is (= #{:app :tools :resources :interceptors} (set (keys s))))))

(deftest the-facade-acts-on-the-one-default-runtime
  (a/reset-registry!)
  (a/reg-tool :f/one (spec 1))
  (is (contains? (:tools (registry/-surface registry/default-runtime)) "f_one"))
  (is (= {:ok 1} (a/rpc {:op :call :tool "f_one" :actor "a" :scopes [:write]})))
  (testing "a bound instance never leaks into the default"
    (let [rt (registry/make-runtime)]
      (registry/with-instance rt #(a/reg-tool :g/one (spec 2)))
      (is (not (contains? (:tools (registry/surface-value)) "g_one")))
      (is (contains? (:tools (registry/-surface rt)) "g_one"))))
  (a/reset-registry!))

(deftest a-reload-keeps-the-default-state-under-a-current-runtime
  (a/reset-registry!)
  (a/reg-tool :r/kept (spec :kept))
  (let [state-before (:state registry/default-runtime)]
    (require 'autonomous.runtime.registry :reload)
    (is (registry/runtime? registry/default-runtime)
        "the default runtime is an instance of the reloaded record")
    (is (identical? state-before (:state registry/default-runtime)) "the state atom survives")
    (is (contains? (:tools (registry/surface-value)) "r_kept") "and so do the registrations")
    (is (= {:ok :kept} (a/rpc {:op :call :tool "r_kept" :actor "a" :scopes [:write]}))))
  (a/reset-registry!))

(deftest instance-is-make-runtime-and-clear-resets-both-halves
  (let [rt (registry/instance {:app {:name "x"} :tools {} :resources {} :interceptors []})]
    (is (registry/runtime? rt))
    (registry/with-instance rt
      (fn []
        (registry/add-tool! :x/t (spec :x))
        (registry/record! {:kind :t/e})
        (registry/clear!)
        (is (= surface/empty-surface (registry/surface-value)))
        (is (= 0 (get-in (registry/snapshot) [:journal :seq])))))))

(deftest a-fallback-settle-goes-by-the-parked-status-before-the-journal
  (let [unknown (answer/refusal :settle-failed "unknown" {})]
    (testing "a stale settled entry for the same id does not leave a parked call Pending"
      (registry/with-instance (registry/make-runtime)
        (fn []
          (registry/record! {:kind :autonomous/settled :pending "p1" :outcome :ok})
          (let [id (registry/park!)]
            (is (= "p1" id) "the parked id the stale entry names")
            (is (some? (registry/settle-unrecorded! id unknown)) "the fallback settles it")
            (is (= :settle-failed (get-in (registry/take-settled! id) [:error :type])))))))
    (testing "a settled call whose entry the journal's cap evicted keeps its answer"
      (registry/with-instance (registry/make-runtime)
        (fn []
          (let [id (registry/park!)]
            (registry/settle! id (answer/ok 1))
            (dotimes [_ journal/default-cap] (registry/record! {:kind :t/e}))
            (is (empty? (filter #(= :autonomous/settled (:kind %))
                                (get-in (registry/snapshot) [:journal :entries])))
                "its settled entry is gone from the journal")
            (is (nil? (registry/settle-unrecorded! id unknown)) "the fallback leaves it alone")
            (is (= {:ok 1} (registry/take-settled! id)))))))
    (testing "an id no longer parked is decided by the journal"
      (registry/with-instance (registry/make-runtime)
        (fn []
          (let [id (registry/park!)]
            (registry/settle! id (answer/ok 1))
            (registry/take-settled! id)
            (is (nil? (registry/settle-unrecorded! id unknown)) "collected and journaled: left alone")))))))

(deftest a-held-lease-refusal-quotes-the-holder-as-shown
  (let [rt (registry/make-runtime)
        a  (registry/with-instance rt
             #(do (registry/acquire-lease! "agent\u202e\n1" 60000)
                  (registry/acquire-lease! "agent-2" 60000)))
        msg (get-in a [:error :message])]
    (is (= :leased (get-in a [:error :type])))
    (is (= "lease held by \"agent\\u202e\\u000a1\"" msg) "the holder is escaped and quoted")
    (is (= "agent\u202e\n1" (get-in a [:error :data :actor])) "the lease data keeps the raw actor, as data")
    (is (= "agent\\u202e\\u000a1" (get-in a [:error :data :shown-actor]))
        "beside it, :shown-actor is the holder as naming/shown-actor shows it")))