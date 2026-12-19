(ns proved-todo.evidence
  "The evidence run of the proved todo machine, and the bundle it writes.

   Two checkers run through hive-domain's checker port (`hive-domain.checker`):

     :ansatz  the Ansatz kernel, every obligation of the compiled spec (the 96
              step laws and the inductive obligations of the 27 invariants)
     :tlc     TLC through recife, every invariant and liveness law of the
              machine, over its declared state domain

   The kernel ports are memoized, so the certificates the bundle carries come
   from the SAME kernel run the checker answered for: `proof/discharge` runs
   a second time over the cached ports, and no obligation is proved twice.
   The model-check and mutant parts of the bundle come from
   `hive-domain.prove/gather`; the `:tests` part is an exhaustive evaluation of
   every step law and invariant on the declared reachable states.

   Stamps are `hive-domain.evidence`'s, recomputed by its `audit`: `:proven`
   only with a kernel-verified certificate, `:model-checked` only with a TLC
   run that covered the law, `:tested` only with the evaluation recorded here.

   Modes (first argument):

     bundle   the correct machine; writes evidence/proved-todo.evidence.edn
     smoke    the correct machine, kernel limited to live-bounded and the
              add-3 step laws; writes target/smoke.evidence.edn
     mutant   add-3's guard with the limit conjunct dropped; kernel limited to
              live-bounded; writes target/mutant.evidence.edn

   Exit 0 only when the bundle's `evidence/run-verdict` is `:verified`, TLC
   answered `:holds` for every law, no kernel obligation is `:violated`, and
   the kernel's `:holds` set equals the bundle's certified set."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [hive-domain.checker :as checker]
            [hive-domain.checker.ansatz]
            [hive-domain.checker.tlc]
            [hive-domain.core :as domain]
            [hive-domain.evidence :as evidence]
            [hive-domain.examples.todo :as todo]
            [hive-domain.expr :as expr]
            [hive-domain.mutate :as mutate]
            [hive-domain.proof :as proof]
            [hive-domain.prove :as prove]
            [hive-domain.recife-port :as recife-port]
            [hive-domain.state-domain :as state-domain]
            [hive-domain.tools :as tools]
            [proved-todo.spec :as spec]))

;; SPDX-License-Identifier: LicenseRef-Proprietary

(def class-dir
  "Where recife writes and AOT-loads the lowered namespace; on the classpath."
  (io/file "classes"))

;; ---------------------------------------------------------------------------
;; Specs
;; ---------------------------------------------------------------------------

(defn- field [k] [:get [:var :state] k])

(def mutated-transition
  "The transition whose guard the mutant run weakens."
  (keyword spec/run "add-3"))

(defn machine-spec
  "The spec the evidence is about: the todo machine under the example's ids
   (`spec/base-spec`), its 27 invariants, 96 step laws and 3 liveness laws.
   `spec/spec` adds the wire `:note` string, the flow labels and the compat
   and triple metadata on top; no guard and no law reads any of them, and
   recife has no string values, so TLC is run on the machine itself."
  []
  (spec/base-spec))

