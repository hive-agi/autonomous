(ns autonomous.sandbox.cljw
  "L3 Boundary: the IGuestRunner over a `cljw` process that hosts cljw.wasm.

   Each step is a process of its own, started through clojure.java.shell/sh,
   which the JVM, babashka and ClojureWasm all have. The process gets an empty
   environment but for PATH and an empty read-only directory, and hands the
   guest that directory and nothing else. It ends itself when the guest does
   not end in time, and is killed when it does not do that (`deadline-s`)."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [autonomous.sandbox.frame :as frame]
            [autonomous.sandbox.guest :as guest]
            [autonomous.sandbox.output :as output]
            [autonomous.sandbox.port :as port]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [malli.core :as m]))

(def grace-ms
  "How long after its time a guest may still be reported by its host. The
   engine's own clock starts once the module is compiled."
  2000)

(def ^:private late-exit
  "Exit code of a host process that gave up on its guest."
  75)

(def ^:private host-program
  "What the host process evaluates. It reads its order from standard input
   and prints what wasm/run answers."
  (wire/print-edn
   (list 'let '[{:keys [guest opts late-ms]} (clojure.edn/read-string (slurp *in*))]
         (list 'future '(Thread/sleep late-ms) (list 'System/exit late-exit))
         '(prn (wasm/run guest opts))
         '(flush)
         '(System/exit 0))))

;; =============================================================================
;; Promote: a Step as an order to the host, its reply as a GuestExit
;; =============================================================================

(defn- output-cap
  "L1 Promote: bytes a guest may write on one stream under `limits`: what the
   program may print, and room for its Frame."
  [limits]
  (+ (:output limits) frame/max-frame-bytes))

(defn- wasm-options
  "L1 Promote: the options of wasm/run for `step` in directory `dir`."
  [{:keys [mark record program limits]} dir]
  {:args             ["cljw" "-"]
   :stdin            (guest/source mark record program)
   :dir              dir
   :fuel             (:fuel limits)
   :max-memory-pages (:memory limits)
   :timeout-ms       (:time limits)
   :max-output-bytes (output-cap limits)})

(defn- order
  "L1 Promote: the text a host process for `step` in `dir` reads."
  [guest step dir]
  (wire/print-edn {:guest   guest
                   :opts    (wasm-options step dir)
                   :late-ms (+ grace-ms (get-in step [:limits :time]))}))

(def ^:private trap-kinds
  "The engine's word for each budget it stops a guest for."
  {"out_of_fuel" :fuel "interrupted" :time})

(defn- trap-of
  "L1 Promote: the :trap the host process reported on its own standard error
   `host-err`, or nil. The guest's streams are not that one: they come back
   as :out and :err of the reply, so a guest cannot write here."
  [host-err]
  (when-let [[_ kind] (re-find #"zwasm: trap kind=(\w+)" host-err)]
    (get trap-kinds kind :unknown)))

(defn- guest-exit
  "L1 Promote: the GuestExit of wasm/run's `result` under `limits`."
  [limits host-err {:keys [exit out err]}]
  (let [trap (trap-of host-err)
        cap  (output-cap limits)]
    (cond-> {:exit exit :out out :err err
             :full? (boolean (some #(<= cap (output/size %)) [out err]))}
      trap (assoc :trap trap))))

(def ^:private late
  {:exit late-exit :out "" :err "" :full? false :trap :time})

(defn- host-failed
  "L1 Promote: the refusal of a host process that could not run the guest."
  [why]
  (answer/refusal :sandbox/host-failed
                  (str "the sandbox could not run the program: " (subs why 0 (min 500 (count why))))))

(def ^:private RunReply
  "What wasm/run answers. Open: a later cljw may say more."
  [:map [:exit :int] [:out :string] [:err :string]])

(defn- run-reply
  "L1 Promote: Ok of the RunReply a host process printed as `out`, or the
   refusal that says what it printed instead."
  [out]
  (let [[reply & more :as values] (:ok (frame/read-edn (str "[" out "\n]")))]
    (cond (nil? values)                      (host-failed "its host answered something that is not EDN")
          (empty? values)                    (host-failed "its host answered nothing")
          more                               (host-failed "its host answered more than one value")
          (not (m/validate RunReply reply))  (host-failed "its host answered something that is not a guest's exit")
          :else                              (answer/ok reply))))

(defn- read-reply
  "L1 Promote: Ok of the GuestExit in `reply`, what `sh` answered for the
   host process, or a refusal."
  [limits {:keys [exit out err]}]
  (cond (= late-exit exit) (answer/ok late)
        (zero? exit)       (answer/let-answer [reply (run-reply out)]
                             (answer/ok (guest-exit limits err reply)))
        :else              (host-failed (str "its host ended with exit code " exit " " (str/trim err)))))

;; =============================================================================
;; Boundary
;; =============================================================================

(defn- must!
  "L3 Boundary: run `command`, throwing when it fails."
  [& command]
  (let [{:keys [exit err]} (apply shell/sh command)]
    (when-not (zero? exit) (throw (ex-info (str/trim err) {})))))

(defn- in-empty-dir!
  "L3 Boundary: the value of (f path) with a new, empty, read-only directory
   named after `id`, gone afterwards. mkdir fails on a path that exists, so
   nobody can prepare one."
  [id f]
  (let [path (str (io/file (System/getProperty "java.io.tmpdir") (str "autonomous-sandbox-" id)))]
    (must! "mkdir" "-m" "0555" path)
    (try (f path)
         (finally (shell/sh "rm" "-rf" path)))))

(def ^:private watched
  "A shell script that runs the command after its first argument and kills it
   when it has not ended after that many seconds: then its exit code is
   late-exit, else the command's. It removes the directory it runs in, so
   that one is gone even when the bridge is killed meanwhile, and when the
   script itself is told to stop: then the command is killed too. It waits
   for what it killed, so nothing is left to a parent that does not.

   Its own trap is set after the watcher is started: a watcher that still
   had that trap when it is told to stop would not stop. A script told to
   stop before that leaves the command to the watcher. The watcher ends its
   sleep with -9 for the same reason: a sleep that has only just been forked
   still has the watcher's trap and would miss a TERM."
  (str "dir=$(pwd); limit=$1; shift; s=\n"
       "exec 3<&0; \"$@\" <&3 & host=$!\n"
       "( exec 3<&-; trap 'kill -9 $s && wait $s; exit 0' TERM; sleep \"$limit\" & s=$!; wait $s\n"
       "  trap '' TERM; kill -9 $host; exit " late-exit " ) >/dev/null 2>&1 & watch=$!\n"
       "trap 'kill -9 $host; kill $watch; wait; cd / && rmdir \"$dir\"; exit 143' TERM INT HUP 2>/dev/null\n"
       "exec 3<&-; wait $host; code=$?\n"
       "kill $watch 2>/dev/null; wait $watch; [ $? = " late-exit " ] && code=" late-exit "\n"
       "cd / && rmdir \"$dir\" 2>/dev/null\n"
       "exit $code"))

(defn- deadline-s
  "L1 Promote: seconds a host process for a step of `time` ms may live. It
   ends itself before that; this is for one that does not."
  [time]
  (+ 2 (quot (+ time grace-ms 999) 1000)))

(defn- host!
  "L3 Boundary: what `sh` answers for a host process given `text` in `dir`,
   for a step of `time` ms. It waits no longer than that takes, even when a
   process the host left behind still holds its output."
  [cljw text dir time]
  (let [limit (deadline-s time)
        done  (future (shell/sh "sh" "-c" watched "sh" (str limit) cljw "-e" host-program
                                :in text :dir dir :env {"PATH" (System/getenv "PATH")}))]
    (deref done (* 1000 (+ 2 limit)) {:exit late-exit :out "" :err ""})))

(defrecord CljwRunner [cljw guest]
  port/IGuestRunner
  (-run-step [_ {:keys [id limits] :as step}]
    (try (read-reply limits (in-empty-dir! id #(host! cljw (order guest step %) % (:time limits))))
         (catch Exception e (host-failed (str (ex-message e)))))))

(defn- absolute
  "L3 Collect: `path` seen from this process's directory."
  [path]
  (.getAbsolutePath (io/file path)))

(defn- program-path
  "L3 Collect: `cljw` as a host process finds it: a bare name on the PATH, or
   an absolute path, since the process does not start in this directory."
  [cljw]
  (if (str/includes? cljw "/") (absolute cljw) cljw))

(defn runner
  "L3 Boundary: the runner of guest file `guest` hosted by `cljw` (default:
   the one on the PATH). Throws when there is no such file."
  [{:keys [guest cljw]}]
  (when-not (.exists (io/file guest))
    (throw (ex-info (str "sandbox guest " guest " does not exist") {:guest guest})))
  (->CljwRunner (program-path (or cljw "cljw")) (absolute guest)))
