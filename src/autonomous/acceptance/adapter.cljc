(ns autonomous.acceptance.adapter
  "Bind a plan's DECLARED capabilities to the adapters that can observe them.

   Two rules, because both are ways an acceptance run lies:

     1. Validate BEFORE any effect. A case that needs a capability nothing
        provides is refused (:missing-adapter) with the capability named, and
        no step is dispatched: nothing is clicked, nothing is written. A plan
        is checked against a registry, never against a live process.

     2. An adapter only OBSERVES. It is handed the resolved operation and
        answers observations; it is never handed the expectation. The
        expectation is declared by the plan and compared by
        `autonomous.acceptance.receipt/expectation-verdict`, so an adapter
        cannot manufacture a verdict by echoing back what it saw.

   An adapter is DATA - a map - so a browser adapter, a backend adapter and a
   hermetic in-process double are the same value to this namespace:

     {:adapter/id         :svc/reference
      :adapter/capability :cap/service
      :adapter/observe    (fn [op ctx] -> Answer of [{:observed/...} ...])}

   A browser adapter is OPTIONAL. It is selected by the plan's declared
   capabilities, so a service-only plan never requires one and never pays for
   one. Pure: no I/O. The :adapter/observe fn is the host's; everything here is
   value manipulation, so a plan can be validated with no adapter at all."
  (:require [autonomous.domain.answer :as answer]))

;; =============================================================================
;; Capabilities
;; =============================================================================

