(ns autonomous.acceptance.plan
  "Compile declared workflows into a deterministic, data-only scenario plan.

   A plan is EDN: no functions, no closures, no ordering by map iteration.
   Every identity below is derived from the DECLARATION, never from a run, so
   the same declaration always yields the same bytes and two runs can be
   compared by identity.

     :workflow/id    the workflow the cases belong to
     :case/id        one persona x one intent (a writer case, a denial case)
     :step/id        one ordered position in a case
     :op/id          the operation a step invokes
     :check/id       one expectation a case must discharge

   An operation is resolved by `autonomous.acceptance.binding/resolve-binding`.
   A case that cannot resolve every step is REFUSED whole — a half-planned case
   that still runs is exactly the failure this compiler exists to prevent.

   Pure. Data in, `autonomous.domain.answer` out."
  (:require [autonomous.acceptance.authority :as authority]
            [autonomous.acceptance.binding :as binding]
            [autonomous.acceptance.route :as route]
            [autonomous.acceptance.wire :as wire]
            [autonomous.domain.answer :as answer]))

(defn- step-ids
  "Stable step identity: the case id and the declared step name."
  [case-id step]
  (keyword (namespace case-id) (str (name case-id) "." (name step))))

(defn- check-id
  "Stable check identity: case, STEP and obligation.

   The step must be in the id: two operations in one case can both discharge
   `route-answered` (a create and a delete each answer a route), and a
   case.obligation id would give those two checks the SAME identity — one
   verdict silently overwriting the other in any map keyed by :check/id."
  [case-id step obligation]
  (keyword (namespace case-id)
           (str (name case-id) "." (name step) "." (name obligation))))

(defn- resolve-step
  "Resolve one declared step into an operation, carrying its stable ids."
  [ctx case-id idx decl]
  ;; :step and :binding are this compiler's OWN vocabulary, so a declaration
  ;; may spell them bare or namespaced; read either rather than destructure
  (let [step    (or (:step/name decl) (:step decl))
        binding (or (:step/binding decl) (:binding decl))
        capability (:step/capability decl)]
    (answer/bind
     (binding/resolve-binding ctx (assoc binding
                                         :binding/case case-id
                                         :binding/step (step-ids case-id step)
                                         :binding/index idx))
     (fn [op]
       (answer/ok
        (cond-> (assoc op
                       :step/id    (step-ids case-id step)
                       :step/index idx
                       :step/name  step)
          capability (assoc :op/capability capability)))))))

(defn- plan-case
  "Resolve every step of `case` and attach its checks. Any refusal aborts the
   whole case with that refusal."
  [ctx case]
  ;; spelled out, not destructured: `case/id` in a :keys vector binds the
  ;; UNQUALIFIED :id and reads nil — the same trap on every namespaced key
  (let [id      (:case/id case)
        persona (:case/persona case)
        ctx     (assoc ctx :case/persona persona)
        ;; a declaration may spell these namespaced or bare; accept either, so
        ;; a fixture written plainly is not silently an empty case
        steps   (or (:case/steps case) (:steps case))
        expects (or (:case/expects case) (:expects case))
        resolved (reduce (fn [acc [idx decl]]
                           (answer/bind acc (fn [ops]
                                              (answer/bind (resolve-step ctx id idx decl)
                                                           #(answer/ok (conj ops %))))))
                         (answer/ok [])
                         (map-indexed vector steps))]
    (answer/bind resolved
                 (fn [ops]
                   (answer/ok
                    {:case/id      id
                     :case/persona persona
                     :case/steps   ops
                     :case/checks  (mapv (fn [c]
                                           ;; bare or namespaced, read either; and the
                                           ;; STEP goes into the id so two operations that
                                           ;; both discharge `route-answered` cannot collide
                                           (let [obligation (or (:check/obligation c) (:obligation c))
                                                 step       (or (:check/step c) (:step c))]
                                             (cond-> {:check/id         (check-id id step obligation)
                                                      :check/step       (step-ids id step)
                                                      :check/obligation obligation
                                                      :check/on         :check/pass
                                                      :check/expect     (get c :check/expect
                                                                            (get expects obligation))}
                                               (contains? c :check/readback)
                                               (assoc :check/readback (:check/readback c))

                                               (contains? c :check/fixture)
                                               (assoc :check/fixture (:check/fixture c))

                                               (contains? c :check/trace)
                                               (assoc :check/trace (:check/trace c))

                                               (contains? c :check/log)
                                               (assoc :check/log (:check/log c)))))
                                         (or (mapcat :checks steps) []))
                     :case/intent  (:case/intent case)})))))

(defn generate
  "Compile `workflow` into a plan.

   `workflow` is data:

     {:workflow/id      :wf/…
      :workflow/version \"…\"
      :workflow/contract anchor-or-nil
      :workflow/app     {:app/controls {…} :app/routes […] :app/transitions {…}
                         :app/new-form-markers [\"blank\"]}
      :workflow/cases   [{:case/id … :case/persona … :case/intent … :case/steps […]}]}

   A step's check can supply :check/expect. Otherwise it uses the case's
   expectation for that obligation."
  [workflow]
  ;; every key spelled out: a `:keys [workflow/id]` vector binds the
  ;; UNQUALIFIED :id and reads nil, which silently plans an empty workflow
  (let [id      (:workflow/id workflow)
        version (:workflow/version workflow)
        app     (:workflow/app workflow)
        cases   (:workflow/cases workflow)
        ;; resolve-binding reads bare :controls/:routes/:transitions/:contract;
        ;; the workflow declares them under :app/* so a plan and its app
        ;; declaration stay visibly the same document
        ctx (merge {:controls    (:app/controls app)
                    :routes      (:app/routes app)
                    :transitions (:app/transitions app)
                    :new-form-markers (:app/new-form-markers app)}
                   (:workflow/context workflow))
        planned (reduce (fn [acc c]
                          (answer/bind acc (fn [cs]
                                             (answer/bind (plan-case ctx c)
                                                          #(answer/ok (conj cs %))))))
                        (answer/ok [])
                        cases)]
    (answer/bind planned
                 (fn [cs]
                   (answer/ok
                    {:plan/format   "autonomous.acceptance.plan/1"
                     :workflow/id      id
                     :workflow/version version
                     :workflow/contract (:workflow/contract workflow)
                     ;; the anchors this plan was compiled against, by identity
                     ;; only: a reader can tell a wire change from an
                     ;; authority change from a route change
                     :plan/anchors     (cond-> {:wire (wire/format-line (:wire ctx))
                                                :authority (authority/format-line (:authority ctx))}
                                         (:route ctx) (assoc :route (route/format-line (:route ctx))))
                     :plan/cases       (vec cs)
                     :plan/summary     {:cases (count cs)
                                        :steps (reduce + (map (comp count :case/steps) cs))
                                        :checks (reduce + (map (comp count :case/checks) cs))}})))))
