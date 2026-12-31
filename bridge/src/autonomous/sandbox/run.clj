(ns autonomous.sandbox.run
  "L2 Pipeline: a program from start to RunResult, over the port and the
   functions it is given:

     :runner  an IGuestRunner
     :call!   (fn [tool args]) -> Answer: one call as the agent makes it
     :clock   (fn []) -> ms
     :mark!   (fn []) -> a string nobody can guess

   Each turn does one thing, a step of the guest or one call, and the time
   left is looked at before it."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.sandbox.ending :as ending]
            [autonomous.sandbox.port :as port]
            [autonomous.sandbox.replay :as replay]))

(defn- step!
  "L2 Pipeline: `run` after one more step of its guest, given `left` ms."
  [{:keys [runner mark!]} run left]
  (let [mark (mark!)
        exit (port/-run-step runner (replay/next-step run mark left))]
    (get (answer/bind exit #(answer/ok (replay/absorb run mark %)))
         :ok
         (replay/end run (ending/died (get-in exit [:error :message]))))))

(defn- call-next!
  "L2 Pipeline: `run` after the first call it wants is made. A call that
   throws is answered as its refusal, so the calls before it are not lost."
  [{:keys [call!]} run]
  (let [{:keys [tool args]} (first (:wanted run))]
    (replay/answered run (try (call! tool args)
                              (catch Exception e (answer/from-exception e))))))

(defn- advance!
  "L2 Pipeline: `run` after its next turn, with `left` ms to go."
  [env run left]
  (cond (not (pos? left))   (replay/end run (ending/spent :time :bridge))
        (seq (:wanted run)) (call-next! env run)
        :else               (step! env run left)))

(defn run-program!
  "L2 Pipeline: the RunResult of `program` in `partition`."
  [{:keys [clock] :as env} partition program]
  (let [deadline (+ (clock) (get-in partition [:limits :time]))]
    (loop [run (replay/start partition program)]
      (if (:ending run)
        (replay/result run)
        (recur (advance! env run (- deadline (clock))))))))
