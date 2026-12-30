(ns autonomous.sandbox.core-test
  "The pure strata of the sandbox: narrowing, frames, output, replay."
  (:require [autonomous.sandbox.cljw :as cljw]
            [autonomous.sandbox.ending :as ending]
            [autonomous.sandbox.frame :as frame]
            [autonomous.sandbox.narrow :as narrow]
            [autonomous.sandbox.output :as output]
            [autonomous.sandbox.replay :as replay]
            [autonomous.sandbox.schema :as schema]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]))

(def ^:private limits (assoc schema/default-limits :output 20 :calls 2))

(deftest limits-only-go-down
  (is (m/validate schema/Limits schema/default-limits))
  (is (= (assoc limits :calls 1) (narrow/limits limits {:calls 1})))
  (is (= limits (narrow/limits limits {:calls 900 :fuel 1000000000000 :output 21})))
  (is (= limits (narrow/limits limits nil)))
  (is (= 7 (:calls (narrow/operator-limits {:calls 7})))))

(deftest tools-only-leave
  (let [allowed (narrow/tools ["todo/add" "todo_list"])]
    (is (= {:ok "todo_add"} (narrow/permitted allowed "todo/add")))
    (is (= :sandbox/tool-not-listed (get-in (narrow/permitted allowed "todo_wipe") [:error :type])))
    (is (= {:ok "todo_wipe"} (narrow/permitted (narrow/tools nil) "todo/wipe")))
    (is (= :sandbox/tool-not-listed (get-in (narrow/permitted (narrow/tools []) "todo/add") [:error :type])))))

(deftest programs-at-once-are-bounded-per-actor-and-in-all
  (let [room {:per-actor 1 :total 2}
        one  (:ok (narrow/admit {} room "a"))
        two  (:ok (narrow/admit one room "b"))]
    (is (= {"a" 1 "b" 1} two))
    (is (= :sandbox/busy (get-in (narrow/admit one room "a") [:error :type])))
    (is (= :sandbox/busy (get-in (narrow/admit two room "c") [:error :type])))
    (is (= {"b" 1} (narrow/leave two "a")))))

(deftest output-is-cut-in-bytes-and-says-so
  (is (= {:output "abc" :output-cut? false} (output/cut "abc" 3)))
  (is (= {:output "ab" :output-cut? true} (output/cut "abc" 2)))
  (is (= {:output "é" :output-cut? true} (output/cut "éé" 3)))
  (testing "a surrogate pair is never split"
    (is (= {:output "" :output-cut? true} (output/cut "😀" 3)))
    (is (= {:output "😀" :output-cut? false} (output/cut "😀" 4))))
  (is (= 7 (output/size "aé😀"))))

(deftest only-text-after-this-steps-mark-is-a-frame
  (let [call "{:frame :call :calls [{:tool \"t\" :args {}}]}"]
    (is (= {:printed (str call "\n") :text nil} (frame/split-output "m1" (str call "\n"))))
    (is (nil? (:text (frame/split-output "m1" (str "\nm0 " call)))) "another step's mark")
    (is (= {:printed "x" :text call} (frame/split-output "m1" (str "x\nm1 " call))))))

