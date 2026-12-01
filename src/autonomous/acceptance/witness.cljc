(ns autonomous.acceptance.witness
  "Judge a plan against ONE run's witnesses, and never count a success twice.

   A plan says which obligations a case must discharge. A run supplies
   witnesses: {:witness/obligation kw :witness/step kw :witness/evidence v}.

   The three ways a green report is manufactured are all refusals here:

     - a duplicated witness, so one observation settles one obligation twice;
     - one step discharging two obligations — a single success counted twice;
     - a witness for a step the plan never runs, or for an obligation it never
       declared — evidence that cannot belong to this plan at all.

   An obligation nothing discharged is :unwitnessed. A declared sensor that did
   not report :ok leaves the run :unmeasured — not disproved, just not
   measured. Never a pass.

   Pure. Data in, `autonomous.domain.answer` out."
  (:require [autonomous.domain.answer :as answer]))

(def sensors
  "The sensors a plan may declare."
  [:sensor/route :sensor/persisted :sensor/rendered])

(defn- defects
  "Everything wrong with `witnesses` against `plan`, each a named group."
  [{:keys [op/obligations op/steps]} witnesses]
  (let [required  (set obligations)
        planned   (set steps)
        by-ob      (group-by :witness/obligation witnesses)
        by-step    (group-by :witness/step witnesses)
        seen      (set (keys by-ob))
        unknown   (vec (sort (remove required seen)))
        fabricated (vec (sort (remove planned (set (keys by-step)))))
        duplicates (vec (sort (keep (fn [[o ws]] (when (< 1 (count ws)) o)) by-ob)))
        shared    (vec (sort (keep (fn [[s ws]]
                                     (let [os (vec (sort (distinct (map :witness/obligation ws))))]
                                       (when (< 1 (count os))
                                         {:step s :obligations os})))
                                   by-step)))
        unwitnessed (vec (sort (remove seen required)))]
    {:unknown unknown :fabricated fabricated :duplicates duplicates
     :shared shared :unwitnessed unwitnessed}))

(defn verify
  "Verify `witnesses` against the plan's obligations over the steps it runs.
   Ok of {:verified? true :discharged {obligation witness} :evidence [...]},
   or the first defect as a refusal."
  [{:keys [op/id op/obligations] :as plan} witnesses]
  (let [{:keys [unknown fabricated duplicates shared unwitnessed]} (defects plan witnesses)]
    (cond
      (seq unknown)
      (answer/refusal :undeclared-obligation
                      (str "the run reports obligations " (pr-str unknown)
                           " this plan never declared")
                      {:unknown unknown :declared (vec obligations)})

      (seq fabricated)
      (answer/refusal :fabricated-witness
                      (str "the run reports witnesses for steps " (pr-str fabricated)
                           " that this plan does not run")
                      {:steps fabricated :planned (vec (:op/steps plan))})

      (seq duplicates)
      (answer/refusal :duplicate-witness
                      (str "obligations " (pr-str duplicates)
                           " are each witnessed more than once")
                      {:duplicates duplicates})

      (seq shared)
      (answer/refusal :shared-step
                      (str "steps " (pr-str (mapv :step shared)) " each discharge"
                           " more than one obligation; one success cannot settle two")
                      {:shared shared})

      (seq unwitnessed)
      (answer/refusal :unwitnessed
                      (str "obligations " (pr-str unwitnessed) " were never witnessed")
                      {:missing unwitnessed
                       :witnessed (vec (sort (distinct (map :witness/obligation witnesses))))})

      :else
      (answer/ok
       {:plan/id     id
        :verified?  true
        :discharged (into {} (map (fn [[o ws]] [o (first ws)]))
                          (group-by :witness/obligation witnesses))
        :evidence   (vec witnesses)}))))

(defn measure
  "Fold a run's sensor reports into a verdict.

   `reports` is a seq of {:sensor/id kw :sensor/status :ok|:missing|:error}.
   A declared sensor that did not report :ok makes the run :unmeasured."
  [plan reports]
  (let [declared (vec (:op/sensors plan))
        seen     (into {} (map (juxt :sensor/id :sensor/status)) reports)
        missing  (vec (remove #(= :ok (get seen %)) declared))]
    (if (seq missing)
      (answer/refusal :unmeasured
                      (str "sensors " (pr-str missing) " did not report; the run"
                           " is unmeasured, not passing")
                      {:missing missing :reported (select-keys seen declared)})
      (answer/ok {:plan/id (:op/id plan) :measured? true
                  :sensors (select-keys seen declared)}))))
