(ns autonomous.sandbox.adapter-test
  "The cljw adapter over host processes that misbehave: scripts of our own in
   a temporary directory, no cljw and no guest."
  (:require [autonomous.sandbox.cljw :as cljw]
            [autonomous.sandbox.kit :as kit]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-host
  "(f runner) for a host process that is shell script `body`."
  [body f]
  (let [dir  (io/file (System/getProperty "java.io.tmpdir") (str "autonomous-fake-host-" (random-uuid)))
        file (io/file dir "cljw")]
    (.mkdirs dir)
    (try (spit file (str "#!/bin/sh\n" body "\n"))
         (shell/sh "chmod" "+x" (str file))
         (f (cljw/runner {:guest (str file) :cljw (str file)}))
         (finally (shell/sh "rm" "-rf" (str dir))))))

(def ^:private agent-1 (kit/agent-session "agent-1"))

(defn- timed
  "[answer ms] of agent-1's program on bridge `b`, limited to one second."
  [b]
  (let [start (System/currentTimeMillis)
        a     (kit/run-as b agent-1 {:program "1" :limits {:time 1000}})]
    [a (- (System/currentTimeMillis) start)]))

(defn- alive?
  "Is there a process `pid`, one that ended and was not waited for included?"
  [pid]
  (zero? (:exit (shell/sh "sh" "-c" "kill -0 \"$0\"" pid))))

(deftest a-host-that-does-not-end-is-ended-and-its-place-is-free
  (doseq [[why body] {"it sleeps"                         "sleep 20"
                      "it ignores a polite end"           "trap '' TERM; sleep 20; sleep 20"
                      "a child that left holds its output" "setsid sleep 20 & sleep 20"}]
    (testing why
      (with-host body
        (fn [runner]
          (let [b      (kit/bridge runner {})
                [a ms] (timed b)]
            (is (= [:ended :time] ((juxt :outcome :budget) (:ok a))) (pr-str a))
            (is (< ms 12000))
            (is (not= :sandbox/busy (get-in (first (timed b)) [:error :type])))))))))

(deftest a-host-that-answers-wrongly-is-named-and-not-the-program
  (doseq [[body said] {"echo '{:out 1}'"                                  "something that is not a guest's exit"
                       "echo '[1 2]'"                                     "something that is not a guest's exit"
                       "true"                                             "nothing"
                       "echo '{:exit 0 :out \"\" :err \"\"}'; echo extra" "more than one value"
                       "echo '{:exit'"                                    "something that is not EDN"
                       "kill -9 $$"                                       "exit code 137"
                       "echo broken >&2; exit 3"                          "broken"}]
    (testing body
      (with-host body
        (fn [runner]
          (let [{:keys [outcome reason]} (:ok (first (timed (kit/bridge runner {}))))]
            (is (= :died outcome))
            (is (str/starts-with? (str reason) "the sandbox could not run the program: ") (pr-str reason))
            (is (str/includes? (str reason) said) (pr-str reason))))))))

(deftest the-directory-goes-with-the-host-process-when-the-bridge-is-gone
  (with-host "echo ok"
    (fn [runner]
      (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "autonomous-orphan-" (random-uuid)))]
        (.mkdirs dir)
        (is (= [0 "ok\n"] ((juxt :exit :out) (#'cljw/host! (:cljw runner) "" (str dir) 1000))))
        (is (not (.exists dir)) "nobody but the host process was there to remove it")))))

(def ^:private patient-s
  "The limit of a watched step, in seconds. A step that waits for its watcher
   takes all of it. One that does not took at most 0.4 s on two busy cores, so
   half of this is no question of how fast the machine is."
  60)

(defn- watched-step
  "[exit-code in-time?] of `host` run by the step script; in time is before
   half of its limit."
  [host]
  (let [dir   (io/file (System/getProperty "java.io.tmpdir") (str "autonomous-quick-" (random-uuid)))
        _     (.mkdirs dir)
        start (System/currentTimeMillis)
        exit  (:exit (shell/sh "sh" "-c" @#'cljw/watched "sh" (str patient-s) host :in "" :dir (str dir)))]
    [exit (< (- (System/currentTimeMillis) start) (* 500 patient-s))]))

(defn- watched-steps
  "What `n` steps of `host` answer one after the other, up to the first that
   is not in time: each of those costs the whole limit, and one says it all."
  [n host]
  (reduce (fn [steps _]
            (let [[_ in-time? :as step] (watched-step host)]
              (cond-> (conj steps step) (not in-time?) reduced)))
          [] (range n)))

(deftest a-host-that-ends-at-once-is-never-taken-for-a-late-one
  ;; A script that loses this race loses it in 2 to 20 of 100 steps, so these
  ;; 440 miss it less than once in 7000 runs.
  (doseq [[host code] {"/nope/cljw" 127, "true" 0}]
    (is (= {[code true] 40} (frequencies (watched-steps 40 host))) host))
  (testing "nor waited for, when many end at the same time"
    (let [steps (doall (for [_ (range 12)] (future (watched-steps 30 "true"))))]
      (is (= {[0 true] 360} (frequencies (mapcat deref steps)))))))

(deftest a-step-that-is-told-to-stop-leaves-no-directory-and-no-host
  (let [dir  (io/file (System/getProperty "java.io.tmpdir") (str "autonomous-stopped-" (random-uuid)))
        _    (.mkdirs dir)
        ;; it speaks a little late, when the script is ready to be stopped
        host ["sh" "-c" "sleep 1; echo $$; exec sleep 20"]
        step (.start (doto (ProcessBuilder. ^java.util.List (into ["sh" "-c" @#'cljw/watched "sh" "20"] host))
                       (.directory dir)))
        pid  (.readLine (io/reader (.getInputStream step)))]
    (try
      (is (alive? pid) "the host runs")
      (.destroy step)
      (is (= 143 (.waitFor step)))
      (is (not (.exists dir)))
      (is (not (alive? pid)))
      (finally (shell/sh "sh" "-c" "kill -9 \"$0\"" pid)
               (shell/sh "rm" "-rf" (str dir))))))

(deftest a-host-process-is-gone-after-its-step
  (with-host "echo $$ > \"$0.pid\"; exec sleep 20"
    (fn [runner]
      (timed (kit/bridge runner {}))
      (let [pid (str/trim (slurp (str (:cljw runner) ".pid")))]
        (is (parse-long pid) "the host ran")
        (is (not (alive? pid)))))))
