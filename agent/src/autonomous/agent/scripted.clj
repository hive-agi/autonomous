(ns autonomous.agent.scripted
  "A scripted model for tests and demos: each step is an answer map or a
   function of the request answering one. It ships in src because hosts test
   with it.

     (scripted/model {:text \"hello\" :calls [] :stop :done})
     (scripted/model (fn [request] {:text (str \"got \" (count (:messages request)))
                                    :calls [] :stop :done}))
     (scripted/model answer-1 answer-2)

   A step may also be `:hang`, an answer whose turn blocks (for cancel tests)
   is written as a function the caller controls. When the steps are used up
   the model answers with empty text and stop :done. `requests` reads every
   request the model was asked."
  (:require [autonomous.agent.model :as model]))

(defn- step->answer
  [step request]
  (cond
    (fn? step) (step request)
    (map? step) step
    (nil? step) {:text "" :calls [] :stop :done :usage {:in 0 :out 0}}
    :else (throw (ex-info "scripted model step must be a map or a function"
                          {:step step}))))

(defrecord Scripted [steps-atom requests-atom]
  model/IModel
  (answer [_ request]
    (swap! requests-atom conj request)
    (let [remaining @steps-atom
          step (first remaining)]
      (swap! steps-atom (fn [s] (if (seq s) (subvec (vec s) 1) [])))
      (step->answer step request))))

(defn model
  "A scripted IModel over `steps` (answer maps or (fn [request] answer)).
   An answer map is returned as is; a function is called with the request."
  [& steps]
  (->Scripted (atom (vec steps)) (atom [])))

(defn requests
  "Every request the scripted model `m` was asked, oldest first."
  [m]
  @(:requests-atom m))

(defn steps-left
  "How many steps the scripted model `m` has not used yet."
  [m]
  (count @(:steps-atom m)))
