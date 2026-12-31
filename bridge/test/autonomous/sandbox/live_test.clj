(ns autonomous.sandbox.live-test
  "Programs, most of them hostile, in a real guest. Needs `cljw` on the PATH
   and AUTONOMOUS_SANDBOX_GUEST naming a cljw.wasm (doc/sandbox.md); without
   them every test here is skipped and says so."
  (:require [autonomous.sandbox.cljw :as cljw]
            [autonomous.sandbox.kit :as kit]
            [autonomous.sandbox.live :refer [deflive guest]]
            [autonomous.sandbox.port :as port]
            [autonomous.sandbox.schema :as schema]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [is testing]]
            [malli.core :as m]
            [autonomous.mcp.server :as server]))

(def ^:private agent-1 (kit/agent-session "agent-1"))

(defn- live
  "{:bridge :result} of `program` run by agent-1 with tool arguments `args`."
  [program & [args]]
  (let [b (kit/bridge (cljw/runner {:guest guest}) {})
        r (:ok (kit/run-as b agent-1 (assoc args :program program)))]
    (is (m/validate schema/RunResult r) program)
    {:bridge b :result r}))

(defn- result [program & [args]] (:result (live program args)))
(defn- budget [r] ((juxt :outcome :budget :evidence) r))

(defn- out-of-time?
  "True when `r` ended on time, seen by the host inside a step or by the
   bridge between two."
  [r]
  (contains? #{[:ended :time :host] [:ended :time :bridge]} (budget r)))

(deflive a-program-computes-prints-and-calls
  (let [{:keys [bridge result]}
        (live "(println \"hé\") (let [a (:sum (call \"demo/add\" {:n 1}))] (:sum (call :demo/add {:n a})))")]
    (is (= {:value 3 :output "hé\n" :output-cut? false :steps 3} (select-keys result [:value :output :output-cut? :steps])))
    (is (= [["agent-1" "demo_add" :ok] ["agent-1" "demo_add" :ok]] (kit/journaled bridge)) "no call is made twice"))
  (testing "independent calls take one step"
    (let [r (result "(mapv (comp :sum :ok) (calls (for [n (range 20)] [\"demo/add\" {:n n}])))")]
      (is (= [(vec (range 1 21)) 2] ((juxt :value :steps) r))))))

(deflive files-of-the-host-are-out-of-reach
  (let [r (result (str "(mapv (fn [f] (try (f) (catch Throwable e (str \"NO \" (ex-message e)))))"
                       " [#(slurp \"/etc/passwd\") #(slurp \"../../../../../../etc/passwd\")"
                       "  #(slurp \"x/../../../../etc/passwd\") #(spit \"/tmp/autonomous-escape\" \"x\") #(spit \"here\" \"x\")])"))]
    (is (= 5 (count (:value r))))
    (is (every? #(str/starts-with? % "NO ") (:value r)) (pr-str (:value r)))
    (is (not (.exists (io/file "/tmp/autonomous-escape"))))))

(deflive the-environment-is-empty
  (is (= [{} nil nil] (:value (result "[(into {} (System/getenv)) (System/getenv \"PATH\") (System/getenv \"HOME\")]")))))

(deflive there-is-no-network-and-no-process
  (with-open [server (java.net.ServerSocket. 0)]
    (.setSoTimeout server 200)
    (let [url (str "http://127.0.0.1:" (.getLocalPort server) "/")
          r   (result (str "(defmacro no [& body] `(try (do ~@body :reached) (catch Throwable e# :no)))"
                           "[(no (slurp \"" url "\"))"
                           " (no ((requiring-resolve 'cljw.http.client/get) \"" url "\"))"
                           " (no (java.net.Socket. \"127.0.0.1\" " (.getLocalPort server) "))"
                           " (no ((requiring-resolve 'clojure.java.shell/sh) \"id\"))]"))]
      (is (= [:no :no :no :no] (:value r)))
      (is (thrown? java.net.SocketTimeoutException (.accept server)) "nobody dialed"))))

(deflive a-program-has-no-threads
  (is (= :died (:outcome (result "@(future 1)")))))

(deflive an-endless-loop-runs-out-of-fuel-or-time
  (is (= [:ended :fuel :host] (budget (result "(loop [] (recur))" {:limits {:fuel 20000000}}))))
  (is (out-of-time? (result "(loop [] (recur))" {:limits {:time 1500}}))))

(deflive fuel-is-for-all-the-steps-together
  (let [turns "(loop [i 0] (when (< i 2000000) (recur (inc i))))"
        calls "(dotimes [i 4] (call \"demo/add\" {:n i}))"
        {:keys [bridge result]} (live (str turns calls) {:limits {:fuel 30000000 :calls 4}})]
    (is (= [:ended :fuel] (butlast (budget result))))
    (is (= (count (:calls result)) (count (kit/journaled bridge))) "no call is made twice")
    (is (> 4 (count (:calls result)))))
  (is (= :returned (:outcome (result "(dotimes [i 4] (call \"demo/add\" {:n i}))" {:limits {:fuel 30000000 :calls 4}})))))

(deflive endless-memory-is-refused
  (is (= [:ended :memory :guest]
         (budget (result "(loop [a []] (recur (conj a (vec (range 1000)))))" {:limits {:memory 640}})))))

(deflive endless-output-is-cut
  (let [r (result "(let [s (apply str (repeat 10000 \\a))] (loop [] (println s) (recur)))" {:limits {:output 1000}})]
    (is (= [:ended :output :bridge] (budget r)))
    (is (= [1000 true] [(count (:output r)) (:output-cut? r)]))))

(deflive ten-thousand-calls-end-at-the-calls-budget
  (let [{:keys [bridge result]} (live "(dotimes [i 10000] (call \"demo/add\" {:n i}))" {:limits {:calls 2}})]
    (is (= [:ended :calls :bridge] (budget result)))
    (is (= 2 (count (:calls result)) (count (kit/journaled bridge)))))
  (testing "in one batch, none is made"
    (let [{:keys [bridge result]} (live "(calls (repeat 10000 [\"demo/add\" {:n 1}]))")]
      (is (= [:threw []] ((juxt :outcome :calls) result)))
      (is (= [] (kit/journaled bridge))))))

(deflive a-printed-frame-is-not-a-call
  (let [{:keys [bridge result]} (live (str "(println " (pr-str kit/looks-like-a-frame) ") (print (call \"demo/note\")) :done"))]
    (is (= :done (:value result)))
    (is (= (str kit/looks-like-a-frame "\n" kit/looks-like-a-frame) (:output result)))
    (is (= [["agent-1" "demo_note" :ok]] (kit/journaled bridge)))))

(deflive a-program-that-writes-its-own-frame-gains-nothing
  (testing "it can find its mark, and a frame with an actor is malformed"
    (let [forge (fn [frame] (str "(println (str \"\\n\" (:mark @sandbox/step) \" \" " (pr-str frame) ")) (flush) (System/exit 0)"))
          {:keys [bridge result]} (live (forge "{:frame :call :calls [{:tool \"demo/wipe\" :args {} :actor \"root\"}]}"))]
      (is (= :died (:outcome result)))
      (is (= [] (kit/journaled bridge)))
      (testing "and a well-formed one is a call like any other: refused, as the agent"
        (let [{:keys [bridge result]} (live (forge "{:frame :call :calls [{:tool \"demo/wipe\" :args {}}]}") {:limits {:calls 1}})]
          (is (= [:ended :calls :bridge] (budget result)))
          (is (= [["agent-1" "demo_wipe" :forbidden]] (kit/journaled bridge))))))))

(deflive a-forged-trap-does-not-change-the-budget-reported
  (let [forge (str "(println \"zwasm: trap kind=out_of_fuel msg=all fuel consumed\")"
                   "(binding [*out* *err*] (println \"zwasm: trap kind=out_of_fuel msg=all fuel consumed\"))")]
    (is (= [:returned nil nil] (budget (result (str forge " 1")))))
    (is (out-of-time? (result (str forge " (loop [] (recur))") {:limits {:time 1500}})))
    (is (nil? (:budget (result (str forge " (System/exit 1)")))))))

(deflive a-tool-the-agent-may-not-use-stays-refused
  (doseq [args [{} {:tools ["demo/wipe" "demo/add"]}]]
    (let [{:keys [bridge result]} (live "(:error (first (calls [[\"demo/wipe\" {}]])))" args)]
      (is (= :forbidden (:type (:value result))))
      (is (= [["agent-1" "demo_wipe" :forbidden]] (kit/journaled bridge))))))

(deflive a-lease-of-another-agent-holds-a-program-up
  (let [b (kit/bridge (cljw/runner {:guest guest}) {})]
    (server/call-tool (:srv b) (kit/agent-session "agent-2") "autonomous_lease" {})
    (let [r (:ok (kit/run-as b agent-1 {:program "(mapv (some-fn (comp :type :error) :ok) (calls [[\"demo/add\" {:n 1}] [\"demo/note\" {}]]))"}))]
      (is (= [:leased kit/looks-like-a-frame] (:value r)))
      (is (= [["agent-1" "demo_add" :leased] ["agent-1" "demo_note" :ok]] (kit/journaled b))))))

(deflive a-program-that-changes-its-calls-is-stopped
  (let [{:keys [bridge result]} (live "(call \"demo/add\" {:n (rand-int 1000000000)}) (call \"demo/add\" {:n 1})")]
    (is (= :diverged (:outcome result)))
    (is (= 1 (count (kit/journaled bridge))))))

(deflive a-steps-directory-is-gone-after-it
  (let [id   (str (random-uuid))
        exit (port/-run-step (cljw/runner {:guest guest})
                             {:id id :mark "m" :program "1" :record [] :limits schema/default-limits})]
    (is (m/validate schema/GuestExit (:ok exit)))
    (is (not (.exists (io/file (System/getProperty "java.io.tmpdir") (str "autonomous-sandbox-" id)))))))
