(ns autonomous.acceptance.receipt
  "Run one planned case over application adapters and seal what happened into a
   portable receipt that replays offline.

   This is the APPLICATION-FACING WRAPPER, deliberately narrower than the
   scenario compiler: `autonomous.acceptance.plan` turns a declaration into a
   data-only plan and knows nothing about adapters, runs or receipts. Here a
   plan is EXECUTED and what happened is recorded. Either side is usable alone.

   Five rules, each one a way an acceptance report lies:

     1. Validate BEFORE any effect. A case declaring a capability no adapter
        provides is refused (:missing-adapter) and NOT ONE STEP is dispatched.

     2. An adapter only OBSERVES. It reports a value and a provenance, never a
        verdict and never the expectation. The DECLARED outcome comes from the
        plan and is compared by `expectation-verdict`, so a response that
        arrived is not by itself a pass.

     3. Identity the adapter reports is KEPT. A claim contradicting the plan's
        check (run, operation, revision, source) is :contradictory-identity, not
        silently relabelled. Only what the port owns -- evidence id, case, step
        -- is stamped here, so a browser or Compose join can still see what the
        adapter claimed.

     4. The pin is the plan itself: receipts match on FULL canonical plan
        equality, never on the 32-bit digest, which can collide and is a printed
        label only.

     5. Replay reads stored observations and calls nothing. It takes no adapter
        and no request, so it cannot reach the application; its verdict is
        re-derived by the SAME injected pure diagnosis.

   The diagnosis is an injected pure PORT -- `[run-id checks run] -> report`, the
   shape `hive-test.evidence/diagnose` answers -- so no unreleased coordinate is
   required and a host or a caller may supply it. Pure: the only effect is the
   adapter fn the caller supplied."
  (:require [autonomous.acceptance.adapter :as adapter]
            [autonomous.acceptance.log :as log]
            [autonomous.acceptance.readback :as readback]
            [autonomous.acceptance.readiness :as readiness]
            [autonomous.acceptance.trace :as trace]
            [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]))

;; =============================================================================
;; Vocabulary
;; =============================================================================

(def receipt-format
  "The receipt format this namespace writes, and the only one `replay` accepts."
  "autonomous.acceptance.receipt/1")

(def capability-source
  "The observation provenance each capability supplies. A browser adapter is
   OPTIONAL: selected only by a capability a case actually declares."
  {:cap/service :api
   :cap/browser :browser})

(def default-capability
  "What an operation is when it declares none."
  :cap/service)

