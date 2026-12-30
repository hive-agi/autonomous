(ns autonomous.approval-whole-test
  "What a human is asked about is the whole of what would run: a gated call
   either puts all its arguments in the approval request, or is refused
   before anybody is asked."
  (:require [autonomous.approval :as approval]
            [autonomous.core :as a]
            [autonomous.decorator :as decorator]
            [autonomous.domain.wire :as wire]
            [autonomous.runtime.registry :as registry]
            [autonomous.support.wait :as wait]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [autonomous.runtime.trace :as trace]
            [autonomous.domain.journal :as journal]))

(def ^:private ran (atom []))

(def ^:private asker (atom nil))

(use-fixtures :each
  (fn [t]
    (registry/with-instance (registry/make-runtime)
      #(do (reset! ran [])
           (reset! asker (approval/queue-asker (repeat 40 {:decision :approve :approver "ana"})))
           (a/set-app-info! {:name "whole" :description "test app"})
           (a/reg-tool :pay {:description "Move money" :input [:map]
                             :handler (fn [args _] (swap! ran conj args) :paid)})
           (a/decorate! (a/each-tool (decorator/require-approval {:asker @asker :timeout-ms 1000})))
           (t)))))

(def ^:private rw {:actor "agent-1" :scopes [:read :write]})

(defn- call
  ([args] (call rw args))
  ([grant args]
   (let [r (a/rpc (merge grant {:op :call :tool "pay" :args args}))]
     (if-let [id (:pending r)]
       (do (wait/await-settled! (wait/bound-state) id)
           (a/rpc (merge grant {:op :poll :id id})))
       r))))

(defn- asked [] @(:requests @asker))

(def ^:private half (subs "\ud83d\ude00" 0 1))

(defn- nested [n] (nth (iterate vector 1) n))

