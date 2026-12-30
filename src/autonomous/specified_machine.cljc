(ns autonomous.specified-machine
  "An application-defined machine as an agent-operable Surface. The host owns
   state, refusal reasons and assurance; this namespace only projects and
   checks the declared behavior. Load it to install its Source and Codec."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.journal :as journal]
            [autonomous.domain.naming :as naming]
            [autonomous.spi :as spi]
            [autonomous.surface :as surface]
            [autonomous.domain.affordance :as affordance]
            [malli.core :as m]
            [malli.json-schema :as mjs]
            [malli.transform :as mt])
  #?(:cljs (:require-macros [autonomous.domain.answer :as answer])))

(defprotocol MachinePort
  "A provider implements re-frame-shaped blocks: typed events in -description,
   coeffects as host-owned state/input and grant, pure -model-step yielding
   effect data or a named guard refusal, -transact! applying accepted effects
   atomically, and -evidence as an assurance subscription. The call journal
   is the runtime :journal RPC. The host injects the actor into -transact!'s
   grant, never into arguments that the model can change. Per-event policy
   and trace context enter at the runtime's interceptor/dispatch boundary."
  (-description [provider])
  (-model-step [provider operation state input])
  (-transact! [provider decide grant])
  (-evidence [provider]))

(defn- refusal [type message data]
  (answer/refusal type message data))

(defn- declared [provider]
  (try
    (let [{:keys [id operations] :as description} (-description provider)]
      (if (and (qualified-keyword? id) (map? operations) (seq operations)
               (every? (fn [[op spec]]
                         (and (qualified-keyword? op) (map? spec)
                              (string? (:description spec)) (seq (:description spec))
                              (try (= "object" (:type (mjs/transform (:input spec))))
                                   (catch #?(:clj Exception :cljs :default) _ false))))
                       operations))
        (answer/ok description)
        (refusal :specified-machine/invalid-description
                 "machine must declare a qualified id and map-input operations" nil)))
    (catch #?(:clj Exception :cljs :default) e
      (refusal :specified-machine/invalid-description
               "machine description could not be read" {:cause (ex-message e)}))))

(defn- evidence-view [provider]
  (let [data (-evidence provider)
        currency (if (#{:current :missing :stale} (:currency data))
                   (:currency data) :stale)]
    (cond-> {:currency currency :machine (:id (-description provider))}
      (= :current currency) (assoc :assurance (:assurance data) :digest (:digest data)))))

(defn- resource [provider]
  (let [id (:id (-description provider))
        uri (str "machine://" (namespace id) "/" (name id) "/evidence")]
    (answer/bind
     (affordance/->resource
      uri {:name "machine evidence"
           :description "Evidence currency and per-operation assurance, not a tool annotation"
           :scopes [:read]
           :read (fn [_] (evidence-view provider))})
     #(answer/ok [uri %]))))

(defn- derive-surface [provider {:keys [app]}]
  (answer/let-answer [description (declared provider)
                      tools (surface/compile-tools
                             (for [[id spec] (sort-by key (:operations description))]
                               [id (assoc spec :kind :specified-machine/transition
                                       :machine/provider provider :machine/operation id)]))
                      [uri evidence-resource] (resource provider)]
    (surface/->surface {:app (or app {:name "app"})
                        :tools tools
                        :resources {uri evidence-resource}})))

(def transition-codec
  {:encode (fn [_tool input]
             (if (or (contains? input :actor) (contains? input :machine/actor))
               (refusal :specified-machine/forged-actor
                        "actor is a host-injected coeffect, not a tool argument" nil)
               (answer/ok input)))
   :decode (fn [_tool output] (answer/ok output))})

(defn- invoke [tool input grant]
  (let [provider (:machine/provider tool)
        operation (:machine/operation tool)
        actor (or (:machine/actor grant)
                  {:principal (:actor grant) :via :agent
                   :conversation (:session grant) :turn (get-in grant [:chat-point :turn])})
        outcome (-transact! provider #(-model-step provider operation % input)
                            (assoc grant :machine/actor actor))]
    (answer/bind
     outcome
     (fn [{:keys [before after result]}]
       (let [expected (-model-step provider operation before input)]
         (if (and (answer/ok? expected) (= (:ok expected) after))
           (answer/ok {:operation operation :input input :before before
                       :after after :result result})
           (refusal :specified-machine/conformance-difference
                    "the host's applied state differs from its declared transition"
                    {:operation operation :input input :before before :after after
                     :expected (:ok expected)})))))))

(def adapter
  {:source-kind :specified-machine/source :derive derive-surface
   :kind :specified-machine/transition :codec transition-codec :invoke invoke})

(spi/register-adapter! adapter)

(defn- recorded-states
  "The map holding :before and :after that journal `entry` recorded, or nil
   when it kept none or a redaction masked it whole."
  [entry]
  (let [data (or (:answer entry) (get-in entry [:error :data]))]
    (when (map? data) data)))

(defn- complete-entry?
  "Does journal `entry` hold everything a replay compares: a tool among
   `operations`, its args, an answer or a refusal, the states before and
   after, and nothing cut or masked anywhere in it?"
  [operations entry]
  (let [states (recorded-states entry)]
    (and (contains? operations (:tool entry))
         (contains? entry :args)
         (some? (:before states))
         (some? (:after states))
         (not-any? entry [:args/truncated? :answer/truncated? :error/truncated?])
         (not (journal/marked? entry)))))

(defn replay
  "Replay journal entries against the provider's model. A gap, a missing
   state, or a value redacted or cut anywhere in an entry is :incomplete,
   never a pass; the model is not asked about such an entry."
  [provider {:keys [entries epoch] :as journal}]
  (let [operations (into {} (map (fn [id] [(naming/tool-name id) id]))
                         (keys (:operations (-description provider))))
        calls (filterv #(= :autonomous/call (:kind %)) entries)
        last-seq (:seq journal)
        first-seq (:seq (first entries))
        gap? (or (nil? epoch) (not (nat-int? last-seq))
                 (and (pos? last-seq) (not= first-seq 1))
                 (and (seq entries)
                      (not= (mapv :seq entries) (vec (range first-seq (inc last-seq))))))
        missing? (or gap? (empty? calls)
                     (not-every? #(complete-entry? operations %) calls))
        differences
        (into []
              (keep
               (fn [{:keys [seq tool args answer error outcome] :as entry}]
                 (when-let [operation (when (complete-entry? operations entry) (get operations tool))]
                   (let [data (recorded-states entry)
                         before (:before data)
                         after (:after data)
                         schema (get-in (-description provider) [:operations operation :input])
                         input (m/decode schema args (mt/transformer mt/json-transformer
                                                                     mt/string-transformer))
                         expected (when (and (map? before) (map? input))
                                    (-model-step provider operation before input))
                         actual (if (map? error) (select-keys error [:type :message]) after)
                         differs? (and before after
                                       (or (and error
                                                (or (answer/ok? expected)
                                                    (not= before after)
                                                    (not= (:type error) (get-in expected [:error :type]))
                                                    (not= outcome (:type error))))
                                           (and answer
                                                (or (not (answer/ok? expected))
                                                    (not= (:ok expected) after)
                                                    (not= outcome :ok)))))]
                     (when differs?
                       {:seq seq :operation operation :expected expected
                        :actual actual :outcome outcome})))))
              calls)]
    {:status (cond missing? :incomplete (seq differences) :failed :else :tested)
     :steps (count calls) :differences differences
     :epoch epoch :reason (when missing? :missing-or-gapped-journal)}))
