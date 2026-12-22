(ns proved-todo.boundary-test
  "Tool `:input` validation at the autonomous boundary: every mutating tool
   takes exactly its own arm of the proto's `TodoCommand`, closed, and a call
   that does not conform is refused as `:invalid-args` before the handler, the
   machine or the journal sees it."
  (:require [autonomous.core :as a]
            [autonomous.domain.naming :as naming]
            [autonomous.runtime.registry :as registry]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [proved-todo.backend :as backend]))

;; SPDX-License-Identifier: LicenseRef-Proprietary

(defn- fresh-runtime []
  (let [rt (registry/make-runtime)]
    (registry/with-instance rt #(backend/start!))
    rt))

(defn- call [rt id args]
  (registry/with-instance rt
    #(a/rpc {:op :call :tool (naming/tool-name id) :args args :actor "test"
             :scopes [:read :write]})))

(defn- live [rt]
  (get-in (call rt :todos/state {}) [:ok :reply :ok :state :live]))

(defn- transitions [rt]
  (filter #(= :proved-todo/transition (:kind %)) (get-in @rt [:journal :entries])))

(deftest the-input-schemas-are-the-proto-arms
  (testing "each schema is closed and names one arm, its payload from the contract"
    (is (= [:map {:closed true}
            [:command [:map {:closed true}
                       [:add [:map {:closed true} [:slot [:int {:min 1}]]
                              [:text [:string {:min 1}]]]]]]]
           (backend/command-input :add)))
    (doseq [arm [:complete :reopen :remove]]
      (is (= [:map {:closed true}
              [:command [:map {:closed true}
                         [arm [:map {:closed true} [:slot [:int {:min 1}]]]]]]]
             (backend/command-input arm))
          (name arm))
      (is (m/validate (backend/command-input arm) {:command {arm {:slot 2}}})))))

(deftest every-tool-validates-its-input-at-the-boundary
  (let [rt (fresh-runtime)
        refused-type (fn [id args] (get-in (call rt id args) [:error :type]))]
    (testing "each mutating tool takes exactly its own arm of TodoCommand"
      (doseq [[id args] [[:todos/add {:command {}}]
                         [:todos/add {:command {:complete {:slot 1}}}]
                         [:todos/add {:command {:add {:slot 1 :text "a"} :remove {:slot 1}}}]
                         [:todos/complete {:command {:add {:slot 1 :text "a"}}}]
                         [:todos/remove {:command {:reopen {:slot 1}}}]]]
        (is (= :invalid-args (refused-type id args)) (pr-str [id args]))))
    (testing "payloads are the proto's messages, closed, with the declared bounds"
      (doseq [[id args] [[:todos/add {:command {:add {:slot 1}}}]
                         [:todos/add {:command {:add {:slot 1 :text ""}}}]
                         [:todos/add {:command {:add {:slot "one" :text "a"}}}]
                         [:todos/add {:command {:add {:slot 1.5 :text "a"}}}]
                         [:todos/complete {:command {:complete {:slot 0}}}]
                         [:todos/reopen {:command {:reopen {:slot 1 :extra true}}}]
                         [:todos/remove {:command {:remove {}}}]
                         [:todos/state {:command {:add {:slot 1 :text "a"}}}]
                         [:todos/add {:command {:add {:slot 1 :text "a"}} :also 1}]]]
        (is (= :invalid-args (refused-type id args)) (pr-str [id args]))))
    (testing "the schema takes an int; the runtime's JSON decoder coerces a numeric string first"
      (is (m/validate (backend/command-input :complete)
                      {:command {:complete {:slot 2}}}))
      (is (not (m/validate (backend/command-input :complete)
                           {:command {:complete {:slot "2"}}}))))
    (testing "a refused call never reaches the machine or the journal"
      (is (= 0 (live rt)))
      (is (empty? (transitions rt))))
    (testing "a valid call passes the same schema and steps the machine"
      (is (contains? (get-in (call rt :todos/add {:command {:add {:slot 1 :text "a"}}})
                             [:ok :reply])
                     :ok))
      (is (= 1 (live rt)))
      (is (= 1 (count (transitions rt)))))))
