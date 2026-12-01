(ns autonomous.domain.pending
  "Parked results and who may collect them. Pure.

   A parked result belongs to the caller that started it: the actor when
   the call named one, else the session the call came through. An owner is
   {:actor name-or-nil :session id-or-nil}; a caller is the same shape."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.naming :as naming]))

(def anonymous
  "The actor a request with no :actor speaks as (autonomous.domain.decision/
   grant-of). It names no one, so it owns nothing."
  "anonymous")

(defn owner-of
  "The owner `grant` ({:actor :scopes :session}) parks a result as, and the
   caller it polls as. :actor is nil for the anonymous actor and for one
   that names no one (naming/nameless-actor?)."
  [grant]
  (let [actor (:actor grant)]
    {:actor   (when-not (or (= anonymous actor) (naming/nameless-actor? actor)) actor)
     :session (:session grant)}))

(defn owns?
  "True when `caller` may collect what `owner` parked: the same actor when
   the owner has one, else the same session. An owner with neither is
   matched by every caller that has no session."
  [owner caller]
  (if-some [actor (:actor owner)]
    (= actor (:actor caller))
    (= (:session owner) (:session caller))))

(defn entry
  "The parked entry of a result `owner` started at `now`."
  [owner now]
  {:status :pending :at now :owner owner})

(defn expire
  "`pending` (id -> entry) without the entries parked more than `ttl-ms`
   before `now`."
  [pending now ttl-ms]
  (into {} (remove (fn [[_ e]] (< (:at e) (- now ttl-ms)))) pending))

(defn collectable?
  "True when `caller` taking parked `entry` removes it: it is settled and
   the caller owns it."
  [entry caller]
  (and (= :settled (:status entry)) (owns? (:owner entry) caller)))

(defn answer-of
  "The Answer a poll of `id` by `caller` gets from parked `entry` (nil when
   there is none): an :unknown-pending refusal for no entry, a :not-owner
   refusal for another caller's, Pending while it runs, else the settled
   Answer. The :not-owner refusal names neither the owner nor the state."
  [id entry caller]
  (cond
    (nil? entry)
    (answer/refusal :unknown-pending (str "no pending result " id " (expired or already collected)"))

    (not (owns? (:owner entry) caller))
    (answer/refusal :not-owner (str "pending result " id " was started by another caller"))

    (= :pending (:status entry)) (answer/pending id)
    :else                        (:answer entry)))
