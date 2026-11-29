(ns hive.acceptance-replay-preview.addon-test
  "The preview, held to what it alone can be wrong about: that it MOUNTS as a real
   IAddon, that it exposes ONLY the verified operations, that a run's effects are
   isolated to it and cleaned up, and that the closed safety boundary refuses
   every way out.

   Three layers, each answering something the others cannot:

     1. DIRECT — the addon's contract methods, called as the protocol declares.
     2. MOUNTED — the REAL hive-addon mounter (solve -> boundary/mount! ->
        atom-mount-host), and the REAL injector's own discovery path
        (project-paths -> manifests-under) over this module's manifest. This is
        the host seam, not a stand-in for it: nothing is hot-injected, and the
        injector is exercised read-only.
     3. EJECTION — teardown! + unregister!, the pair an injector's plug-out runs,
        which is what the coordinator would undo with.

   Every count asserted is NONZERO: a suite that proves `0 = 0` proves nothing."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hive.acceptance-replay-preview.addon :as addon]
            [hive.acceptance-replay-preview.surface :as surface]
            [hive-addon.hot.inject :as inject]
            [hive-addon.mount.boundary :as boundary]
            [hive-addon.mount.port :as mport]
            [hive-addon.mount.solve :as solve]
            [hive-addon.protocol :as p]))

;; =============================================================================
;; Harness
;; =============================================================================

(defn- started
  ([] (started nil))
  ([diagnosis]
   (let [ad (addon/make-addon (cond-> {} diagnosis (assoc :diagnosis diagnosis)))]
     (p/initialize! ad {})
     ad)))

(defn- call
  "Invoke the addon's one tool the way a host does, and read the Answer back."
  [ad params]
  (let [{:keys [content isError]} ((:handler (first (p/tools ad))) params)]
    {:answer (wire/read-edn (:text (first content)))
     :error? (boolean isError)}))

(defn- ok-of
  "The :ok of a successful call, or a throw carrying the refusal so a failure
   names itself instead of becoming a nil deref."
  [ad params]
  (let [{:keys [answer error?]} (call ad params)]
    (when error?
      (throw (ex-info (str "refused: " (pr-str answer)) {:refusal answer})))
    (:ok answer)))

(defn- outcome [ad params] (answer/outcome (:answer (call ad params))))

(defn- module-root
  "This module's directory, found from the source path rather than assumed."
  []
  (-> (io/resource "META-INF/hive-addons/hive-acceptance-replay-preview.edn")
      (io/file)
      (.getParentFile)          ; hive-addons
      (.getParentFile)          ; META-INF
      (.getParentFile)))        ; resources

(defn- project-dir
  "The module directory the injector would be pointed at: the one holding
   deps.edn, two levels above resources."
  []
  (let [r (-> (io/resource "META-INF/hive-addons/hive-acceptance-replay-preview.edn")
              (io/file)
              (.getParentFile)   ; hive-addons
              (.getParentFile)   ; META-INF
              (.getParentFile))] ; resources
    (.getParentFile r)))

;; =============================================================================
;; Layer 1 — the contract, called directly
;; =============================================================================

