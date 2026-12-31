(ns autonomous.sandbox.replay
  "L1 Promote: a Run, a program on its way from its start to its Ending.

   {:partition Partition, :program Program, :record Record, :steps n,
    :record-chars n      size of the answers in :record, printed
    :wanted [Call ..]    asked for and not made yet
    :fuel                what its steps have left (autonomous.sandbox.fuel)
    :output :output-cut? what the last step printed
    :ending Ending}      once it is over

   Every function takes a Run and answers the next one. Pure."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [autonomous.sandbox.carry :as carry]
            [autonomous.sandbox.ending :as ending]
            [autonomous.sandbox.frame :as frame]
            [autonomous.sandbox.fuel :as fuel]
            [autonomous.sandbox.output :as output]))

(defn start
  "L1 Promote: the Run of `program` in `partition`, nothing done yet."
  [partition program]
  {:partition partition :program program :record [] :record-chars 0 :wanted []
   :fuel (fuel/share (:limits partition)) :steps 0 :output "" :output-cut? false})

(defn- limit
  "L1 Promote: how much of `budget` `run` was given."
  [run budget]
  (get-in run [:partition :limits budget]))

(defn end
  "L1 Promote: `run`, over for `ending`."
  [run ending]
  (assoc run :ending ending))

(defn next-step
  "L1 Promote: the Step that runs `run`'s program again with what it knows,
   ended by `mark`, in at most `left` ms."
  [{:keys [partition program record fuel]} mark left]
  {:id      (:id partition)
   :mark    mark
   :program program
   :record  record
   :limits  (assoc (:limits partition) :time left :fuel (fuel/grant fuel))})

;; =============================================================================
;; After a step
;; =============================================================================

(defn- want
  "L1 Promote: `run` wanting `calls`, or over when they are more than it may
   still make, or when no fuel is left to read their answers: then none of
   them is made."
  [run calls]
  (cond (< (limit run :calls) (+ (count (:record run)) (count calls)))
        (end run (ending/spent :calls :bridge))

        (not (fuel/step-left? (:fuel run)))
        (end run (ending/spent :fuel :bridge))

        :else (assoc run :wanted calls)))

(defn- halt
  "L1 Promote: `run` after its guest was stopped, as Ending `stopped` says:
   over, unless there is more fuel to run the step again with."
  [run stopped]
  (if-let [more (and (= :fuel (:budget stopped)) (fuel/grow (:fuel run)))]
    (assoc run :fuel more)
    (end run stopped)))

(defn- heed
  "L1 Promote: `run` after its guest wrote Frame `frame`."
  [run frame]
  (if (= :call (:frame frame))
    (want run (:calls frame))
    (end run (ending/of-frame frame))))

(defn- follow
  "L1 Promote: `run` after guest exit `exit`, which wrote `text` for a Frame."
  [run exit text]
  (let [a (answer/bind (frame/read-frame text) #(answer/ok (heed run %)))]
    (get a :ok (end run (ending/without-frame exit (get-in a [:error :message]))))))

(defn absorb
  "L1 Promote: `run` after the step marked `mark` ended with `exit`. What
   stopped the guest from outside comes before anything it wrote."
  [run mark exit]
  (let [{:keys [printed text]} (frame/split-output mark (:out exit))
        run (-> (update run :steps inc)
                (update :fuel fuel/spend)
                (merge (output/cut printed (limit run :output))))]
    (if-let [stopped (ending/stopped exit (some? text))]
      (halt run stopped)
      (follow run exit text))))

;; =============================================================================
;; After a call
;; =============================================================================

(def ^:private no-answer
  "The refusal kept for what an app answered that is no Answer."
  (answer/refusal :malformed "the call was made, but what the app answered is no answer; do not repeat it to read it"))

(defn- typed
  "L1 Promote: Answer `a`, its refusal type a keyword whatever the app named
   it, or no-answer when the app answered something else."
  [a]
  (cond
    (not (map? a))              no-answer
    (map? (:error a))           (if (keyword? (get-in a [:error :type]))
                                  a
                                  (assoc-in a [:error :type] :malformed))
    (answer/refused? a)         no-answer
    (string? (:pending a))      a
    (answer/pending? a)         no-answer
    (answer/ok? a)              a
    :else                       no-answer))

(def ^:private chars-per-page
  "Characters of answers a guest can read for each page of 64 KiB it has. A
   guest of 1024 pages read one answer of 2 million and not one of 4."
  2048)

(defn- room
  "L1 Promote: characters of answers `run`'s guest can still hold."
  [run]
  (- (* chars-per-page (limit run :memory)) (:record-chars run)))

(defn- size
  "L1 Promote: Answer `a` in characters, as a guest reads it."
  [a]
  (count (wire/print-edn a)))

(defn- recordable
  "L1 Promote: the Answer a Record keeps for `a`: `a` as a guest can read it
   back in `room` characters, or the refusal saying that it cannot."
  [a room]
  (let [c (carry/carried (wire/->wire a))
        a (:ok c c)]
    (typed (if (< room (size a)) carry/too-large a))))

(defn answered
  "L1 Promote: `run` after the first call it wanted was answered `a`."
  [run a]
  (let [a (recordable a (room run))]
    (-> run
        (update :record conj {:call (first (:wanted run)) :answer a})
        (update :wanted (comp vec rest))
        (update :record-chars + (size a)))))

;; =============================================================================
;; What the agent is told
;; =============================================================================

(defn- call-row
  "L1 Promote: the CallRow of one entry of a Record. A pending call keeps the
   id that autonomous_poll collects."
  [{:keys [call answer]}]
  (cond-> {:tool (:tool call) :outcome (answer/outcome answer)}
    (answer/pending? answer) (assoc :pending (:pending answer))))

(defn result
  "L1 Promote: the RunResult of `run`, which is over."
  [{:keys [ending record partition] :as run}]
  (-> (select-keys run [:output :output-cut? :steps])
      (merge ending)
      (assoc :calls  (mapv call-row record)
             :limits (:limits partition))))
