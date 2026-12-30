(ns autonomous.provider-allowlist-test
  "provider-allowlist end to end through rpc: an allowed provider runs at
   once, past the approval gate; any other value, however it is spelled,
   waits for a human (or is refused when there is no gate); scopes come
   first in either composition order."
  (:require [autonomous.approval :as approval]
            [autonomous.contract :as contract]
            [autonomous.core :as a]
            [autonomous.decorator :as decorator]
            [autonomous.runtime.registry :as registry]
            [autonomous.support.wait :as wait]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [clojure.data.json :as json]))

(def providers
  "As the payment service resolves them: the real bank and its simulator."
  [{:code "301" :name "Silver"} {:code "silver-sim" :name "SilverSim"}])

(def ^:private allowlist
  (decorator/provider-allowlist {:path [:provider] :providers providers :allowed ["silver-sim"]}))

(def ^:private runs (atom []))

(defn- fixture-app! []
  (reset! runs [])
  (a/set-app-info! {:name "allowlist" :description "test app"})
  (a/reg-tool :transfer {:description "Create a transfer"
                         :input [:map [:provider :any] [:amount :int]]
                         :handler (fn [args _] (swap! runs conj (:provider args)) {:charged (:amount args)})}))

(use-fixtures :each (fn [t] (registry/with-instance (registry/make-runtime) #(do (fixture-app!) (t)))))

(def ^:private rw {:actor "persona-1" :scopes [:read :write]})

(defn- call
  ([args] (call rw args))
  ([grant args] (a/rpc (merge grant {:op :call :tool "transfer" :args args}))))

(defn- poll-until-settled
  "The poll answer of parked `id` once the runtime has settled it; throws
   naming the id when it has not within the wait's deadline."
  [id]
  (wait/await-settled! (wait/bound-state) id)
  (a/rpc (merge rw {:op :poll :id id})))

(defn- settled [r] (if (:pending r) (poll-until-settled (:pending r)) r))

(defn- gated! [verdicts]
  (let [asker (approval/queue-asker verdicts)]
    (a/decorate! (a/each-tool (comp allowlist (decorator/require-approval {:asker asker :timeout-ms 1000}))))
    asker))

(deftest an-allowed-provider-skips-the-human
  (let [asker (gated! [])]
    (doseq [v ["silver-sim" "SilverSim" "silversim" "SILVERSIM"]]
      (is (= {:ok {:charged 1}} (call {:provider v :amount 1})) v))
    (is (empty? @(:requests asker)) "no human was asked")
    (is (= 4 (count @runs)))))

(deftest any-other-value-goes-to-the-human
  (let [values ["301" "Silver" "silver" "SILVER" 301 "0301" " silver-sim" "silver-sim " "silver-sim\n"
                "SILVER-SIM" "Silver-Sim" "silver_sim" "ſilversim" "silversım" "SilverSim\u200b" "" nil]
        asker  (gated! (repeat (count values) {:decision :deny :approver "bob"}))]
    (doseq [v values]
      (is (= :approval-denied (get-in (settled (call {:provider v :amount 1})) [:error :type])) (pr-str v)))
    (is (= (count values) (count @(:requests asker))) "every one was put to the human")
    (is (empty? @runs) "none ran")))

(deftest the-real-bank-runs-once-a-human-approves
  (let [asker (gated! [{:decision :approve :approver "ana"}])]
    (is (= {:ok {:charged 5}} (settled (call {:provider "301" :amount 5}))))
    (is (= ["301"] @runs))
    (is (= "301" (get-in (first @(:requests asker)) [:args :provider])))))

(deftest without-an-approval-gate-anything-else-is-refused
  (a/decorate! (a/each-tool allowlist))
  (let [r (call {:provider "301" :amount 1})]
    (is (= :provider-not-allowed (get-in r [:error :type])))
    (is (= {:path [:provider] :allowed ["SilverSim" "silver-sim"]} (get-in r [:error :data]))))
  (is (= :provider-not-allowed (get-in (call {:amount 1 :provider nil}) [:error :type])))
  (is (= {:ok {:charged 2}} (call {:provider "silver-sim" :amount 2})))
  (is (= ["silver-sim"] @runs)))

(deftest a-refusal-is-journaled
  (a/journal-calls! {:errors? true})
  (a/decorate! (a/each-tool allowlist))
  (call {:provider "Silver" :amount 1})
  (is (= :provider-not-allowed
         (:outcome (last (filter #(= :autonomous/call (:kind %)) (:entries (:ok (a/rpc {:op :journal})))))))))

(deftest a-key-a-json-decoder-folds-onto-the-path-is-refused
  (a/reg-tool :charge {:description "Create a charge, the body sent whole"
                       :input [:map [:body [:map [:provider :any]]]]
                       :handler (fn [args _] (swap! runs conj (:body args)) {:sent (:body args)})})
  (let [asker (approval/queue-asker (repeat 10 {:decision :approve :approver "ana"}))
        nested (decorator/provider-allowlist {:path [:body :provider] :providers providers
                                              :allowed ["silver-sim"]})]
    (a/decorate! (a/each-tool (comp nested (decorator/require-approval {:asker asker :timeout-ms 1000}))))
    (doseq [sibling [:Provider "Provider" :PROVIDER "PROVIDER" "provider" (keyword "PROVİDER")
                     "pROVIDER"]
            :let [body (assoc {:provider "silver-sim"} sibling "301")]
            :when (not= sibling :provider)]
      (let [r (a/rpc (merge rw {:op :call :tool "charge" :args {:body body}}))]
        (is (= :provider-ambiguous (get-in r [:error :type])) (pr-str sibling))))
    (is (empty? @(:requests asker)) "no human was shown one provider while the service would read another")
    (is (empty? @runs) "nothing was sent"))
  (testing "the Kelvin sign and the long s fold like k and s, as Go folds them"
    (is (decorator/ambiguous-path? [:bank-key] {:bank-key "silver-sim" (keyword "ban\u212a-key") "301"}))
    (is (decorator/ambiguous-path? [:bank-key] {:bank-key "silver-sim" "BAN\u212a-\u212aEY" "301"}))
    (is (decorator/ambiguous-path? [:sim] {:sim "silver-sim" "\u017fIM" "301"})))
  (testing "a folding key at an outer level is refused too"
    (is (decorator/ambiguous-path? [:body :provider] {:body {:provider "silver-sim"} "BODY" {:provider "301"}})))
  (testing "unrelated keys are fine"
    (is (not (decorator/ambiguous-path? [:body :provider] {:body {:provider "silver-sim" :amount 1 :providers 2}})))))

(deftest keys-are-compared-as-the-encoder-writes-them
  (testing "a namespaced keyword or a symbol is written by its name"
    (doseq [k [:x/Provider :x/provider :a.b/PROVIDER 'Provider 'x/provider "x/Provider"]]
      (is (= (decorator/wire-key k)
             (first (keys (json/read-str (json/write-str {k 1})))))
          (pr-str k))))
  (testing "a sibling that only differs by namespace, case or kind is refused"
    (doseq [sibling [:x/Provider :x/provider :pay/PROVIDER 'Provider 'provider 'x/provider]]
      (is (decorator/ambiguous-path? [:provider] {:provider "silver-sim" sibling "301"}) (pr-str sibling))
      (is (decorator/ambiguous-path? [:body :provider] {:body {:provider "silver-sim" sibling "301"}})
          (pr-str sibling))))
  (testing "a key with no agreed wire text, or a non-ASCII one, fails closed"
    (doseq [odd [1 nil true [:a] (keyword "pr\u00f6vider") "\u212aey" "\u017fum" (symbol "\u1fd3")]]
      (is (decorator/ambiguous-path? [:provider] {:provider "silver-sim" odd "x"}) (pr-str odd))))
  (testing "a namespaced path key is matched by its wire name too"
    (is (decorator/ambiguous-path? [:x/provider] {:x/provider "silver-sim" :provider "301"})))
  (testing "plain ASCII siblings with other names are fine"
    (is (not (decorator/ambiguous-path? [:provider] {:provider "silver-sim" :amount 1 'payer "a" "memo" "1"})))))

(deftest a-namespaced-sibling-never-reaches-the-service
  (let [asker (approval/queue-asker (repeat 5 {:decision :approve :approver "ana"}))]
    (a/decorate! (a/each-tool (comp allowlist (decorator/require-approval {:asker asker :timeout-ms 1000}))))
    (doseq [sibling ["x/Provider" "x/provider"]]
      (let [args (json/read-str (json/write-str {"provider" "silver-sim" sibling "301" "amount" 1}) :key-fn keyword)
            r    (call args)]
        (is (= :provider-ambiguous (get-in r [:error :type])) sibling)))
    (is (empty? @(:requests asker)))
    (is (empty? @runs))))

(deftest a-second-allowlist-cannot-widen-the-first
  (a/decorate! (a/each-tool allowlist))
  (let [wider (decorator/provider-allowlist {:path [:provider] :providers providers
                                             :allowed ["301" "silver-sim"]})]
    (is (thrown? clojure.lang.ExceptionInfo (a/decorate! (a/each-tool wider)))
        "the runtime refuses the decoration and keeps the first")
    (is (= :provider-not-allowed (get-in (call {:provider "301" :amount 1}) [:error :type])))
    (is (empty? @runs) "301 never ran"))
  (testing "the same allowlist again is harmless"
    (a/decorate! (a/each-tool allowlist))
    (is (= {:ok {:charged 1}} (call {:provider "silver-sim" :amount 1})))))

(deftest providers-the-service-could-confuse-are-refused
  (doseq [ps [[{:code "silver-sim" :name "Silver"} {:code "301" :name "Silver"}]
              [{:code "silver-sim" :name "SILVER"} {:code "301" :name "silver"}]
              [{:code "silver-sim" :name "Silver\u212a"} {:code "301" :name "SilverK"}]
              [{:code "silver-sim" :name "301"} {:code "301" :name "Silver"}]
              [{:code "301" :name "SILVER-SIM"} {:code "silver-sim" :name "SilverSim"}]
              [{:code "silver-sim"} {:code "silver-sim" :name "Other"}]
              [{:code "silver-sim" :name "Silver\u017fim"} {:code "301" :name "Silver"}]
              [{:code "silver-sim" :name "SilverSim"} {:code "30\u0661" :name "Silver"}]]]
    (is (= :invalid-allowlist
           (try (decorator/provider-allowlist {:path [:provider] :providers ps :allowed ["silver-sim"]}) nil
                (catch clojure.lang.ExceptionInfo e (:autonomous/error (ex-data e)))))
        (pr-str ps)))
  (is (fn? (decorator/provider-allowlist {:path [:provider] :providers providers :allowed ["silver-sim"]}))
      "the real configuration is accepted"))

(deftest scope-is-checked-first-in-either-order
  (doseq [[label d] [["allowlist outside" (comp allowlist (decorator/require-scope :payments))]
                     ["allowlist inside" (comp (decorator/require-scope :payments) allowlist)]]]
    (testing label
      (reset! runs [])
      (a/decorate! (a/each-tool d))
      (is (= :forbidden (get-in (call {:provider "silver-sim" :amount 1}) [:error :type])))
      (is (= :forbidden (get-in (call {:provider "301" :amount 1}) [:error :type])))
      (is (empty? @runs))
      (is (= {:ok {:charged 1}} (call (update rw :scopes conj :payments) {:provider "silver-sim" :amount 1}))))))

(deftest the-allowlist-is-in-the-decorator-law
  (let [d (:provider-allowlist contract/tool-decorators)
        t {:name "t" :input [:map [:provider :string]] :output [:map]}]
    (is (fn? d))
    (is (contains? (d t) :autonomous.decorator/allowlist))
    (is (= (select-keys t [:input :output]) (select-keys (d t) [:input :output])))))

(deftest bad-options-throw-at-construction
  (doseq [opts [{:path [] :providers providers :allowed ["silver-sim"]}
                {:path [:provider] :providers [] :allowed ["silver-sim"]}
                {:path [:provider] :providers providers :allowed []}
                {:path [:provider] :providers providers :allowed ["card-sim"]}
                {:path [:provider] :providers providers :allowed "silver-sim"}
                {:path :provider :providers providers :allowed ["silver-sim"]}]]
    (is (= :invalid-allowlist (try (decorator/provider-allowlist opts) nil
                                   (catch clojure.lang.ExceptionInfo e (:autonomous/error (ex-data e)))))
        (pr-str opts))))

(defn- ascii-lower [s] (apply str (map #(if (<= (int \A) (int %) (int \Z)) (char (+ 32 (int %))) %) s)))

(def ^:private look-alikes
  "Code points a Unicode case fold (Go's EqualFold, Java's
   equalsIgnoreCase) maps onto an ASCII letter of the sim's name, plus
   fullwidth forms and a dotless i, keyed by the letter they stand in for."
  {\s [\u017f "\uff53" "\uff33"]              ; long s, fullwidth s and S
   \S [\u017f "\uff33"]
   \k [\u212a "\uff4b"]                       ; Kelvin sign, fullwidth k
   \i [\u0131 \u0130 "\uff49"]                ; dotless i, dotted I, fullwidth i
   \m ["\uff4d"]
   \l ["\uff4c"]
   \v ["\uff56" \u03bd]                       ; fullwidth v, Greek nu
   \e ["\uff45" \u0435]                       ; fullwidth e, Cyrillic ie
   \r ["\uff52"]
   \- ["\uff0d" \u2010]})

(def ^:private swapped
  "The sim's code or name with one or more letters replaced by a look-alike."
  (gen/let [base  (gen/elements ["silver-sim" "SilverSim" "silversim"])
            picks (gen/vector (gen/elements (range 1000)) (count base))
            swaps (gen/vector gen/boolean (count base))]
    (let [s (apply str (map (fn [ch pick swap?]
                              (let [alts (get look-alikes (Character/toLowerCase (char ch)) (get look-alikes ch))]
                                (if (and swap? (seq alts)) (str (nth alts (mod pick (count alts)))) (str ch))))
                            base picks swaps))]
      (if (= s base) (str (subs s 0 1) "\u212a" (subs s 1)) s))))

(def ^:private fold-alike
  "The sim's name with at least one letter replaced by a code point a
   Unicode case fold takes for it (long s for s, dotless or dotted i for
   i): every one equalsIgnoreCase \"silversim\", none is ASCII."
  (gen/let [base  (gen/elements ["silversim" "SilverSim" "SILVERSIM"])
            swaps (gen/vector gen/boolean (count base))
            first-swap (gen/elements [0 6 1 7])]
    (apply str (map-indexed (fn [i ch]
                              (let [lc (Character/toLowerCase (char ch))]
                                (if (or (= i first-swap) (nth swaps i))
                                  (case lc \s "\u017f" \i (if (even? i) "\u0131" "\u0130") (str ch))
                                  (str ch))))
                            base))))

(def ^:private spelling
  "Strings near the sim's code and name: case flips, padding, code points
   swapped for look-alikes (some a Unicode case fold accepts), plus
   arbitrary strings."
  (gen/one-of [gen/string
               gen/string-ascii
               swapped
               fold-alike
               (gen/let [base (gen/elements ["silver-sim" "SilverSim" "301" "Silver"])
                         flips (gen/vector gen/boolean (count base))
                         pad (gen/elements ["" " " "\t" "\u00a0" "\u200b" "%20"])]
                 (str pad (apply str (map #(if %2 (str/upper-case (str %1)) (str %1)) base flips)) pad))]))

(deftest the-generator-reaches-look-alikes-a-unicode-fold-would-accept
  (let [sample (gen/sample fold-alike 100)]
    (is (every? #(.equalsIgnoreCase "silversim" ^String %) sample)
        "a resolver folding with Unicode rules would allow every one of them")
    (is (not-any? #(re-matches #"[\x20-\x7E]+" %) sample) "none is ASCII")
    (is (not-any? #(decorator/resolve-provider providers %) sample) "the real resolver allows none")))

(deftest a-unicode-folding-resolver-is-caught
  (let [mutant (fn [providers v]
                 (when (string? v)
                   (or (some #(when (= v (:code %)) (:code %)) providers)
                       (some #(when (and (:name %) (.equalsIgnoreCase ^String (:name %) ^String v)) (:code %)) providers))))
        r (tc/quick-check 500 (prop/for-all [s spelling]
                                (= (mutant providers s) (decorator/resolve-provider providers s))))]
    (is (not (:pass? r)) "the property distinguishes the mutant from the real resolver")))

(deftest only-the-service-spellings-of-an-allowed-provider-are-allowed
  (let [r (tc/quick-check 500
            (prop/for-all [s spelling]
              (= (= "silver-sim" (decorator/resolve-provider providers s))
                 (boolean (or (= s "silver-sim")
                              (and (re-matches #"[\x20-\x7E]+" s) (= "silversim" (ascii-lower s))))))))]
    (is (:pass? r) (pr-str (:shrunk r)))))
