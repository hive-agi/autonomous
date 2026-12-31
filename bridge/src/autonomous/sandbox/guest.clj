(ns autonomous.sandbox.guest
  "L1 Promote: the source text a guest runs in one step: a prelude that gives
   the program `call` and `calls`, then the program itself as a string, with
   the calls made so far and their answers.

   A guest cannot wait for an answer: it has only its input and its output,
   and one run. So a step runs the program from the start, answers the calls
   it already made from the record, and stops at the first one that is not
   there. Pure."
  (:require [autonomous.domain.wire :as wire]
            [autonomous.sandbox.carry :as carry]
            [clojure.string :as str]))

;; What follows runs in the guest, not here.

(def ^:private opening
  '[(ns sandbox (:require [clojure.edn :as edn]))])

(def ^:private ending-a-step
  "The guest's one way out: a Frame after the mark, then exit."
  '[(def out *out*)
    (def step (atom nil))

    (defn- text [x]
      (binding [*print-length* nil *print-level* nil *print-meta* false *print-namespace-maps* false]
        (pr-str x)))

    (defn- end! [frame]
      (binding [*out* out]
        (println (str "\n" (:mark @step) " " (text frame)))
        (flush))
      (System/exit 0))])

(def ^:private replaying
  "Requests in the form they are recorded in, answered from the record or
   asked for."
  '[(defn- reads-back? [coded]
      (try (= coded (edn/read-string (text coded)))
           (catch Throwable _unreadable false)))

    (defn- request [[tool args]]
      (let [asked {:tool (if (keyword? tool) (subs (str tool) 1) (str tool)) :args args}
            coded (encode asked)]
        (if (and (kept? asked coded) (reads-back? coded))
          coded
          (throw (ex-info (str "the arguments of " tool " are not data that can be sent; no call was made") {})))))

    (defn- replay! [requests]
      (let [record (:record @step)
            made   (take (count requests) record)]
        (cond
          (= requests (map :call made)) (do (swap! step assoc :record (drop (count requests) record))
                                            (mapv :answer made))
          (empty? made)                 (end! {:frame :call :calls requests})
          :else                         (end! {:frame :diverged :at (- (:made @step) (count record))}))))])

(def ^:private offered
  "What a program is given.

   call   the value a tool answered; throws ex-info when it was refused or is
          still pending, with the Answer as ex-data.
   calls  the Answers of several calls that do not depend on each other, made
          in one step: (calls [[\"todo/add\" {:text \"a\"}] ..])."
  '[(defn calls [requests]
      (let [requests (vec (take 1001 requests))]
        (cond (empty? requests)        []
              (< 1000 (count requests)) (throw (ex-info "calls takes at most 1000 calls" {}))
              :else                    (replay! (mapv request requests)))))

    (defn call
      ([tool] (call tool {}))
      ([tool args]
       (let [answer (first (calls [[tool args]]))]
         (if (contains? answer :ok)
           (:ok answer)
           (throw (ex-info (str tool ": " (get-in answer [:error :message] "still pending")) answer))))))])

(def ^:private starting
  "The program is run in the namespace user, with what is offered and no more."
  '[(defn- value-frame [program]
      (try {:frame :value :value (text (encode (load-string program)))}
           (catch Throwable e
             {:frame :threw :message (str (ex-message e)) :data (text (encode (ex-data e)))})))

    (defn start! [mark record program]
      (let [record (edn/read-string record)]
        (reset! step {:mark mark :record record :made (count record)})
        (end! (value-frame program))))

    (in-ns 'user)
    (clojure.core/refer 'sandbox :only '[call calls])])

(def ^:private prelude-text
  "What every guest reads before the program's own step; carry/source is the
   encoding it shares with the bridge."
  (str/join "\n" (map wire/print-edn (concat opening carry/source ending-a-step replaying offered starting))))

(defn source
  "L1 Promote: the text of a step that runs `program` with `record`, the
   calls made so far ([{:call :answer}]), and ends it with `mark`."
  [mark record program]
  (str prelude-text "\n"
       (wire/print-edn (list 'sandbox/start! mark (wire/print-edn record) program))
       "\n"))
