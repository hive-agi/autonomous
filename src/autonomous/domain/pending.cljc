(ns autonomous.domain.pending
  "Parked results and who may collect them. Pure.

   A parked result belongs to the caller that started it: the actor when
   the call named one, else the session the call came through, for callers
   that name no actor either. An owner is {:actor name-or-nil :session
   id-or-nil}; a caller is the same shape."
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
   the owner has one, from any session. Else a caller that names no actor
   either, in the same session or, like the owner, in none."
  [owner caller]
  (and (= (:actor owner) (:actor caller))
       (or (some? (:actor owner))
           (= (:session owner) (:session caller)))))

(defn entry
  "The parked entry of a result `owner` started at `now`."
  [owner now]
  {:status :pending :at now :owner owner})

(defn settle
  "`entry` holding its final Answer `a` since `now`."
  [entry a now]
  (assoc entry :status :settled :answer a :at now))

(defn expire
  "`pending` (id -> entry) without the answers nobody collected for more
   than `ttl-ms` before `now`. A call still running is kept, however long
   it takes."
  [pending now ttl-ms]
  (into {} (remove (fn [[_ e]] (and (= :settled (:status e)) (< (:at e) (- now ttl-ms))))) pending))

(defn- holder
  "L0 Promote: who a result of `owner` counts against: the actor, else the
   session."
  [{:keys [actor session]}]
  (if (some? actor) [:actor actor] [:session session]))

(defn- of-most
  "L1 Promote: the results in `pending` one of which makes room for a call of
   `owner`: those of whoever holds the most with that call counted, and of
   `owner` alone when others hold as many."
  [pending owner]
  (let [caller (holder owner)
        by     (group-by (comp holder :owner val) pending)
        held   (update (update-vals by count) caller (fnil inc 0))
        most   (apply max (vals held))]
    (or (when (= most (held caller)) (by caller))
        (mapcat by (keep (fn [[who n]] (when (= most n) who)) held)))))

(defn- turn
  "L0 Promote: when result `id` with `entry` goes, compared with others: a
   settled one before a running one, then the oldest. Ids are numbered, so of
   two of one moment the shorter is the older."
  [[id entry]]
  [(if (= :settled (:status entry)) 0 1) (:at entry) (count id) id])

(defn with-room
  "L2 Promote: `pending` with room for one result more of `owner` where at
   most `cap` are kept: a call that never settles must not hold memory for
   ever. Whoever holds no more than an equal share of the room loses nothing
   to the calls of another. With more owners than room there is no such
   share, and the oldest goes."
  [pending owner cap]
  (if (< (count pending) cap)
    pending
    (recur (dissoc pending (ffirst (sort-by turn (of-most pending owner)))) owner cap)))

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
    (answer/refusal :unknown-pending (str "no pending result " id " (expired, already collected, or dropped"
                                          " to make room)"))

    (not (owns? (:owner entry) caller))
    (answer/refusal :not-owner (str "pending result " id " was started by another caller"))

    (= :pending (:status entry)) (answer/pending id)
    :else                        (:answer entry)))
