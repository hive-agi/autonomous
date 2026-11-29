(ns autonomous.acceptance.browser-witness
  "Adapt trusted structured browser witnesses from a Hive CLJS RunReport to Autonomous observations.

   This namespace has no hive-cljs dependency. The host supplies a capture
   function that projects report witnesses and binds them to the explicit
   Autonomous run id for the same host invocation, because a Hive CLJS
   RunReport carries no Autonomous run id. The adapter forwards raw request
   values; Autonomous evaluates them against the declared expectation."
  (:require [autonomous.acceptance.readback :as readback]
            [autonomous.domain.answer :as answer]))

(def capability :cap/browser)

(defn- refusal [code message data]
  (answer/refusal code message data))

(defn- browser-value [obligation capture request]
  (let [status (:request/status request)]
    (cond-> {:browser/capture capture}
      (or (= :dispatched obligation) (nil? request) (some? status))
      (assoc :expect/present (some? request))
      request (assoc :browser/request request
                     :browser/correlation (:request/correlation request)
                     :browser/at (:request/at request))
      (some? status) (assoc :expect/status status))))

(defn- observation [run-id obligation witness]
  (let [request (:witness/request witness)
        capture (:witness/capture witness)]
    (when (and (= :browser (:witness/source witness))
               (map? capture)
               (or request (= 0 (:dropped capture))))
      {:observed/run run-id
       :observed/source :browser
       :observed/obligation obligation
       :observed/request (:request/correlation request)
       :observed/value (browser-value obligation capture request)
       :observed/at (or (:request/at request)
                        (:capture/at witness))
       :observed/detail (when request
                          (str "browser request " (:request/method request)
                               " " (:request/origin request) (:request/path request)
                               " -> " (:request/status request)))})))

(defn- view-observation [run-id obligation view]
  (when (map? view)
    {:observed/run run-id
     :observed/source :browser
     :observed/provenance :browser-view
     :observed/obligation obligation
     :observed/request (:view/correlation view)
     :observed/value {:browser/view view}}))

(defn- observations-from [run-id checked allowed snapshot]
  (answer/ok
   (into []
         (keep (fn [obligation]
                 (when (contains? allowed obligation)
                   (if (contains? readback/browser-view-obligations obligation)
                     (view-observation run-id obligation (get-in snapshot [:views obligation]))
                     (when-let [witness (get-in snapshot [:witnesses obligation])]
                       (observation run-id obligation witness))))))
         checked)))

(defn- process-snapshot [run-id checked allowed snapshot]
  (cond
    (nil? snapshot)
    (answer/ok [])

    (not= run-id (:run/id snapshot))
    (refusal :browser/foreign-run
             "browser capture belongs to a different Autonomous run"
             {:expected-run run-id :reported-run (:run/id snapshot)})

    (not (:available? snapshot))
    (answer/ok [])

    :else
    (observations-from run-id checked allowed snapshot)))

(defn- observe-run [capture run-id checked allowed op]
  (cond
    (nil? run-id)
    (refusal :browser/missing-run
             "browser evidence requires an Autonomous run identity"
             {})

    (not (fn? capture))
    (answer/ok [])

    :else
    (let [snapshot (capture {:run/id run-id
                             :step/id (:step/id op)
                             :op/id (:op/id op)})]
      (process-snapshot run-id checked allowed snapshot))))

(def ^:private network-obligations #{:dispatched :route-answered})

(defn report-capture
  "Project one Hive CLJS RunReport into the capture envelope consumed by adapter.

   linked-checks maps Autonomous obligations to caller-selected check ids. Only
   supported network obligations and unique report matches are linked. Missing
   or duplicated matches are omitted, never represented as an absence witness.
   The host witness record is retained unchanged."
  [run-id linked-checks report]
  (let [steps (:run/steps report)
        linked-counts (frequencies (vals linked-checks))
        available? (sequential? steps)
        witnesses
        (reduce-kv
         (fn [out obligation check-id]
           (if (or (not (contains? network-obligations obligation))
                   (nil? check-id)
                   (not= 1 (get linked-counts check-id))
                   (not available?))
             out
             (let [matches (into []
                                 (keep (fn [step]
                                         (let [witness (:step/witness step)]
                                           (when (= check-id (:witness/check-id witness))
                                             witness))))
                                 steps)]
               (if (= 1 (count matches))
                 (assoc out obligation (first matches))
                 out))))
         {}
         linked-checks)]
    {:run/id run-id
     :available? available?
     :witnesses witnesses}))

(defn adapter
  "Create an Autonomous browser-network adapter from injected host ports.

   capture receives {:run/id .. :step/id .. :op/id ..} and returns a trusted,
   run-bound snapshot {:run/id .. :available? true :witnesses {obligation
   {:witness/source :browser :witness/capture .. :witness/request ..}}}. The
   host projects the matching witness record from the hive-cljs run-plan report
   and binds it to this run; run-plan itself does not carry Autonomous identity.
   The host can include :views keyed by :app-state or :rendered. These carry
   the measured record and :view/correlation from the captured response.
   Rendered samples also carry :view/visible?."
  [{:keys [id capture obligations]}]
  (let [supported (into network-obligations readback/browser-view-obligations)
        allowed (set (filter supported obligations))
        observe (fn [op ctx]
                  (observe-run capture
                               (:run/id ctx)
                               (:step/checked ctx)
                               allowed
                               op))]
    {:adapter/id (or id :autonomous.acceptance/browser-witness)
     :adapter/capability capability
     :adapter/observe observe}))