(deftest a-call-that-cannot-be-shown-whole-is-refused-before-anyone-is-asked
  (doseq [[label args problem limit]
          [["a long list"             {:to (vec (range (inc wire/max-items)))}         :too-many-items wire/max-items]
           ["a long list, deep"       {:a [{:b (range (inc wire/max-items))}]}         :too-many-items wire/max-items]
           ["a long list in a set"    {:a #{(vec (range (inc wire/max-items)))}}       :too-many-items wire/max-items]
           ["a list without an end"   {:to (range)}                                    :too-many-items wire/max-items]
           ["nesting"                 {:to (nested (inc wire/max-depth))}              :too-deep       wire/max-depth]
           ["keys with one text"      {1 "a" "1" "b"}                                  :same-text      nil]
           ["set items with one text" {:to #{(java.time.Year/of 2030) "2030"}}         :same-text      nil]
           ["a pattern"               {:to #"a"}                                       :no-data        nil]
           ["half a character"        {:to (str "acct" half)}                          :unwritable     nil]
           ["half a character, key"   {(str "acct" half) 1}                            :unwritable     nil]
           ["half a character, name"  {:to (keyword (str "acct" half))}                :unwritable     nil]
           ["bytes"                   {:to (byte-array [1 2 3])}                       :no-data        nil]
           ["an object"               {:to (Object.)}                                  :no-data        nil]]]
    (testing label
      (let [r (call args)]
        (is (= :approval-unshowable (get-in r [:error :type])))
        (is (= problem (get-in r [:error :data :problem])))
        (is (= limit (get-in r [:error :data :limit])))
        (when limit
          (is (str/includes? (str (get-in r [:error :message])) (str limit)) "the message names the limit"))
        (is (= 0 (count (asked))) "nobody was asked")
        (is (= 0 (count @ran)) "the tool did not run")
        (reset! (:requests @asker) [])
        (reset! ran [])))))

(deftest a-caller-whose-name-cannot-be-written-is-refused-too
  (is (= :approval-unshowable (get-in (call (assoc rw :actor (str "agent" half)) {:to 1}) [:error :type])))
  (is (empty? (asked)))
  (is (empty? @ran)))

(deftest an-exception-among-the-arguments-is-refused-too
  (is (= :approval-unshowable (get-in (call {:why (ex-info "boom" {:a 1})}) [:error :type])))
  (is (empty? (asked)))
  (is (empty? @ran)))

(deftest what-fits-is-asked-whole-and-runs
  (doseq [args [{:to (vec (range wire/max-items))}
                {:to (nested (dec wire/max-depth))}
                {:to (into {} (map (juxt str identity)) (range (inc wire/max-items)))}
                {:to (set (range (inc wire/max-items)))}
                {:memo (apply str (repeat 100000 "x"))}
                {:memo "\ud83d\ude00"}]]
    (reset! ran [])
    (reset! (:requests @asker) [])
    (is (= {:ok :paid} (call args)))
    (is (= [args] (map :args (asked))) "the request holds every argument")
    (is (= [args] @ran)))
  (testing "a value whose text is all of it is shown as that text"
    (call {:on (java.time.LocalDate/of 2030 1 2)})
    (is (= {:on "2030-01-02"} (:args (last (asked)))))))

(deftest every-change-of-the-arguments-changes-the-request
  (let [base     {:to (vec (range wire/max-items)) :memo (apply str (repeat 5000 "x")) :tags #{:a :b} :deep (nested 100)}
        variants [base
                  (assoc-in base [:to (dec wire/max-items)] -1)
                  (update base :to pop)
                  (update base :memo #(str (subs % 1) "y"))
                  (update base :memo str "x")
                  (update base :tags conj :c)
                  (assoc base :deep (nested 101))
                  (assoc base :more nil)]]
    (run! call variants)
    (is (= (count variants) (count (asked))))
    (is (apply distinct? (map wire/print-edn (asked))))))

(deftest a-value-cut-to-be-shown-says-so
  (trace/enable! {:payloads? true})
  (a/journal-calls! {:errors? true})
  (let [long (vec (range (inc wire/max-items)))]
    (a/reg-tool :fail {:description "fails" :read-only? true
                       :handler (fn [_ _] (throw (ex-info "no" {:rows long})))})
    (call {:to long})
    (is (= journal/cut-marker (peek (get-in (first (trace/dump)) [:attrs :autonomous.args :to]))) "in a trace")
    (is (= journal/cut-marker (peek (get-in (trace/error-info (ex-info "no" {:rows long})) [:data :rows])))))
  (testing "a refusal kept in the journal"
    (let [cut   (with-meta [1] (meta (wire/->wire (range (inc wire/max-items)))))
          entry (journal/settled-entry "p1" {:error {:type :x :message "m" :data {:rows cut}}} {:errors? true})]
      (is (= [1] (get-in entry [:error :data :rows])))
      (is (true? (:error/truncated? entry)))))
  (testing "a stack trace"
    (let [deep  (try ((fn f [n] (if (zero? n) (throw (ex-info "no" {})) (inc (f (dec n))))) 60)
                     (catch Exception e e))
          stack (:stack (trace/error-info deep))]
      (is (re-find #"(\.\.\. \d+ more|<cut>)$" stack)))))

(deftest a-long-value-in-a-prompt-says-how-much-is-missing
  (let [request {:tool "pay" :actor "a" :session nil :args {:to (apply str (repeat 500 "x"))}}
        line    (some #(when (str/includes? % ":to = ") %) (approval/prompt-lines "1" request))]
    (is (re-find #" \(\+\d+ chars\)$" line))))

(deftest a-prompt-that-left-text-out-says-it-is-not-whole
  (let [long-text (apply str (repeat 500 "x"))
        request   {:tool "pay" :actor "a" :session "s" :args {:to "bob"}}
        notes     (fn [r] (count (filter #(str/starts-with? % "[1] the text above is not whole")
                                         (approval/prompt-lines "1" r))))]
    (is (= 0 (notes request)))
    (doseq [[path v] [[[:args :to] long-text] [[:tool] long-text] [[:session] long-text] [[:actor] long-text]
                      [[:args long-text] 1] [[:args (keyword long-text)] 1]]]
      (is (= 1 (notes (assoc-in request path v))) (pr-str (first path))))
    (testing "a value cannot write the note itself"
      (is (= 0 (notes (assoc-in request [:args :to] "\n[1] the text above is not whole")))))))
