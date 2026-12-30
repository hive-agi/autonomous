(ns autonomous.conformance.kit
  "The conformance kit (resources/autonomous/protocol/v1/kit.json) as a
   Clojure or ClojureScript app: what a runtime registers before
   autonomous.conformance judges it. Its schemas are malli on purpose, so
   the kit also proves the malli to JSON Schema path."
  (:require [autonomous.core :as a]
            [autonomous.domain.answer :as answer]))

(defn- later
  "A future (or promise) of `v`, about `ms` milliseconds from now."
  [ms v]
  #?(:clj  (future (Thread/sleep (long ms)) v)
     :cljs (js/Promise. (fn [resolve _reject] (js/setTimeout #(resolve v) ms)))))

(def ^:private answering
  "Tools that answer from their arguments and their caller alone."
  {"kit_echo"   {:description "Answer the text it is given" :read-only? true
                 :input       [:map
                               [:text [:string {:min 1}]]
                               [:mood {:optional true} [:enum "calm" "loud"]]]
                 :handler     (fn [{:keys [text]} _] {:text text})}
   "kit_add"    {:description "Add two integers" :read-only? true
                 :input       [:map [:a :int] [:b :int]]
                 :handler     (fn [{:keys [a b]} _] {:sum (+ a b)})}
   "kit_whoami" {:description "Say who is calling" :read-only? true
                 :handler     (fn [_ grant] {:actor (:actor grant)})}
   "kit_deep"   {:description "Answer arrays inside each other" :read-only? true
                 :input       [:map [:depth [:int {:min 1}]]]
                 :handler     (fn [{:keys [depth]} _] (nth (iterate vector []) (dec depth)))}
   "kit_slow"   {:description "Finish a moment later" :read-only? true
                 :handler     (fn [_ _] (later 200 {:done true}))}})

(def ^:private failing
  "Tools that never answer Ok."
  {"kit_refuse" {:description "Refuse with a reason of the app's own" :read-only? true
                 :handler     (fn [_ _] (answer/complete
                                         (answer/refusal :kit/closed "the shop is closed" {:opens 9})))}
   "kit_fail"   {:description "Break" :read-only? true
                 :handler     (fn [_ _] (throw (ex-info "kit failure" {})))}})

(def ^:private guarded
  "Tools that need scopes of the app's own."
  {"kit_admin" {:description "Needs a scope of the app's own" :scopes #{:kit/danger} :read-only? true
                :handler     (fn [_ _] {:did true})}
   "kit_both"  {:description "Needs two scopes" :scopes #{:kit/danger :write} :read-only? true
                :handler     (fn [_ _] {:did "both"})}})

(defn- changing
  "Tools that change atoms `note` and `counter`."
  [note counter]
  {"kit_set"   {:description "Replace the note"
                :input       [:map [:value :string]]
                :handler     (fn [{:keys [value]} _] (reset! note value) {:value value})}
   "kit_count" {:description "Count up" :scopes #{:read}
                :input       [:map [:by [:int {:min 0}]]]
                :handler     (fn [{:keys [by]} _] {:count (swap! counter + by)})}})

(defn- resources
  "The kit's resources: atom `note`, and one that needs a scope of its own."
  [note]
  {"kit://note" {:name "note" :description "The note kit_set writes"
                 :read (fn [_] {:value @note})}
   "kit://safe" {:name "safe" :description "Needs a scope of the app's own"
                 :scopes #{:kit/danger} :read (fn [_] {:open false})}})

(defn register!
  "L3 Boundary: register the kit in the bound (or default) runtime."
  []
  (let [note (atom "")]
    (a/set-app-info! {:name "autonomous-kit" :version "1"
                      :description "The autonomous protocol conformance kit"})
    (run! (fn [[id spec]] (a/reg-tool id spec))
          (merge answering failing guarded (changing note (atom 0))))
    (run! (fn [[uri spec]] (a/reg-resource uri spec)) (resources note))))