(deftest the-addon-answers-its-contract
  (let [ad (addon/make-addon)]
    (is (= "hive.acceptance-replay-preview" (p/addon-id ad)))
    (is (= :native (p/addon-type ad)))
    (is (p/addon? ad) "it really is an IAddon")
    (is (= #{:tools :health-reporting} (p/capabilities ad)))
    (testing "the unused contract methods are EMPTY, not absent"
      (is (= {} (p/schema-extensions ad)))
      (is (= #{} (p/excluded-tools ad)))
      (is (= {} (p/hooks ad))))
    (testing "one tool, and it is callable"
      (is (= 1 (count (p/tools ad))))
      (is (= "acceptance_replay_preview" (:name (first (p/tools ad)))))
      (is (fn? (:handler (first (p/tools ad))))))
    (is (= "hive.acceptance-replay-preview" addon/addon-id-value))))

(deftest initialization-and-shutdown-are-idempotent
  (let [ad (addon/make-addon)]
    (is (= :down (:status (p/health ad))) "uninitialized is down, never ok")
    (let [r (p/initialize! ad {})]
      (is (true? (:success? r)))
      (is (= :ok (:status (p/health ad)))))
    (testing "a second initialize says so and changes nothing"
      (let [r (p/initialize! ad {})]
        (is (true? (:success? r)))
        (is (true? (:already-initialized? r)))))
    (is (nil? (p/shutdown! ad)))
    (is (= :down (:status (p/health ad))))
    (testing "a second shutdown is a safe no-op"
      (is (nil? (p/shutdown! ad)))
      (is (= :down (:status (p/health ad)))))
    (testing "re-initializing after shutdown works again"
      (is (true? (:success? (p/initialize! ad {}))))
      (is (= :ok (:status (p/health ad)))))))

(deftest a-stopped-addon-refuses-work-instead-of-crashing
  (let [ad (addon/make-addon)]
    (testing "help and describe need no run"
      (is (= :ok (outcome ad {"command" "help"})))
      (is (= :ok (outcome ad {"command" "describe"}))))
    (testing "everything else refuses while stopped, with a real reason"
      (is (= :preview/not-running (outcome ad {"command" "plan"})))
      (is (= :preview/not-running (outcome ad {"command" "receipt"}))))))

(deftest an-invalid-injected-diagnosis-is-refused-not-ignored
  (testing "over the wire"
    (let [ad (addon/make-addon)
          r  (p/initialize! ad {:diagnosis "not-a-fn"})]
      (is (false? (:success? r)))
      (is (= :down (:status (p/health ad))) "a refused init leaves it down") ))
  (testing "at construction"
    (is (thrown? clojure.lang.ExceptionInfo (addon/make-addon {:diagnosis 42})))))

;; =============================================================================
;; Layer 1 — the operations
;; =============================================================================

(deftest describe-declares-the-admitted-vocabulary
  (let [ad (started)
        d  (ok-of ad {"command" "describe"})]
    (is (= surface/scope-id (:preview/scope d)))
    (is (= [:help :describe :plan :receipt :replay] (:preview/ops d)))
    (testing "OFFERED is exactly one capability: this preview serves no browser"
      (is (= #{:cap/service} (:preview/capabilities d))))
    (testing "the VOCABULARY is the wrapper's own, re-exposed not redefined"
      (is (= [:cap/browser :cap/service] (:preview/vocabulary-capabilities d)))
      (is (= [:create :delete :read :update] (:preview/vocabulary-effects d)))
      (is (some #{:route-answered :readback-independent} (:preview/obligations d)))
      (is (= [:failed :incomplete :passed] (:preview/verdicts d))))
    (is (= :case/preview-write (:preview/default-case d)))))

(deftest help-lists-every-operation-and-no-others
  (let [ad (started)
        h  (ok-of ad {"command" "help"})]
    (is (= 5 (count (:preview/ops h))))
    (is (= (vec surface/op-order) (:preview/ops h)))))

(deftest plan-compiles-the-built-in-declaration-with-no-arguments
  (let [ad (started)
        r  (ok-of ad {"command" "plan"})]
    (is (= surface/scope-id (:preview/scope r)))
    (testing "the plan is the wrapper's, with its own summary"
      (is (= "autonomous.acceptance.plan/1" (get-in r [:preview/plan :plan/format])))
      (is (= :wf/preview-smoke (get-in r [:preview/plan :workflow/id])))
      (is (= 1 (get-in r [:preview/summary :cases])))
      (is (= 2 (get-in r [:preview/summary :steps])))
      (is (= 4 (get-in r [:preview/summary :checks]))
          "4 checks: 2 on create, 2 on delete"))))

(deftest a-declared-workflow-can-be-compiled-instead
  (let [ad (started)
        wf (assoc-in surface/default-workflow [:workflow/id] :wf/preview-supplied)
        r  (ok-of ad {"command" "plan" "workflow" wf})]
    (is (= :wf/preview-supplied (get-in r [:preview/plan :workflow/id])))
    (is (= 4 (get-in r [:preview/summary :checks])))))

(deftest receipt-runs-one-case-over-the-synthetic-service
  (let [ad (started)
        r  (ok-of ad {"command" "receipt" "run_id" "run-a"})]
    (is (= surface/scope-id (:preview/scope r)))
    (is (= :passed (:preview/verdict r)))
    (is (= "run-a" (:preview/run r)))
    (is (= :case/preview-write (:preview/case r)))
    (testing "both steps really dispatched, and every check really observed"
      (is (= 2 (:preview/dispatches r)))
      (is (= 4 (:preview/checks r)))
      (is (= 4 (:preview/observations r))))
    (testing "the sealed receipt is the verified format"
      (is (= "autonomous.acceptance.receipt/1"
             (get-in r [:preview/receipt :receipt/format])))
      (is (= :passed (get-in r [:preview/receipt :receipt/verdict])))
      (is (= :wf/preview-smoke
             (get-in r [:preview/receipt :receipt/pin :pin/workflow]))))))

(deftest a-response-that-arrived-but-mismatches-fails
  (let [ad (started)
        r  (ok-of ad {"command" "receipt" "run_id" "run-red"
                      "faults" {:route-answered {:expect/status 409}}})]
    (testing "a 409 where the plan declared 201 is a FAILED case, not a pass"
      (is (= :failed (:preview/verdict r)))
      (is (= [:case/preview-write.create.route-answered]
             (mapv :check/id (get-in r [:preview/receipt :receipt/report :report/failures])))))
    (testing "the value actually observed is recorded, not elided"
      (let [ev (first (filter #(= :case/preview-write.create.route-answered
                                  (:evidence/check-id %))
                              (get-in r [:preview/receipt :receipt/observations])))]
        (is (= :fail (:evidence/observed ev)))
        (is (= {:expect/status 201} (:evidence/declared ev)))
        (is (= 409 (:expect/status (:evidence/value ev))))))))

(deftest replay-re-derives-the-verdict-and-reaches-nothing
  (let [ad  (started)
        env (ok-of ad {"command" "receipt" "run_id" "run-r"})
        _   (ok-of ad {"command" "receipt" "run_id" "run-s"})
        before @(-> ad :state deref :calls)
        r   (ok-of ad {"command" "replay" "receipt" env})]
    (is (= :passed (:replay/verdict r)))
    (is (true? (:replay/agrees? r)))
    (is (= surface/scope-id (:preview/scope r)))
    (testing "no adapter was called: the counter is untouched"
      (is (= 2 before) "the earlier runs really dispatched")
      (is (= before @(-> ad :state deref :calls))))))

(deftest replay-preserves-a-failure-and-is-scoped
  (let [ad  (started)
        env (ok-of ad {"command" "receipt" "run_id" "run-red"
                       "faults" {:route-answered {:expect/status 409}}})
        r   (ok-of ad {"command" "replay" "receipt" env})]
    (is (= :failed (:replay/verdict r)))
    (is (true? (:replay/agrees? r)))
    (testing "a receipt from another scope is not replayed as this one"
      (is (= :preview/foreign-scope
             (outcome ad {"command" "replay"
                          "receipt" (assoc env :preview/scope :some/other)}))))
    (testing "an envelope with no receipt says so"
      (is (= :preview/no-receipt (outcome ad {"command" "replay" "receipt" {}}))))))

(deftest archived-replay-requires-a-host-reader-and-independent-identity
  (let [run-id "archive-r1"
        seed (started)
        plan (:preview/plan (ok-of seed {"command" "plan"}))
        saved (:preview/receipt (ok-of seed {"command" "receipt" "run_id" run-id}))
        reads (atom [])
        reader (fn [id]
                 (swap! reads conj id)
                 (case id
                   "archive-r1" (answer/ok saved)
                   "foreign" (answer/ok saved)
                   "broken" (throw (ex-info "private path" {}))
                   "invalid" :bad-result))
        ad (addon/make-addon {:diagnosis surface/reference-diagnosis
                              :read-receipt reader})
        request {"command" "replay" "plan" plan "run_id" run-id}]
    (is (= :preview/not-running (outcome ad request)))
    (is (empty? @reads))
    (is (= :preview/archive-unavailable (outcome seed request)))
    (is (true? (:success? (p/initialize! ad {}))))
    (try
      (is (true? (:preview/archived-replay? (ok-of ad {"command" "describe"}))))
      (is (false? (:preview/archived-replay? (ok-of seed {"command" "describe"}))))
      (doseq [[params expected] [[(dissoc request "plan") :preview/expected-identity]
                                  [(dissoc request "run_id") :preview/expected-identity]
                                  [(assoc request "run_id" "") :preview/expected-identity]
                                  [(assoc request "receipt" nil) :preview/no-receipt]
                                  [(assoc request "read_receipt" identity) :preview/not-data]]]
        (is (= expected (outcome ad params))))
      (is (empty? @reads))
      (let [without-diagnosis (addon/make-addon {:read-receipt reader})]
        (p/initialize! without-diagnosis {})
        (is (= :preview/diagnosis-required (outcome without-diagnosis request)))
        (is (empty? @reads))
        (p/shutdown! without-diagnosis))
      (is (= :passed (:replay/verdict (ok-of ad (assoc request "receipt" saved)))))
      (is (empty? @reads))
      (is (= :passed (get-in (call ad request) [:answer :ok :replay/verdict])))
      (is (= [run-id] @reads))
      (is (= :foreign-run (outcome ad (assoc request "run_id" "foreign"))))
      (is (= :preview/archive-read-failed (outcome ad (assoc request "run_id" "broken"))))
      (is (= :preview/invalid-archive-answer (outcome ad (assoc request "run_id" "invalid"))))
      (is (zero? @(-> ad :state deref :calls)))
      (finally
        (p/shutdown! ad)))
    (is (= :preview/not-running (outcome ad request)))
    (is (= [run-id "foreign" "broken" "invalid"] @reads))
    (is (thrown? clojure.lang.ExceptionInfo (addon/make-addon {:read-receipt false})))))

;; =============================================================================
;; Layer 1 — the closed safety boundary
;; =============================================================================

(deftest host-targets-run-only-the-configured-case-once-per-run-id
  (let [seed (started)
        plan (:preview/plan (ok-of seed {"command" "plan"}))
        dispatches (atom 0)
        port {:diagnosis surface/reference-diagnosis
              :adapters [(surface/synthetic-adapter (atom {}) dispatches {})]}
        target {:plan plan :case surface/default-case :port port}
        instance (addon/make-addon {:targets {"service-proof" target}})
        request {"command" "receipt" "target" "service-proof"
                 "case" "case/preview-write" "run_id" "hosted-1"}]
    (is (thrown? clojure.lang.ExceptionInfo
                 (addon/make-addon {:targets {"bad" (assoc target :case :case/unknown)}})))
    (is (= :preview/not-running (outcome instance request)))
    (is (true? (:success? (p/initialize! instance {}))))
    (try
      (is (= {"service-proof" {:case surface/default-case}}
             (:preview/targets (ok-of instance {"command" "describe"}))))
      (is (= plan (get-in (call instance {"command" "plan" "target" "service-proof"})
                          [:answer :ok :preview/plan])))
      (doseq [[params expected]
              [[(assoc request "target" "unconfigured") :preview/unknown-target]
               [(assoc request "case" "case/unknown") :preview/target-case-mismatch]
               [(assoc request "plan" plan) :preview/target-override]
               [(assoc request "workflow" surface/default-workflow) :preview/target-override]
               [(assoc request "faults" {:route-answered {:expect/status 409}}) :preview/target-override]
               [(assoc request "port" {:adapters []}) :preview/target-override]
               [(dissoc request "run_id") :preview/expected-run-id]
               [(assoc request "run_id" " ") :preview/expected-run-id]]]
        (is (= expected (outcome instance params))))
      (is (zero? @dispatches))
      (let [start (promise)
            calls [(future @start (:answer (call instance request)))
                   (future @start (:answer (call instance request)))]]
        (deliver start true)
        (let [answers (mapv #(deref % 5000 {}) calls)
              result (:ok (some #(when (answer/ok? %) %) answers))]
          (is (= #{:ok :preview/run-id-used} (set (map answer/outcome answers))))
          (is (= "service-proof" (:preview/target result)))
          (is (= "hosted-1" (get-in result [:preview/receipt :receipt/run])))
          (is (= :passed (:preview/verdict result)))))
      (is (= 2 @dispatches))
      (p/shutdown! instance)
      (p/initialize! instance {})
      (is (= :preview/run-id-used (outcome instance request)))
      (is (= 2 @dispatches))
      (finally
        (p/shutdown! instance)))))

(deftest a-target-error-after-dispatch-keeps-the-run-id-reserved
  (let [plan (:preview/plan (ok-of (started) {"command" "plan"}))
        dispatches (atom 0)
        instance (addon/make-addon
                  {:targets {"failed-proof"
                             {:plan plan
                              :case surface/default-case
                              :port {:diagnosis (fn [& _] (throw (ex-info "diagnosis unavailable" {})))
                                     :adapters [(surface/synthetic-adapter (atom {}) dispatches {})]}}}})
        request {"command" "receipt" "target" "failed-proof" "run_id" "uncertain"}]
    (p/initialize! instance {})
    (try
      (is (= :preview/target-run-failed (outcome instance request)))
      (is (= 2 @dispatches))
      (is (= :preview/run-id-used (outcome instance request)))
      (is (= 2 @dispatches))
      (finally
        (p/shutdown! instance)))))

(deftest an-unknown-operation-is-refused-with-the-list
  (let [ad (started)
        a  (:answer (call ad {"command" "frobnicate"}))]
    (is (= :preview/unknown-op (answer/outcome a)))
    (is (= (vec surface/op-order) (get-in a [:error :data :preview/known])))))

(deftest a-request-carrying-a-function-is-refused
  (testing "code is not data: a fn anywhere in the request is refused"
    (let [ad (started)
          a  (:answer (call ad {"command" "plan"
                                "workflow" (assoc surface/default-workflow
                                                  :injected (fn [_] :pwned))}))]
      (is (= :preview/not-data (answer/outcome a)))
      (is (= surface/scope-id (get-in a [:error :data :preview/scope])))))
  (testing "so the diagnosis port cannot be replaced over the wire"
    (let [ad (started)
          a  (:answer (call ad {"command" "receipt"
                                "diagnosis" (fn [_ _ _] {:report/status :passed})}))]
      (is (= :preview/not-data (answer/outcome a)))))
  (testing "the guard itself, pure"
    (is (false? (surface/data-only? {:f (fn [] :x)})))
    (is (true? (surface/data-only? {:a 1 :b [1 2 3]})))))

(deftest an-oversized-request-is-refused
  (let [ad (started)
        a  (:answer (call ad {"command" "plan"
                              "workflow" (assoc surface/default-workflow
                                                :bulk (vec (range 5000)))}))]
    (is (= :preview/too-large (answer/outcome a)))
    (is (= surface/max-nodes (get-in a [:error :data :preview/max-nodes])))))

(deftest archived-replay-keeps-the-request-size-limit
  (let [seed (started)
        run-id "large-receipt"
        plan (:preview/plan (ok-of seed {"command" "plan"}))
        saved (-> (:preview/receipt (ok-of seed {"command" "receipt" "run_id" run-id}))
                  (assoc-in [:receipt/observations 0 :evidence/detail]
                            (vec (range (inc surface/max-nodes)))))
        ad (addon/make-addon {:diagnosis surface/reference-diagnosis
                              :read-receipt (constantly (answer/ok saved))})
        request {"command" "replay" "plan" plan "run_id" run-id}]
    (p/initialize! ad {})
    (try
      (is (= :preview/too-large (outcome ad (assoc request "receipt" saved))))
      (is (= :passed (:replay/verdict (ok-of ad request))))
      (finally
        (p/shutdown! ad)))))

(deftest the-adapter-is-the-closed-synthetic-one-and-only-that
  (let [ad  (started)
        r   (ok-of ad {"command" "receipt" "run_id" "run-closed"})
        obs (get-in r [:preview/receipt :receipt/observations])]
    (testing "every observation is the API source: no browser, db or harness"
      (is (= [:api] (distinct (map :evidence/source obs))))
      (is (= 4 (count obs))))
    (testing "the surface OFFERS exactly one capability: service"
      (is (= #{:cap/service}
             (:preview/capabilities (ok-of ad {"command" "describe"})))))
    (testing "and the only adapter it can build is named as such"
      (let [a (surface/synthetic-adapter (atom {}) (atom 0) {})]
        (is (= :svc/synthetic-preview (:adapter/id a)))
        (is (= :cap/service (:adapter/capability a)))
        (is (fn? (:adapter/observe a)))))))

;; =============================================================================
;; Layer 2 — the real mount path, and the injector's own discovery
;; =============================================================================

(deftest the-manifest-is-discovered-exactly-where-the-injector-looks
  (let [dir   (project-dir)
        paths (inject/project-paths dir)]
    (testing "the injector reads deps.edn :paths, and finds this module's entries"
      (is (some? dir))
      (is (pos? (count paths)))
      (is (some #(clojure.string/ends-with? % "src") paths))
      (is (some #(clojure.string/ends-with? % "resources") paths)))
    (testing "the manifest is discovered under exactly those paths, and parses"
      (let [{:keys [specs errors]} (inject/manifests-under paths)
            ours (filter #(= addon/addon-id-value (:addon/id %)) specs)]
        (is (pos? (count specs)) "the scan found manifests, not zero")
        (is (empty? errors) (str "discovery errors: " (pr-str errors)))
        (is (= 1 (count ours)))
        (let [s (first ours)]
          (is (= :native (:addon/type s)))
          (is (= "hive.acceptance-replay-preview.addon" (:addon/init-ns s)))
          (is (= "addon-ctor" (:addon/init-fn s)))
          (is (= :experimental (:addon/maturity s)))
          (is (contains? (:addon/capabilities s) :tools)))))))

(deftest the-real-mounter-mounts-it
  (let [dir   (project-dir)
        paths (inject/project-paths dir)
        spec  (->> (:specs (inject/manifests-under paths))
                   (filter #(= addon/addon-id-value (:addon/id %)))
                   first)
        plan  (solve/solve [spec])
        host  (mport/atom-mount-host)
        report (boundary/mount! plan host)]
    (testing "solve ordered it with no cycles and no missing deps"
      (is (= [addon/addon-id-value] (mapv :addon/id (:ordered plan))))
      (is (empty? (:cycles plan)))
      (is (empty? (:missing plan))))
    (testing "the mounter mounted and initialized a REAL IAddon"
      (is (true? (:ok? report)))
      (is (= [addon/addon-id-value] (:order report)))
      (is (= 1 (count (:mounted report))))
      (is (true? (:success? (first (:mounted report)))))
      (is (= :initialized (:phase (first (:mounted report))))))
    (testing "the host now holds it, by id, and it is live"
      (let [mounted (mport/registered host addon/addon-id-value)]
        (is (p/addon? mounted))
        (is (= :ok (:status (p/health mounted))))
        (is (= :passed (:preview/verdict (ok-of mounted {"command" "receipt"})))
            "the mounted instance really runs a case to a passing verdict")))
    (testing "re-initializing through the host is idempotent"
      (is (true? (:success? (mport/init! host addon/addon-id-value {}))))
      (is (= :ok (:status (p/health (mport/registered host addon/addon-id-value))))))))

(deftest the-injector-can-preview-it-without-touching-anything
  (let [dir   (project-dir)
        paths (inject/project-paths dir)
        specs (:specs (inject/manifests-under paths))
        plan  (solve/solve specs)
        dry   (boundary/dry-run plan nil)]
    (testing "a dry-run reports what WOULD mount, with success and no construction"
      (is (true? (:ok? dry)))
      (is (pos? (count (:order dry))))
      (is (every? true? (map :success? (:mounted dry))))
      (is (every? #(= :skipped (:phase %)) (:mounted dry))
          "skipped is the no-effect phase: nothing was constructed or initialized"))))

;; =============================================================================
;; Layer 3 — ejection and cleanup
;; =============================================================================

(deftest ejection-removes-it-and-leaves-nothing-behind
  (let [dir   (project-dir)
        paths (inject/project-paths dir)
        spec  (->> (:specs (inject/manifests-under paths))
                   (filter #(= addon/addon-id-value (:addon/id %)))
                   first)
        host  (mport/atom-mount-host)
        _     (boundary/mount! (solve/solve [spec]) host)
        live  (mport/registered host addon/addon-id-value)]
    (testing "it is mounted, and a run really reached its private service"
      (is (p/addon? live))
      (let [{:keys [content]} ((:handler (first (p/tools live))) {"command" "receipt"})
            payload (wire/read-edn (:text (first content)))]
        (is (= :passed (get-in payload [:ok :preview/verdict])))
        (is (= 4 (get-in payload [:ok :preview/observations]))))
      ;; the declared workflow creates then deletes, so the store NETS to empty.
      ;; The honest proof that the run reached the service is the dispatch
      ;; counter, not a leftover row: 2 steps, 2 dispatches.
      (is (= 2 @(-> live :state deref :calls))
          "both steps really dispatched")
      (is (= {} @(-> live :state deref :store))
          "create-then-delete nets the store back to empty"))
    (testing "teardown! shuts it down and preserves data as an invariant"
      (let [td (boundary/teardown! host [addon/addon-id-value])]
        (is (= [addon/addon-id-value] (:torn-down td)))
        (is (true? (:teardown/data-preserved? td)))))
    (testing "unregister! plugs it out of the host registry"
      (let [un (boundary/unregister! host [addon/addon-id-value])]
        (is (= [addon/addon-id-value] (:unregistered un)))
        (is (empty? (:unsupported un)))
        (is (empty? (:errors un)))))
    (testing "and the host holds nothing for that id any more"
      (is (nil? (mport/registered host addon/addon-id-value))))
    (testing "shutdown cleared the observations: a stopped addon retains no run"
      (is (= {} @(-> live :state deref :store)))
      (is (= 0 @(-> live :state deref :calls)))
      (is (= :down (:status (p/health live)))))))

(deftest ejection-is-idempotent-and-safe-on-unknown-ids
  (let [host (mport/atom-mount-host)]
    (testing "unregistering something never mounted is a no-op, not an error
              (IMountUnregister documents discarding an unknown id as idempotent,
              so the host reports it unregistered and raises nothing)"
      (let [un (boundary/unregister! host ["hive.acceptance-replay-preview"])]
        (is (= ["hive.acceptance-replay-preview"] (:unregistered un)))
        (is (empty? (:unsupported un)))
        (is (empty? (:errors un)))
        (is (nil? (mport/registered host "hive.acceptance-replay-preview")))))
    (testing "teardown of nothing reports the no-nuke invariant and no error"
      (let [td (boundary/teardown! host [])]
        (is (= [] (:torn-down td)))
        (is (true? (:teardown/data-preserved? td)))))))
