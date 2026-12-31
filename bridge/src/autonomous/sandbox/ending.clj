(ns autonomous.sandbox.ending
  "L1 Promote: why a program is over. A budget is named only with who says so
   (schema/Evidence); when nobody can tell, the Ending says what is known and
   names no budget. Pure."
  (:require [autonomous.sandbox.frame :as frame]
            [clojure.string :as str]))

(defn spent
  "L1 Promote: the Ending of a program that ran out of `budget`, as
   `evidence` says."
  [budget evidence]
  {:outcome :ended :budget budget :evidence evidence})

(defn died
  "L1 Promote: the Ending of a program that is over for `reason`."
  [reason]
  {:outcome :died :reason reason})

(def ^:private trapped
  "The Ending of each trap the host reports."
  {:fuel    (spent :fuel :host)
   :time    (spent :time :host)
   :unknown (died "the engine stopped the program; its host does not say which limit was reached")})

(defn stopped
  "L1 Promote: the Ending of a guest that was stopped from outside, nil when
   it ended by itself. Of what the guest wrote only this counts: a stream that
   is full, and not of the program's output when a Frame had begun (`framed?`)."
  [{:keys [trap full?]} framed?]
  (or (trapped trap)
      (when (and full? (not framed?)) (spent :output :bridge))))

(def ^:private max-reason-chars 500)

(defn- last-words
  "L1 Promote: what a guest left on its standard error, shortened, or else
   `problem`, what was wrong with its Frame, and the exit code."
  [{:keys [err exit]} problem]
  (let [err (str/trim err)]
    (if (= "" err)
      (str problem " (exit code " exit ")")
      (subs err 0 (min max-reason-chars (count err))))))

(defn- out-of-memory?
  "L1 Promote: true when the guest's own runtime says it ran out of memory.
   A program can print the same words, so the evidence is the guest's."
  [{:keys [err exit]}]
  (and (not (zero? exit)) (str/includes? err "error: OutOfMemory")))

(defn without-frame
  "L1 Promote: the Ending of a guest that ended by itself without a Frame;
   `problem` says what was wrong with what it wrote instead."
  [exit problem]
  (cond (:full? exit)         (died "the value or the call is too large to leave the guest")
        (out-of-memory? exit) (spent :memory :guest)
        :else                 (died (last-words exit problem))))

(defn- shown
  "L1 Promote: `x` with what JSON has no form for, a character or a ratio, as
   its text: the result is written as JSON once the calls are made, and must
   not be lost then."
  [x]
  (cond (map? x)                     (into {} (map (fn [[k v]] [k (shown v)])) x)
        (set? x)                     (into #{} (map shown) x)
        (coll? x)                    (mapv shown x)
        (or (char? x) (ratio? x))    (str x)
        :else                        x))

(defn- value-of
  "L1 Promote: the value printed as `text`, or the text itself when it is not
   data (a function, an object)."
  [text]
  (shown (:ok (frame/read-edn text) text)))

(defmulti of-frame
  "L1 Promote: the Ending a guest's last Frame describes, by its :frame."
  :frame)

(defmethod of-frame :value [{:keys [value]}]
  {:outcome :returned :value (value-of value)})

(defmethod of-frame :threw [{:keys [message data]}]
  {:outcome :threw :error {:message message :data (value-of data)}})

(defmethod of-frame :diverged [{:keys [at]}]
  {:outcome :diverged
   :reason  (str "call " (inc at) " is not the one this program made before; a program must make the "
                 "same calls each time it runs, so it cannot depend on the time or on chance")})