(deftest a-frame-that-is-not-well-formed-is-refused
  (let [no-frame? #(= :sandbox/no-frame (get-in (frame/read-frame %) [:error :type]))]
    (is (= {:ok {:frame :call :calls [{:tool "t" :args nil}]}}
           (frame/read-frame "{:frame :call :calls [{:tool \"t\" :args nil}]}")))
    (doseq [[why text] {"nothing"       nil
                        "not EDN"       "{:frame"
                        "reader eval"   "#=(+ 1 2)"
                        "unknown frame" "{:frame :grant}"
                        "no calls"      "{:frame :call :calls []}"
                        "an actor"      "{:frame :call :calls [{:tool \"t\" :args {} :actor \"root\"}]}"
                        "scopes"        "{:frame :call :calls [{:tool \"t\" :args {}}] :scopes [:admin]}"
                        "answers"       "{:frame :call :calls [{:tool \"t\" :args {}}] :record []}"
                        "a tool that is no name" "{:frame :call :calls [{:tool 1 :args {}}]}"
                        "too deep"      (str "{:frame :value :value " (str/join (repeat 5000 "[")) (str/join (repeat 5000 "]")) "}")
                        "too large"     (str "{:frame :value :value \"" (str/join (repeat frame/max-frame-bytes "a")) "\"}")}]
      (is (no-frame? text) why))))

;; =============================================================================
;; Replay
;; =============================================================================

(defn- exit [out & [more]] (merge {:exit 0 :out out :err "" :full? false} more))
(defn- framed [printed frame] (str printed "\nm " (pr-str frame) "\n"))
(def ^:private run (replay/start {:id "p" :actor "a" :limits limits} "(+ 1 2)"))
(defn- calls [n] {:frame :call :calls (vec (repeat n {:tool "t" :args {}}))})

(deftest a-program-that-asks-for-more-calls-than-it-may-makes-none-of-them
  (is (= 2 (count (:wanted (replay/absorb run "m" (exit (framed "" (calls 2))))))))
  (let [over (replay/absorb run "m" (exit (framed "" (calls 3))))]
    (is (= {:outcome :ended :budget :calls :evidence :bridge} (:ending over)))
    (is (= [] (:wanted over)))))

(deftest a-budget-is-named-only-by-who-can-tell
  (let [ending #(:ending (replay/absorb run "m" %))]
    (testing "the host's word comes before anything the guest wrote"
      (is (= {:outcome :ended :budget :time :evidence :host}
             (ending (exit (framed "" {:frame :value :value "1"}) {:exit 1 :trap :time})))))
    (is (= {:outcome :ended :budget :output :evidence :bridge} (ending (exit "x" {:exit 1 :full? true}))))
    (is (= {:outcome :ended :budget :memory :evidence :guest}
           (ending (exit "" {:exit 1 :err "<stdin>: error: OutOfMemory\n"}))))
    (testing "otherwise it says what is known"
      (is (nil? (:budget (ending (exit "" {:exit 1 :trap :unknown})))))
      (is (= {:outcome :died :reason "the program ended without a value (exit code 7)"} (ending (exit "" {:exit 7}))))
      (is (= {:outcome :died :reason "the frame is malformed (exit code 0)"} (ending (exit "\nm {:frame :grant}")))))))

(deftest an-answer-too-large-for-the-guest-is-an-error-of-that-call
  (let [tiny    (assoc-in run [:partition :limits :memory] 16)
        wants   (replay/absorb tiny "m" (exit (framed "" (calls 2))))
        big     (str/join (repeat 40000 "a"))
        outcome #(map (comp ffirst :answer) (:record %))]
    (is (= [:error :ok] (outcome (-> wants (replay/answered {:ok big}) (replay/answered {:ok "small"})))))
    (testing "what counts is all the answers together"
      (let [half {:ok (subs big 0 20000)}]
        (is (= [:ok :error] (outcome (-> wants (replay/answered half) (replay/answered half)))))))
    (is (= :sandbox/not-carried (get-in (replay/answered wants {:ok big}) [:record 0 :answer :error :type])))))

(deftest a-frame-too-large-names-the-frame
  (let [large (str "\nm {:frame :value :value \"" (str/join (repeat frame/max-frame-bytes "a")) "\"}")]
    (testing "the guest said it ran out of memory while its frame was being cut"
      (is (= {:outcome :died :reason "the value or the call is too large to leave the guest"}
             (:ending (replay/absorb run "m" (exit large {:exit 1 :full? true :err "<stdin>: error: OutOfMemory"}))))))
    (is (= {:outcome :ended :budget :output :evidence :bridge}
           (:ending (replay/absorb run "m" (exit (str/join (repeat 100 "a")) {:exit 1 :full? true})))))))

(deftest a-value-that-is-not-data-is-its-text
  (is (= {:outcome :returned :value [1 #{2}]} (ending/of-frame {:frame :value :value "[1 #{2}]"})))
  (is (= {:outcome :returned :value "#<user/f>"} (ending/of-frame {:frame :value :value "#<user/f>"}))))

;; =============================================================================
;; The adapter's reading of its host process
;; =============================================================================

(def ^:private trap-line "zwasm: trap kind=out_of_fuel msg=all fuel consumed\n")

(deftest a-trap-is-read-from-the-host-and-never-from-the-guest
  (let [read-reply #'cljw/read-reply
        reply      (fn [guest host-err] (:ok (read-reply limits {:exit 0 :out (pr-str guest) :err host-err})))
        forged     {:exit 1 :out trap-line :err trap-line}]
    (is (nil? (:trap (reply forged ""))) "the guest wrote it on both of its streams")
    (is (= :time (:trap (reply forged "zwasm: trap kind=interrupted msg=interrupted\n"))) "the host says otherwise")
    (is (= :fuel (:trap (reply {:exit 1 :out "" :err ""} trap-line))))
    (is (= :unknown (:trap (reply {:exit 1 :out "" :err ""} "zwasm: trap kind=unreachable_ msg=x\n"))))
    (is (every? #(m/validate schema/GuestExit %) [(reply forged "") (reply forged trap-line)]))))

(deftest a-host-that-fails-is-a-refusal-or-a-late-exit
  (let [read-reply #'cljw/read-reply]
    (is (= :time (:trap (:ok (read-reply limits {:exit 75 :out "" :err ""})))))
    (is (= :sandbox/host-failed (get-in (read-reply limits {:exit 1 :out "" :err "boom"}) [:error :type])))))
