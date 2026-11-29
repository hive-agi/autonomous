(ns autonomous.acceptance.browser-witness
  "Adapt one run-bound hive-cljs browser capture to Autonomous observations.

   This namespace has no hive-cljs dependency. The host that owns the browser
   injects a capture function and the pure hive-cljs.network/judge function.
   The latter is called on the raw arm and raw events for this step; a verdict
   already produced by a runner is deliberately ignored."
  (:require [autonomous.domain.answer :as answer]))

(def capability :cap/browser)

(defn- refusal [code message data]
  (answer/refusal code message data))

(defn- browser-value [request]
  (cond-> {:expect/present (some? request)}
    request (assoc :expect/status (:request/status request)
                   :browser/request request
                   :browser/correlation (:request/correlation request)
                   :browser/at (:request/at request))))

(defn- observation [run-id obligation witness]
  (let [request (:witness/request witness)
        capture (:witness/capture witness)]
    (when (and (= :browser (:witness/source witness))
               (map? capture)
               (or request (= 0 (:dropped capture))))
      {:observed/run run-id
       :observed/source :browser
       :observed/obligation obligation
       :observed/value (browser-value request)
       :observed/at (or (:request/at request)
                        (:capture/at witness))
       :observed/detail (when request
                          (str "browser request " (:request/method request)
                               " " (:request/origin request) (:request/path request)
                               " -> " (:request/status request)))})))

(defn- observations-from [run-id checked allowed snapshot]
  (answer/ok
   (into []
         (keep (fn [obligation]
                 (when (contains? allowed obligation)
                   (when-let [witness (get-in snapshot [:witnesses obligation])]
                     (observation run-id obligation witness)))))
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

(defn adapter
  "Create an Autonomous browser-network adapter from injected host ports.

   capture receives {:run/id .. :step/id .. :op/id ..} and returns a trusted,
   run-bound snapshot {:run/id .. :available? true :witnesses {obligation
   {:witness/source :browser :witness/capture .. :witness/request ..}}}. The
   host projects the matching witness record from the hive-cljs run-plan report
   and binds it to this run; run-plan itself does not carry Autonomous identity.
   Only the raw linked request and completed capture metadata are consumed.
   This adapter can answer only :dispatched and :route-answered; DOM rendering
   and persistence require their own observations."
  [{:keys [id capture obligations]}]
  (let [allowed (set (filter network-obligations obligations))
        observe (fn [op ctx]
                  (observe-run capture
                               (:run/id ctx)
                               (:step/checked ctx)
                               allowed
                               op))]
    {:adapter/id (or id :autonomous.acceptance/browser-witness)
     :adapter/capability capability
     :adapter/observe observe}))
