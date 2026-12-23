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

(defn- tools [note counter]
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
   "kit_set"    {:description "Replace the note"
                 :input       [:map [:value :string]]
                 :handler     (fn [{:keys [value]} _] (reset! note value) {:value value})}
   "kit_count"  {:description "Count up" :scopes #{:read}
                 :input       [:map [:by [:int {:min 0}]]]
                 :handler     (fn [{:keys [by]} _] {:count (swap! counter + by)})}
   "kit_refuse" {:description "Refuse with a reason of the app's own" :read-only? true
                 :handler     (fn [_ _] (answer/complete
                                         (answer/refusal :kit/closed "the shop is closed" {:opens 9})))}
   "kit_fail"   {:description "Break" :read-only? true
                 :handler     (fn [_ _] (throw (ex-info "kit failure" {})))}
   "kit_slow"   {:description "Finish a moment later" :read-only? true
                 :handler     (fn [_ _] (later 200 {:done true}))}
   "kit_admin"  {:description "Needs a scope of the app's own" :scopes #{:kit/danger}
                 :read-only?  true
                 :handler     (fn [_ _] {:did true})}})

(defn register!
  "Boundary: register the kit in the bound (or default) runtime."
  []
  (let [note (atom "")]
    (a/set-app-info! {:name "autonomous-kit" :version "1"
                      :description "The autonomous protocol conformance kit"})
    (doseq [[id spec] (tools note (atom 0))] (a/reg-tool id spec))
    (a/reg-resource "kit://note" {:name "note" :description "The note kit_set writes"
                                  :read (fn [_] {:value @note})})
    (a/reg-resource "kit://safe" {:name "safe" :description "Needs a scope of the app's own"
                                  :scopes #{:kit/danger} :read (fn [_] {:open false})})))