(defn mutant-spec
  "`machine-spec` with `add-3`'s limit conjunct dropped (the guard keeps only
   `next = 3`). Built by `todo/twin-spec :over-limit` under the example's ids,
   so the step laws, whose premise embeds each guard, are restated over the
   weakened guard; its state domain is the whole todo state type, so the
   over-limit state the weakened guard reaches is inside it. Throws unless
   `add-3`'s guard is the ONLY transition that differs from `machine-spec`."
  []
  (let [mutant (spec/twin :over-limit)
        guards #(update-vals (get-in % [:machines spec/machine-id :transitions]) :guard)
        before (guards (machine-spec))
        after (guards mutant)
        changed (set (filter #(not= (before %) (after %)) (keys before)))]
    (when-not (and (= (set (keys before)) (set (keys after)))
                   (= #{mutated-transition} changed)
                   (= [:= (field :next) 3] (after mutated-transition)))
      (throw (ex-info "the mutant must differ from the machine in add-3's guard only"
                      {:changed changed})))
    mutant))

;; ---------------------------------------------------------------------------
;; Kernel
;; ---------------------------------------------------------------------------

(defn memoized-ports
  "The live hive-ansatz ports with each call memoized, or nil without a
   kernel. A theorem is proved and its stored artifact re-checked once; a
   second `discharge` over these ports reads the first one's answers."
  [store]
  (when-let [{:keys [prover persist verify-artifact]} (tools/ansatz-ports store)]
    {:prover (memoize prover)
     :persist (memoize persist)
     :verify-artifact (memoize verify-artifact)}))

(defn- every-obligation [artifact]
  (merge (proof/obligations artifact) (proof/machine-obligations artifact)))

(defn kernel-ids
  "The obligation ids the kernel is asked for in `mode`: every one for a
   bundle; for smoke the 16 inductive obligations of live-bounded and the
   plain step laws of add-3; for the mutant the live-bounded obligations.

   An invariant's inductive obligations are sent ALL OR NONE.
   `proof/inductive-report` rules on the obligations that were attempted, so
   an invariant with only some of its steps attempted would read `:proven`
   from a fraction of its proof; `closed` drops any such partial group."
  [mode artifact]
  (let [live-bounded (keyword spec/run "live-bounded")
        all (every-obligation artifact)
        wanted? (case mode
                  :bundle (constantly true)
                  :smoke (fn [id o] (if (:invariant o)
                                      (= live-bounded (:invariant o))
                                      (str/ends-with? (name id) ".add-3.1")))
                  :mutant (fn [_ o] (= live-bounded (:invariant o))))
        picked (set (keep (fn [[id o]] (when (wanted? id o) id)) all))
        group (fn [o] (when (:invariant o) [(:machine o) (:invariant o)]))
        partial-groups (set (for [[id o] all
                                  :let [g (group o)]
                                  :when (and g (not (picked id))
                                             (some #(= g (group (get all %))) picked))]
                              g))]
    (vec (sort (remove #(contains? partial-groups (group (get all %))) picked)))))

(defn proved-artifact
  "`artifact` with `:proofs` and its assurance report, from `ids` discharged
   over `backend`, as `proof/prove!` builds it."
  [artifact backend ids]
  (let [ids (set ids)
        results (proof/discharge artifact backend (fn [id _] (contains? ids id)))]
    (-> artifact
        (assoc :proofs results)
        (assoc-in [:report :assurance] (proof/assurance artifact results)))))

;; ---------------------------------------------------------------------------
;; Tests: exhaustive evaluation on the declared states
;; ---------------------------------------------------------------------------

(defn evaluation-tests
  "Law id -> `{:seeds [] :trials n}` for every invariant and step law of the
   machine that holds on every declared state of `spec-value`, `n` the states
   where its premise holds. A law false on some state is left out and listed
   under `:refuted`."
  [spec-value]
  (let [states (get-in spec-value [:machines spec/machine-id :state-domain])
        laws (filter (fn [[_ law]] (#{:invariant :relation} (:kind law))) (:laws spec-value))
        run (fn [[id {:keys [when assert]}]]
              (let [applies (filter #(or (nil? when) (true? (expr/evaluate when {:state %})))
                                    states)
                    failing (remove #(true? (expr/evaluate assert {:state %})) applies)]
                [id (count applies) (empty? failing)]))
        results (map run laws)]
    {:tests (into (sorted-map)
                  (keep (fn [[id n ok?]] (when (and ok? (pos? n)) [id {:seeds [] :trials n}])))
                  results)
     :refuted (vec (sort (keep (fn [[id _ ok?]] (when-not ok? id)) results)))}))

;; ---------------------------------------------------------------------------
;; The run
;; ---------------------------------------------------------------------------

(defn- versions []
  (merge (tools/tool-versions)
         {:recife (tools/artifact-version "io.github.hive-agi" "recife")
          :hive-recife (tools/artifact-version "io.github.hive-agi" "hive-recife")}))

(defn- verdict-counts [answer]
  (frequencies (map :verdict (:results answer))))

(defn- stamps
  "Status -> count for the laws, the invariants and the liveness laws of the
   machine in `bundle`."
  [bundle]
  (let [{:keys [invariants liveness]} (get-in bundle [:machines spec/machine-id])]
    {:laws (frequencies (map :status (vals (:laws bundle))))
     :invariants (frequencies (map :status (vals invariants)))
     :liveness (frequencies (map :status (vals liveness)))}))

(defn run-evidence!
  "Run `mode` and write its bundle. Answers the summary map; `:ok?` is the
   exit gate."
  [mode]
  (let [spec-value (if (= :mutant mode) (mutant-spec) (machine-spec))
        artifact (domain/compile-domain spec-value)
        out (case mode
              :bundle (io/file "evidence")
              (io/file "target"))
        file (evidence/bundle-file out (case mode :bundle "proved-todo" (name mode)))
        store (io/file "target" "certificates" (name mode))
        ports (memoized-ports store)]
    (when-not ports
      (throw (ex-info "hive-ansatz and the Ansatz kernel are not on the classpath (alias :evidence)"
                      {:mode mode})))
    (let [ids (kernel-ids mode artifact)
          t0 (System/nanoTime)
          kernel (checker/check-machine-with {:checker :ansatz :machine artifact
                                              :properties ids :ports ports})
          kernel-ms (quot (- (System/nanoTime) t0) 1000000)
          proved (proved-artifact artifact (proof/ansatz-backend ports) ids)
          tlc (checker/check-machine-with {:checker :tlc :machine artifact
                                           :machine-id spec/machine-id
                                           :class-dir class-dir})
          {:keys [tests refuted]} (evaluation-tests spec-value)
          gathered (prove/gather proved
                                 (cond-> {:model-check (recife-port/port class-dir)}
                                   (not= :mutant mode) (assoc :mutants mutate/unjustified))
                                 {:versions (versions) :tests tests :seeds []})
          bundle (evidence/bundle proved (assoc gathered :module "proved-todo"))
          written (evidence/write! file bundle)
          verdict (evidence/run-verdict (:domain proved) bundle)
          holds (set (keep #(when (= :holds (:verdict %)) (:id %)) (:results kernel)))
          certified (set (keys (:certificates bundle)))
          violated (filterv #(= :violated (:verdict %)) (:results kernel))
          ok? (and (= :verified verdict) (true? (:ok? tlc)) (empty? violated)
                   (= holds certified))]
      {:mode mode
       :file (str written)
       :kernel {:asked (count ids) :verdicts (verdict-counts kernel) :ms kernel-ms
                :reasons (frequencies (keep (comp :reason val) (:proofs proved)))}
       :tlc {:verdict (:verdict tlc) :verdicts (verdict-counts tlc) :detail (:detail tlc)
             :violated (vec (keep #(when (= :violated (:verdict %)) (:id %)) (:results tlc)))}
       :tests {:recorded (count tests) :refuted refuted}
       :stamps (stamps bundle)
       :audit (evidence/audit bundle)
       :failures (frequencies (map :reason (:failures bundle)))
       :mutants (get-in bundle [:mutants spec/machine-id])
       :run-verdict verdict
       :certified=holds? (= holds certified)
       :ok? ok?})))

(defn -main [& [mode]]
  (let [mode (keyword (or mode "bundle"))
        summary (run-evidence! mode)]
    (binding [*print-namespace-maps* false]
      (doseq [[k v] (dissoc summary :ok?)]
        (println (str "EVIDENCE " (name k) ": " (pr-str v)))))
    (println (str "EVIDENCE RESULT: " (name mode) " "
                  (if (:ok? summary) "PASS" "FAIL") " (run-verdict "
                  (name (:run-verdict summary)) ", tlc " (name (get-in summary [:tlc :verdict])) ")"))
    (shutdown-agents)
    (flush)
    (System/exit (if (:ok? summary) 0 1))))