(def capabilities
  "The capabilities a plan may declare. A service-only case needs
   :cap/service; a case whose steps reach a browser needs :cap/browser too."
  {:cap/service "observe a backend operation: the route it answered, the
                 effect it wrote, the readback it made"
   :cap/browser "observe a browser: the request the page dispatched, the app
                 state it holds, the DOM it rendered"})

(def default-capability
  "What an operation is when it declares nothing: it is observed against the
   application's own service, not a browser."
  :cap/service)

;; =============================================================================
;; The adapter value
;; =============================================================================

(defn adapter?
  "Is `x` an adapter this namespace can dispatch through?"
  [x]
  (and (map? x)
       (keyword? (:adapter/id x))
       (keyword? (:adapter/capability x))
       (fn? (:adapter/observe x))))

;; =============================================================================
;; Registry: at most one adapter per capability
;; =============================================================================

(defn- duplicate-capability
  "The first capability two adapters both claim, or nil.

   Two adapters for one capability would decide silently which observation a
   check is judged on, so it is refused rather than ordered."
  [adapters]
  (loop [seen {} [a & more] adapters]
    (cond
      (nil? a) nil
      (contains? seen (:adapter/capability a))
      {:capability (:adapter/capability a)
       :ids        [(:adapter/id (get seen (:adapter/capability a))) (:adapter/id a)]}
      :else (recur (assoc seen (:adapter/capability a) a) more))))

(defn registry
  "Ok of {capability adapter} from `adapters`, or a refusal.

   Refuses :invalid-adapter (not an adapter), :unknown-capability (a capability
   this vocabulary does not name) and :ambiguous-adapter (two adapters for one
   capability)."
  [adapters]
  (let [adapters (vec adapters)
        bad      (first (remove adapter? adapters))]
    (if bad
      (answer/refusal :invalid-adapter
                      "an adapter needs an :adapter/id, an :adapter/capability and an :adapter/observe fn"
                      {:adapter-id (:adapter/id bad)})
      (let [unknown (seq (remove #(contains? capabilities (:adapter/capability %)) adapters))]
        (cond
          unknown
          (answer/refusal :unknown-capability
                          (str "capabilities " (pr-str (mapv :adapter/capability unknown))
                               " are not in the acceptance vocabulary")
                          {:unknown (vec (distinct (map :adapter/capability unknown)))
                           :known   (vec (sort (keys capabilities)))})

          :else
          (if-let [dup (duplicate-capability adapters)]
            (answer/refusal :ambiguous-adapter
                            (str "capability " (pr-str (:capability dup))
                                 " is served by two adapters; one check cannot be judged on two")
                            dup)
            (answer/ok (into {} (map (juxt :adapter/capability identity)) adapters))))))))

;; =============================================================================
;; What a plan requires
;; =============================================================================

(defn required
  "The capabilities `plan` needs: the union of every operation's
   :op/capability. An operation that declares none is a :cap/service op."
  [plan]
  (into #{}
        (map #(or (:op/capability %) default-capability))
        (mapcat :case/steps (:plan/cases plan))))

;; =============================================================================
;; Resolution: validate a plan against the registry, before any effect
;; =============================================================================

(defn select-adapters
  "Ok of {:required #{...} :selected {capability adapter}} for `plan` against
   `adapters`, or the first refusal.

   Named `select-adapters`, not `resolve`: this namespace has no business
   shadowing `clojure.core/resolve`.

   This is the gate that runs BEFORE a step is dispatched. :missing-adapter
   names exactly which capability nothing provides, so the caller learns what
   to register instead of watching a case half-run."
  [adapters plan]
  (answer/bind (registry adapters)
               (fn [reg]
                 (let [want    (required plan)
                       unknown (vec (sort (remove #(contains? capabilities %) want)))
                       missing (vec (sort (remove #(contains? reg %) want)))]
                   (cond
                     (seq unknown)
                     (answer/refusal :unknown-capability
                                     (str "the plan requires capabilities " (pr-str unknown)
                                          " that this vocabulary does not name")
                                     {:unknown unknown
                                      :known   (vec (sort (keys capabilities)))})

                     (seq missing)
                     (answer/refusal :missing-adapter
                                     (str "the plan requires " (pr-str missing)
                                          "; no adapter provides it, so no step was dispatched")
                                     {:missing  missing
                                      :required (vec (sort want))
                                      :provided (vec (sort (keys reg)))})

                     :else
                     (answer/ok {:required (into (sorted-set) want)
                                 :selected (select-keys reg (sort want))}))))))

;; =============================================================================
;; Dispatch: one operation through the adapter its capability selects
;; =============================================================================

(defn- guarded
  "Run the adapter's observer and contain a broken port: an exception or a
   non-Answer becomes a refusal carrying `:autonomous.acceptance.adapter/guard`,
   so a caller tells a broken adapter from an adapter that refused."
  [f]
  (try
    (let [a (f)]
      (if (and (map? a) (= 1 (count (select-keys a [:ok :error :pending]))))
        a
        (answer/refusal :adapter/broken
                        "an adapter must answer Ok or a refusal"
                        {:autonomous.acceptance.adapter/guard true})))
    (catch #?(:clj Throwable :cljs :default) e
      (answer/refusal :adapter/threw
                      (or (ex-message e) (str e))
                      {:autonomous.acceptance.adapter/guard true}))))

(defn guard-refusal?
  "True when Answer `a` is the refusal `guarded` made for a broken port."
  [a]
  (true? (get-in a [:error :data :autonomous.acceptance.adapter/guard])))

(defn dispatch
  "Observe operation `op` through the adapter selected for its capability.

   Ok of the adapter's observations (each a map of :observed/* fields), or a
   refusal: :missing-adapter when nothing was selected for the capability, or
   the adapter's own refusal."
  [selected op ctx]
  (let [cap (or (:op/capability op) default-capability)]
    (if-let [adapter (get selected cap)]
      (answer/bind (guarded #((:adapter/observe adapter) op ctx))
                   (fn [observations]
                     (if (sequential? observations)
                       (answer/ok (vec observations))
                       (answer/refusal :adapter/broken
                                       "an adapter must answer a seq of observations"
                                       {:capability cap
                                        :autonomous.acceptance.adapter/guard true}))))
      (answer/refusal :missing-adapter
                      (str "no adapter was resolved for " (pr-str cap))
                      {:missing [cap] :capability cap :op (:op/id op)}))))
