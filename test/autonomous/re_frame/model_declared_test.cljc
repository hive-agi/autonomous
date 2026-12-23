(ns autonomous.re-frame.model-declared-test
  "The pure half of declaring a tool at registration (:autonomous/tool
   registration metadata), on the JVM with no re-frame loaded."
  (:require [autonomous.re-frame.model :as model]
            [clojure.test :refer [deftest is testing]]))

(deftest event-args-give-a-positional-event
  (is (= [:todo/add "milk"] (model/positional-event :todo/add [:text] {:text "milk"})))
  (is (= [:todo/move 3 nil] (model/positional-event :todo/move [:id :to] {:id 3}))
      "a missing key gives nil in its place")
  (is (= [:todo/clear] (model/positional-event :todo/clear [] {:ignored 1}))))

(deftest how-args-become-the-event
  (let [own (fn [_] [:own])]
    (is (identical? own (model/args->event-fn :e {:args->event own})))
    (is (= [:e "x"] ((model/args->event-fn :e {:event-args [:t]}) {:t "x"})))
    (is (= [:e {:a 1}] ((model/args->event-fn :e {}) {:a 1})) "default-event otherwise")))

(deftest event-args-are-checked-with-the-other-options
  (is (nil? (model/event-spec-problem {:event-args [:text]})))
  (is (re-find #"vector of arg keys" (model/event-spec-problem {:event-args :text})))
  (is (re-find #"vector of arg keys" (model/event-spec-problem {:event-args ["text"]})))
  (is (re-find #"cannot be combined"
               (model/event-spec-problem {:event-args [:text] :args->event identity}))))

(deftest a-declaration-is-protocol-neutral
  (is (nil? (model/declaration-problem {:description "Add" :input [:map] :destructive? true})))
  (is (re-find #"is a map" (model/declaration-problem [:not-a-map])))
  (doseq [k [:inputSchema :outputSchema :annotations]]
    (is (re-find #"protocol-neutral" (model/declaration-problem {:description "d" k {}}))
        (str k " is an MCP key and stays in the projection")))
  (is (re-find #"booleans" (model/declaration-problem {:description "d" :destructive? "yes"}))))

(deftest a-declaration-becomes-a-tool-spec
  (testing "the neutral hints become ToolSpec :annotations; everything else is kept"
    (is (= {:ok {:description "Delete" :input [:map [:id :int]] :event-args [:id]
                 :annotations {:destructiveHint true :idempotentHint false}}}
           (model/declaration->spec {:kind :event :id :todo/remove
                                     :spec {:description "Delete" :input [:map [:id :int]]
                                            :event-args [:id]
                                            :destructive? true :idempotent? false}}))))
  (testing "a spec without hints is answered unchanged"
    (is (= {:ok {:description "Stats" :settle true}}
           (model/declaration->spec {:kind :sub :id :s :spec {:description "Stats" :settle true}}))))
  (testing "a refusal names the tool and the kind it was declared on"
    (let [r (model/declaration->spec {:kind :event :id :todo/add :spec {:description "d" :inputSchema {}}})]
      (is (= :invalid-tool (get-in r [:error :type])))
      (is (= {:tool ":todo/add" :declared :event} (get-in r [:error :data]))))))

(deftest explicit-tools-are-declarations-too
  (is (= [{:kind :event :id :todo/add :spec {:description "Add"}}
          {:kind :sub :id :todos/all :spec {:description "All"}}]
         (model/explicit-declarations {:events {:todo/add {:description "Add"}}
                                       :subs   {:todos/all {:description "All"}}})))
  (is (= [] (model/explicit-declarations nil) (model/explicit-declarations {:events nil}))))

(deftest declarations-merge-to-one-per-handler
  (let [d (fn [kind id spec] {:kind kind :id id :spec spec})]
    (is (= #{(d :event :a {:description "explicit"}) (d :sub :a {:description "the sub"})}
           (set (model/merge-declarations [(d :event :a {:description "declared"}) (d :sub :a {:description "the sub"})]
                                          [(d :event :a {:description "explicit"})] nil)))
        "an explicit declaration replaces the one at the registration; an event and a sub may share an id")
    (testing "one frame named once"
      (is (= #{(d :event :a {:frame :app/main}) (d :event :b {:frame :app/other})}
             (set (model/merge-declarations [(d :event :a {})] [(d :event :b {:frame :app/other})] :app/main)))
          "a spec that names its frame keeps it"))
    (is (= [(d :event :a "not a map")] (model/merge-declarations [(d :event :a "not a map")] [] :app/main))
        "a malformed spec is left for declaration->spec to refuse")))

(deftest registration-metadata-is-split-from-the-handler
  (is (= [{:doc "d"} '[(fn [db _] db)]] (model/split-metadata '[{:doc "d"} (fn [db _] db)])))
  (is (= [{:autonomous/tool {}} '[[trim-v] h]] (model/split-metadata '[{:autonomous/tool {}} [trim-v] h])))
  (is (= [nil '[h]] (model/split-metadata '[h])) "no metadata")
  (is (= [nil '[{:a 1}]] (model/split-metadata '[{:a 1}])) "a lone map is the handler, not metadata")
  (is (= [nil '[{:before f} h]] (model/split-metadata '[{:before f} h]))
      "a literal interceptor map is not metadata")
  (is (= [nil '[:<- [:a] f]] (model/split-metadata '[:<- [:a] f]))))