(def verdicts
  "The verdicts a receipt may carry."
  #{:passed :failed :incomplete})

(def obligation-layers
  "Which boundary an obligation sits on. An obligation absent from this table is
   REFUSED rather than guessed: a wrong layer points a reader at the wrong
   component."
  {:route-answered       :api
   :effect-written       :persistence
   :effect-deleted       :persistence
   :readback-independent :persistence
   :readback-absent      :persistence
   :app-state            :read-model
   :rendered             :render
   :dispatched           :client
   :fixture-ready        :infrastructure
   :trace-observed       :infrastructure
   :log-observed         :infrastructure})

(def absent-obligations
  "Obligations whose declared outcome is that something is NOT there."
  #{:readback-absent})

(def readback-obligations
  "Obligations that must be witnessed by an INDEPENDENT read, not by the write
   that made the thing. A readback witnessed by its own dispatch is the write
   grading its own homework, so it is refused."
  #{:readback-independent :readback-absent})

;; =============================================================================
;; A stable digest (a printed label, never an equality test)
;; =============================================================================

(def ^:private hex-digits "0123456789abcdef")

#?(:clj  (defn- code-units [s] (map int (seq (str s))))
   :cljs (defn- code-units [s] (map #(.charCodeAt (str %) 0) (seq (str s)))))

(defn- hex32
  "`n` as exactly 8 lowercase hex digits. Repeated quotient and remainder only:
   no Math/pow and no long, so the same code is exact on JVM and JavaScript."
  [n]
  (loop [n n, acc (), i 0]
    (if (= i 8)
      (apply str acc)
      (recur (quot n 16) (cons (nth hex-digits (mod n 16)) acc) (inc i)))))

(defn digest
  "A stable 32-bit label for `s`, as 8 lowercase hex digits. A polynomial hash
   with multiplier 31 reduced mod 2^32: every intermediate stays under 2^37,
   which a JVM long and a JavaScript double both hold exactly.

   THIS IS NOT AN EQUALITY TEST. A 32-bit summary can collide; `same-pin?`
   compares the canonical plans themselves."
  [s]
  (hex32 (reduce (fn [h c] (mod (+ (* 31 h) c) 4294967296)) 7 (code-units s))))

(defn canonical
  "`x` with every map's and set's members ordered by printed form, so two equal
   values always print identical bytes. Map iteration order is not a guarantee."
  [x]
  (let [by-print (fn [a b] (compare (pr-str a) (pr-str b)))]
    (cond
      (map? x)    (into (sorted-map-by by-print) (map (fn [[k v]] [k (canonical v)])) x)
      (set? x)    (into (sorted-set-by by-print) (map canonical) x)
      (vector? x) (mapv canonical x)
      (seq? x)    (apply list (map canonical x))
      :else       x)))

;; =============================================================================
;; The contract pin: the plan itself, exactly
;; =============================================================================

(defn pin
  "The exact identity a receipt is written against. :pin/plan is the CANONICAL
   PLAN, so two receipts compare equal only when their plans are equal;
   :pin/plan-digest is a label for a human or a log line."
  [plan]
  (let [p (canonical plan)]
    {:pin/workflow         (:workflow/id p)
     :pin/workflow-version (:workflow/version p)
     :pin/contract         (:workflow/contract p)
     :pin/plan             p
     :pin/plan-digest      (digest (wire/print-edn p))}))

(defn same-pin?
  "Do two pins name the same plan at the same revision?

   FULL equality of the canonical plans when both carry one. A pin without
   :pin/plan falls back to the named fields and the digest, which is weaker and
   says so; a caller needing proof compares pins that carry their plan."
  [a b]
  (let [pa (:pin/plan a)
        pb (:pin/plan b)]
    (if (and (some? pa) (some? pb))
      (= pa pb)
      (and (= (:pin/workflow a) (:pin/workflow b))
           (= (:pin/workflow-version a) (:pin/workflow-version b))
           (= (:pin/contract a) (:pin/contract b))
           (= (:pin/plan-digest a) (:pin/plan-digest b))))))

;; =============================================================================
;; Checks: the plan's obligations, projected for the diagnosis
;; =============================================================================

(defn- case-of [plan case-id]
  (some (fn [c] (when (= case-id (:case/id c)) c)) (:plan/cases plan)))

(defn- check-row
  "Project the declared check and its observation source for diagnosis."
  [revision source chk step response]
  (let [obligation (:check/obligation chk)
        layer (get obligation-layers obligation)
        target (:check/readback chk)
        fixture? (readiness/check? chk)
        trace? (trace/check? chk)
        log? (log/check? chk)
        before? (readback/unchanged-target? target)
        view? (readback/browser-view? chk)
        declared (:check/expect chk)]
    (cond
      (nil? layer)
      (answer/refusal :unknown-obligation
                      (str "obligation " (pr-str obligation) " has no declared boundary")
                      {:obligation obligation :known (vec (sort (keys obligation-layers)))})

      (and (or fixture? (contains? chk :check/fixture))
           (not (and fixture?
                     (readiness/fixture-pin? (:check/fixture chk))
                     (= {:expect/ready true} declared)
                     (not (contains? chk :check/readback)))))
      (answer/refusal :invalid-fixture-check
                      "readiness requires a fixture pin and an expectation of ready"
                      {:check/id (:check/id chk)})

      (and (or trace? (contains? chk :check/trace))
           (not (and trace? response
                     (trace/target? (:check/trace chk) (:op/route step))
                     (= {:expect/trace true} declared)
                     (not (contains? chk :check/readback)))))
      (answer/refusal :invalid-trace-check
                      "trace requires a service, pinned request and paired response check"
                      {:check/id (:check/id chk)})

      (and (or log? (contains? chk :check/log))
           (not (and log? response
                     (log/target? (:check/log chk) (:op/route step))
                     (= {:expect/log true} declared)
                     (not (contains? chk :check/readback)))))
      (answer/refusal :invalid-log-check
                      "log requires a service, pinned request and paired response check"
                      {:check/id (:check/id chk)})

      (and (contains? chk :check/readback)
           (not (and (= source (if before? :api :browser))
                     (if view?
                       (and (= :browser-response (:readback/record-source target))
                            (nil? (:readback/version-precision target)))
                       (= :readback-independent obligation))
                     (readback/target? target (:op/route step))
                     response
                     (map? declared)
                     (true? (:expect/present declared))
                     (if before?
                       (= declared {:expect/present true :expect/unchanged true})
                       (= #{:expect/present :expect/value} (set (keys declared)))))))
      (answer/refusal :invalid-readback-check
                      "joined readback requires a response, compatible record target and expectation"
                      {:check/id (:check/id chk)})

      :else
      (answer/ok
       (cond-> {:check/id         (:check/id chk)
                :check/case       (:op/case step)
                :check/step       (:step/id step)
                :check/operation  (:op/id step)
                :check/obligation obligation
                :check/revision   revision
                :check/layer      layer
                :check/want       (if (contains? absent-obligations obligation)
                                    :absent :present)
                :check/sources    #{(cond log? :log
                                          (or fixture? trace?) :harness
                                          (readback/persistence-check? chk) :db
                                          :else source)}
                :check/declared   declared}
         fixture? (assoc :check/fixture (:check/fixture chk))
         trace? (assoc :check/trace (:check/trace chk) :check/response response
                       :check/response-source source)
         log? (assoc :check/log (:check/log chk) :check/response response
                     :check/response-source source)
         target (assoc :check/readback target :check/response response))))))

(defn- paired-response [checks step]
  (let [matches (filterv #(and (= step (:check/step %))
                               (= :route-answered (:check/obligation %))) checks)
        response (first matches)
        status (get-in response [:check/expect :expect/status])]
    (when (and (= 1 (count matches)) (some? (:check/id response)) (int? status))
      {:check/id (:check/id response) :expect/status status})))

(defn- checks-into [revision steps checks]
  "Fold `checks` into plan rows, short-circuiting on the first refusal."
  (reduce
   (fn [acc chk]
     (answer/bind
      acc
      (fn [rows]
        (let [step (get steps (:check/step chk))]
          (if (nil? step)
            (answer/refusal :unknown-step
                            (str "check " (pr-str (:check/id chk))
                                 " names a step the case does not run")
                            {:check/id (:check/id chk)
                             :steps    (vec (keys steps))})
            (answer/bind
             (check-row revision
                        (get capability-source
                             (or (:op/capability step) default-capability)
                             :api)
                        chk step
                        (when (or (:check/readback chk) (trace/check? chk) (log/check? chk))
                          (paired-response checks (:step/id step))))
             #(answer/ok (conj rows %))))))))
   (answer/ok [])
   checks))

(defn checks-of
  "Ok of the portable checks of `case-id` in `plan`, or a refusal.

   Refusals: :unknown-case, :unsupplied-contract (a check with no revision
   cannot be read against anything), :unknown-step, :unknown-obligation."
  [plan case-id]
  (let [case     (case-of plan case-id)
        revision (get-in plan [:workflow/contract :contract/version])]
    (cond
      (nil? case)
      (answer/refusal :unknown-case
                      (str "the plan runs no case " (pr-str case-id))
                      {:want  case-id
                       :known (mapv :case/id (:plan/cases plan))})

      (nil? revision)
      (answer/refusal :unsupplied-contract
                      (str "the plan names no contract revision; its checks"
                           " cannot be read against anything")
                      {:workflow (:workflow/id plan)})

      :else
      (checks-into revision
                   (into {} (map (juxt :step/id identity)) (:case/steps case))
                   (:case/checks case)))))

;; =============================================================================
;; The declared outcome, evaluated against what the adapter reported
;; =============================================================================

(def expectation-keys
  "The forms a declaration may take. Anything else cannot be judged, and an
   unjudgeable declaration produces NO evidence rather than a guessed verdict."
  #{:expect/status :expect/refusal :expect/present})

(defn- compare-key
  "Compare one declared key with what the adapter reported for it: :ok, :fail,
   or nil when the adapter reported nothing comparable."
  [declared value k]
  (let [want     (get declared k)
        reported (get value k ::none)]
    (cond
      (= reported ::none) nil
      (= want reported)   :ok
      :else               :fail)))

(defn expectation-verdict
  "The verdict the PLAN's declaration gives for one observation, or nil.

   This is the independent evaluator at the adapter seam: it reads the
   declaration (from the plan) and the value (from the adapter) and nothing
   else. No expectation is ever derived from an observation, so a service
   answering 409 where the plan declared 201 FAILS even though a response
   arrived.

   A contradiction on a supported field fails the check. A pass requires an
   observation for every supported field in the declaration. An incomplete
   observation without a contradiction yields nil."
  [declared value]
  (let [declared (select-keys declared expectation-keys)]
    (when (and (seq declared) (map? value))
      (let [verdicts (mapv #(compare-key declared value %) (keys declared))]
        (cond
          (some #{:fail} verdicts) :fail
          (every? #{:ok} verdicts) :ok)))))

(defn observed-value
  "The diagnosis's :evidence/observed for `verdict` on `obligation`. The two
   evaluators must agree: a check wanting :absent is satisfied by an observation
   of :absent, so a declaration MET on an absence obligation is observed
   :absent, not :ok. A declaration MISSED is :fail either way."
  [obligation verdict]
  (if (= :fail verdict)
    :fail
    (if (contains? absent-obligations obligation) :absent :ok)))

;; =============================================================================
;; Observations: identity kept, contradictions refused
;; =============================================================================

(def identity-fields
  "What an adapter may claim about where an observation came from, and the
   evidence key each claim lands on."
  [[:observed/run       :evidence/run]
   [:observed/operation :evidence/operation]
   [:observed/revision  :evidence/revision]
   [:observed/source    :evidence/source]])

(defn- declared-for
  "What the plan's check says the corresponding evidence field must be."
  [chk run-id k]
  (case k
    :observed/run       run-id
    :observed/operation (:check/operation chk)
    :observed/revision  (:check/revision chk)
    :observed/source    (first (:check/sources chk))))

(defn- contradictory
  "The first identity claim in `obs` that contradicts `chk`, or nil."
  [chk run-id obs]
  (some (fn [[claim ev-k]]
          (let [reported (get obs claim ::none)]
            (when (and (not= reported ::none)
                       (not= reported (declared-for chk run-id claim)))
              {:field    claim
               :evidence ev-k
               :reported reported
               :declared (declared-for chk run-id claim)})))
        identity-fields))

(defn- provenance-of [obs]
  (or (:observed/provenance obs)
      :dispatch))

(defn- request-value [check value]
  (let [request-key (when (contains? #{:route-answered :dispatched} (:check/obligation check))
                      (case (first (:check/sources check))
                        :browser :browser/request
                        :api :api/request
                        nil))]
    (if (and request-key (map? value) (contains? value request-key))
      (let [request (get value request-key)
            status (:request/status request)
            api? (= :api/request request-key)
            refusal (:response/refusal request)
            answered? (and (int? status) (<= 100 status 599))]
        (cond-> (dissoc value :expect/present :expect/status)
          api? (dissoc :expect/refusal)
          (and api? answered? (string? refusal) (seq refusal)) (assoc :expect/refusal refusal)
          answered? (assoc :expect/status status)
          (or answered? (and (= :dispatched (:check/obligation check)) (map? request)))
          (assoc :expect/present true)))
      value)))

(defn- observation-verdict [run-id check value]
  (let [declared (:check/declared check)]
    (if (readiness/check? check)
      (compare-key declared (readiness/measured-value run-id check value) :expect/ready)
      (expectation-verdict declared (request-value check value)))))

(defn- evidence-row
  "One observation as evidence. The wrapper stamps only what the port owns (the
   id, the case, the step); every identity claim the adapter made is kept.

   A readback claiming it came from the dispatch is refused: the write would be
   grading itself. Joined browser views retain the raw sample for verification
   against the response. Other observations need a judgeable expectation."
  [run-id chk step obs]
  (let [obligation (:check/obligation chk)
        view?      (readback/browser-view? chk)
        verdict    (when-not view?
                     (observation-verdict run-id chk (:observed/value obs)))
        shown      (provenance-of obs)]
    (cond
      (and (nil? verdict) (not view?))
      (answer/ok nil)

      (and (contains? readback-obligations obligation) (not= :readback shown))
      (answer/refusal
       :unindependent-readback
       (str "obligation " (pr-str obligation) " was witnessed by " (pr-str shown)
            "; a readback must come from an independent read, not the write")
       {:obligation obligation :step (:step/id step) :provenance shown})

      :else
      (answer/ok
       (into (cond-> {:evidence/id         [run-id (:step/id step) obligation]
              :evidence/run        run-id
              :evidence/check-id   (:check/id chk)
              :evidence/case       (:check/case chk)
              :evidence/step       (:step/id step)
              :evidence/obligation obligation
              :evidence/operation  (:check/operation chk)
              :evidence/request    (or (:observed/request obs) (:op/id step))
              :evidence/revision   (:check/revision chk)
              :evidence/source     (first (:check/sources chk))
              :evidence/declared   (:check/declared chk)
              :evidence/value      (:observed/value obs)
              :evidence/provenance shown
              :evidence/at         (:observed/at obs)
              :evidence/detail     (:observed/detail obs)}
               verdict (assoc :evidence/observed (observed-value obligation verdict)))
             (keep (fn [[claim ev-k]]
                     (when-let [v (get obs claim)] [ev-k v])))
             identity-fields)))))

(defn- evidence-of-obs
  "The evidence rows ONE observation becomes, or the refusal it earns."
  [run-id by-obl in-step step obs]
  (let [obligation (:observed/obligation obs)
        chk        (get by-obl obligation)]
    (cond
      (nil? chk)
      (answer/refusal
       :undeclared-observation
       (str "the adapter observed " (pr-str obligation) " on step "
            (pr-str (:step/id step)) ", which the plan never declared there")
       {:obligation obligation
        :step       (:step/id step)
        :declared   (vec (sort (keep :check/obligation in-step)))})

      :else
      (if-let [bad (contradictory chk run-id obs)]
        (answer/refusal
         :contradictory-identity
         (str "the adapter reported " (pr-str (:field bad)) " as "
              (pr-str (:reported bad)) " where the plan's check pins "
              (pr-str (:declared bad)))
         (assoc bad :step (:step/id step)))
        (evidence-row run-id chk step obs)))))

(defn- evidence-of
  "The evidence rows one operation's observations become.

   An observation naming an obligation the plan never declared for this step is
   REFUSED: it cannot belong to any check here, and dropping it silently would
   hide an adapter measuring the wrong thing."
  [run-id checks step observations]
  (let [in-step (filterv #(= (:check/step %) (:step/id step)) checks)
        by-obl  (into {} (map (juxt :check/obligation identity)) in-step)]
    (reduce
     (fn [acc obs]
       (answer/bind
        acc
        (fn [rows]
          (answer/bind (evidence-of-obs run-id by-obl in-step step obs)
                       #(answer/ok (cond-> rows (some? %) (conj %)))))))
     (answer/ok [])
     observations)))

(defn- observe-step [selected read! run-id checks step]
  (let [in-step (filterv #(= (:check/step %) (:step/id step)) checks)
        db-checks (filterv readback/persistence-check? in-step)
        dispatch-checks (filterv (complement readback/persistence-check?) in-step)]
    (answer/bind
     (readback/before read! run-id db-checks)
     (fn [snapshots]
       (answer/bind
        (adapter/dispatch selected step
                          {:run/id run-id
                           :step/checked (into #{} (map :check/obligation) dispatch-checks)})
        (fn [observations]
          (answer/bind
           (evidence-of run-id dispatch-checks step observations)
           #(readback/collect read! run-id db-checks % snapshots))))))))

(defn- run-steps [selected read! case checks run-id]
  (reduce
   (fn [result step]
     (answer/bind result
                  (fn [evidence]
                    (answer/bind (observe-step selected read! run-id checks step)
                                 #(answer/ok (into evidence %))))))
   (answer/ok [])
   (:case/steps case)))

;; =============================================================================
;; Run
;; =============================================================================

(defn- port-problem
  "Why `diagnosis` is not a usable port, or nil."
  [diagnosis]
  (when-not (fn? diagnosis)
    {:problem ":diagnosis must be a fn of [run-id checks run]"}))

(defn- seal [run-id case-id plan checks {:keys [evidence sensors]} report]
  {:receipt/format       receipt-format
   :receipt/run          run-id
   :receipt/case         case-id
   :receipt/pin          (pin plan)
   :receipt/checks       checks
   :receipt/observations evidence
   :receipt/sensors      sensors
   :receipt/report       report
   :receipt/verdict      (:report/status report)})

(defn- fixture-sample [probe run-id case-id]
  (when (fn? probe)
    (try
      (readiness/sample (probe {:run/id run-id :run/case case-id}))
      (catch #?(:clj Exception :cljs :default) _ nil))))

(defn- fixture-gate [probe run-id case-id checks application]
  (if (empty? checks)
    {:ready? true :evidence [] :sensors []}
    (let [sample (fixture-sample probe run-id case-id)
          rows (into [] (keep (fn [check]
                               (:ok (evidence-row run-id check {:step/id (:check/step check)}
                                                  {:observed/value sample
                                                   :observed/provenance :fixture-readiness}))))
                     checks)
          missing (remove (set (map :evidence/check-id rows)) (map :check/id checks))
          down (when (some #(= :fail (:evidence/observed %)) rows)
                 (keys (get-in sample [:fixture/readiness :readiness/not-ready])))
          affected (mapv :check/id application)
          sensors (mapv (fn [service]
                          {:sensor/id (keyword "sensor" service)
                           :sensor/run run-id
                           :sensor/status :dependency-failed
                           :sensor/dependency service
                           :sensor/witnesses affected})
                        (sort down))]
      {:ready? (not (or (seq down) (seq missing)))
       :evidence rows
       :sensors (cond-> sensors
                  (seq missing) (conj {:sensor/id :sensor/fixture-readiness
                                       :sensor/run run-id
                                       :sensor/status :absent
                                       :sensor/witnesses (into (vec missing) affected)}))})))

(defn- verify-observations [run-id checks evidence]
  (->> evidence
       (readback/verify run-id checks)
       (trace/verify run-id checks)
       (log/verify run-id checks)))

(defn- diagnostic-evidence [checks evidence]
  (->> evidence (readback/usable checks) trace/usable log/usable))

(defn- execute-with [diagnosis port plan run-id case-id checks]
  (answer/bind
   (adapter/select-adapters (:adapters port) plan)
   (fn [{:keys [selected]}]
     (let [gates (filterv readiness/check? checks)
           application (filterv (complement readiness/check?) checks)
           {:keys [ready? evidence sensors]} (fixture-gate (:readiness port) run-id case-id
                                                           gates application)
           app-checks (filterv #(not (or (trace/check? %) (log/check? %))) application)
           executed (if ready?
                      (run-steps selected (:readback port) (case-of plan case-id)
                                 app-checks run-id)
                      (answer/ok []))]
       (answer/bind
        executed
        (fn [observations]
          (let [observations (->> observations
                                  (trace/collect (:trace port) run-id application)
                                  (log/collect (:log port) run-id application))
                run {:evidence (into evidence (verify-observations run-id application observations))
                     :sensors (into (vec (:sensors port)) sensors)}]
            (answer/ok
             (seal run-id case-id plan checks run
                   (diagnosis run-id checks (update run :evidence #(diagnostic-evidence checks %))))))))))))

(defn run
  "Execute one case of `plan` over the port's adapters and seal the result.

   `port`    {:diagnosis fn :adapters [adapter ..] :sensors [sensor ..]
              :readback optional-fn :readiness optional-fn
              :trace optional-fn :log optional-fn}

   A fixture-ready check uses :readiness before application I/O. The port
   receives only the run and case and returns the measured fixture identity
   and service readiness. A missing or failing sample blocks execution.

   A trace-observed check passes the measured response identity to :trace
   after dispatch. The port returns projected spans for that request.
   A log-observed check similarly passes the response identity to :log,
   which returns projected log entries.

   The independent readback port receives the lookup identity after a joined
   check's response. Protected-record checks also read a baseline before dispatch.
   See autonomous.acceptance.readback/collect.
   `request` {:plan plan :run/id \"..\" :run/case kw}

   Ok of the receipt, or a refusal. Every refusal that can happen before an
   effect happens before one: :unsupplied-diagnosis, :unsupplied-identity,
   :unknown-case, :unsupplied-contract, :unknown-obligation, :invalid-adapter,
   :ambiguous-adapter, :unknown-capability, :missing-adapter."
  [port request]
  (let [diagnosis (:diagnosis port)
        plan      (:plan request)
        run-id    (:run/id request)
        case-id   (:run/case request)]
    (cond
      (port-problem diagnosis)
      (answer/refusal :unsupplied-diagnosis
                      (str "no diagnosis port was supplied; the run would have"
                           " no verdict")
                      (port-problem diagnosis))

      (nil? run-id)
      (answer/refusal :unsupplied-identity "a run must carry :run/id"
                      {:case case-id})

      :else
      (answer/bind (checks-of plan case-id)
                   #(execute-with diagnosis port plan run-id case-id %)))))

;; =============================================================================
;; Replay: the same verdict from stored observations, and no live call
;; =============================================================================

(defn- evidence-rows? [rows]
  (and (sequential? rows) (every? map? rows)))

(defn- receipt-problem
  "Why `receipt` is not a receipt this namespace can replay, or nil."
  [receipt]
  (cond
    (not (map? receipt))
    {:problem "a receipt is a map"}

    (not= receipt-format (:receipt/format receipt))
    {:problem (str "unknown receipt format " (pr-str (:receipt/format receipt)))
     :want    receipt-format}

    (nil? (:receipt/run receipt))
    {:problem "a receipt must carry :receipt/run"}

    (nil? (:receipt/case receipt))
    {:problem "a receipt must carry :receipt/case"}

    (not (sequential? (:receipt/checks receipt)))
    {:problem "a receipt must carry :receipt/checks"}

    (not (evidence-rows? (:receipt/observations receipt)))
    {:problem "a receipt must carry :receipt/observations as a sequence of maps"}

    (and (contains? receipt :receipt/sensors)
         (not (evidence-rows? (:receipt/sensors receipt))))
    {:problem "a receipt's :receipt/sensors must be a sequence of maps"}

    (not (contains? verdicts (get-in receipt [:receipt/report :report/status])))
    {:problem "a receipt's report must carry a known :report/status"
     :got     (get-in receipt [:receipt/report :report/status])}

    :else nil))

(defn- replay-checks-problem [receipt]
  (let [pin (:receipt/pin receipt)
        plan (:pin/plan pin)
        case-id (:receipt/case receipt)
        cases (:plan/cases plan)]
    (cond
      (not (and (map? plan) (sequential? cases) (every? map? cases)))
      {:problem "a receipt must carry its full plan pin"}

      (not= [(:pin/workflow pin) (:pin/workflow-version pin) (:pin/contract pin)]
            [(:workflow/id plan) (:workflow/version plan) (:workflow/contract plan)])
      {:problem "the pin identity disagrees with the embedded plan"}

      :else
      (let [case (case-of plan case-id)
            steps (:case/steps case)
            checks (:case/checks case)]
        (cond
          (not (and case (sequential? steps) (every? map? steps)
                    (sequential? checks) (every? map? checks)))
          {:problem "the pinned plan must carry the receipt case and its check definitions"}

          (not= (:receipt/checks receipt) (:ok (checks-of plan case-id)))
          {:problem "receipt checks must match the pinned plan"})))))

(defn- replay-facts [run-id checks observations]
  (let [by-id (into {} (map (juxt :check/id identity)) checks)]
    (into []
          (keep
           (fn [fact]
             (let [check (get by-id (:evidence/check-id fact))
                   obligation (:check/obligation check)]
               (when (and check
                          (= [(:check/case check) (:check/step check) obligation]
                             ((juxt :evidence/case :evidence/step :evidence/obligation) fact)))
                 (cond
                   (or (:check/readback check) (trace/check? check) (log/check? check)) fact

                   (and (readiness/check? check)
                        (not= :fixture-readiness (:evidence/provenance fact))) nil

                   (and (contains? readback-obligations obligation)
                        (not= :readback (:evidence/provenance fact))) nil

                   :else
                   (when-let [verdict (observation-verdict run-id check (:evidence/value fact))]
                     (assoc fact :evidence/observed (observed-value obligation verdict))))))))
          observations)))

(defn- replay-report [diagnosis receipt]
  (let [run-id (:receipt/run receipt)
        checks (:receipt/checks receipt)
        facts (verify-observations run-id checks (replay-facts run-id checks (:receipt/observations receipt)))
        report (diagnosis run-id checks
                          {:evidence (diagnostic-evidence checks facts)
                           :sensors  (vec (:receipt/sensors receipt))})
        stored (get-in receipt [:receipt/report :report/status])]
    {:replay/run     run-id
     :replay/verdict (:report/status report)
     :replay/stored  stored
     :replay/agrees? (= stored (:report/status report))
     :replay/report  report}))

(defn replay
  "Re-derive a receipt's verdict from the pinned plan, stored measurements and sensors.

   Nothing is dispatched: this function takes no adapters and no request, so it
   cannot reach the application. `expected` optionally names the identity the
   receipt must have -- {:run/id .. :pin {..}} -- and a receipt from another
   run, or one written against another plan or revision, is refused rather than
   replayed as if it were this one.

   Ok of {:replay/run :replay/verdict :replay/stored :replay/agrees?
   :replay/report}. `:replay/agrees?` false is a real answer, not an error: a
   diagnosis whose rules changed produces a different verdict from unchanged
   facts."
  [port receipt expected]
  (let [diagnosis (:diagnosis port)
        run-id    (:receipt/run receipt)
        want      (:run/id expected)
        wantp     (:pin expected)]
    (cond
      (port-problem diagnosis)
      (answer/refusal :unsupplied-diagnosis
                      (str "no diagnosis port was supplied; a replay would have"
                           " no verdict")
                      (port-problem diagnosis))

      :else
      (if-let [bad (or (receipt-problem receipt) (replay-checks-problem receipt))]
        (answer/refusal :malformed-receipt
                        (str "this is not a replayable receipt: " (:problem bad))
                        bad)
        (cond
          (and want (not= want run-id))
          (answer/refusal :foreign-run
                          (str "the receipt belongs to run " (pr-str run-id)
                               ", not " (pr-str want))
                          {:want want :got run-id})

          (and wantp (not (same-pin? wantp (:receipt/pin receipt))))
          (answer/refusal :pin-mismatch
                          (str "the receipt was written against another plan or"
                               " contract revision")
                          {:want wantp :got (:receipt/pin receipt)})

          :else
          (answer/ok (replay-report diagnosis receipt)))))))