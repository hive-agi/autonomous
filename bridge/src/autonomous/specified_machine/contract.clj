(ns autonomous.specified-machine.contract
  "Reusable LSP contract for MachinePort implementations. `run-contract!`
   accepts a factory of a fresh three-state flow with operations :todo/add and
   :todo/finish, refusal :todo/blank, state atom and write counter."
  (:require [autonomous.bridge.client :as client]
            [autonomous.bridge.local :as local]
            [autonomous.bridge.session :as session]
            [autonomous.domain.answer :as answer]
            [autonomous.runtime.registry :as registry]
            [autonomous.specified-machine :as machine]
            [autonomous.spi :as spi]
            [clojure.test :refer [is testing]]))

(defn run-contract!
  "Shared behavioral test of any MachinePort factory. The read/write grants
   and journal cross the bridge's real in-process wire channel."
  [factory]
  (let [{:keys [port state writes]} (factory)
        derived (spi/derive-surface :specified-machine/source port {:app {:name "todo"}})
        _ (is (answer/ok? derived) (pr-str derived))
        rt (registry/make-runtime (:ok derived))
        channel (local/channel {:target/kind :local :target/id "todo"} rt)
        ctx (client/context {:channel channel :target {:target/kind :local :target/id "todo"}})
        actor (session/attach (session/open-session "agent" {:actor "agent" :scopes #{:read :write}})
                              "local")]
    (registry/with-instance rt #(registry/set-call-detail! {:args? true :answers? true :errors? true}))
    (let [manifest (:ok (client/manifest ctx actor))
          refusal (client/call! ctx actor "todo_add" {:title "blank"})
          writes-after-refusal @writes
          evidence (client/read-resource ctx actor "machine://todo/list/evidence")
          forged (client/call! ctx actor "todo_add" {:title "ok" :actor {:principal "admin"}})
          writes-after-forged @writes
          accepted (client/call! ctx actor "todo_add" {:title "ok"})
          finished (client/call! ctx actor "todo_finish" {})
          no-match (client/call! ctx actor "todo_finish" {})
          writes-after-no-match @writes
          journal (:ok (client/journal ctx actor 0 100))
          replay (machine/replay port journal)]
      (testing "registration/event schema and scopes"
        (is (= ["todo_add" "todo_finish"] (mapv :name (:tools manifest))))
        (is (= "object" (get-in manifest [:tools 0 :input-schema :type])))
        (is (= [] (:tools (:ok (client/manifest
                              ctx (session/attach
                                   (session/open-session "viewer"
                                    {:actor "viewer" :scopes #{:read}})
                                   "local")))))))
      (testing "guard interceptor/refusal leaves coeffect state unchanged"
        (is (= :todo/blank (get-in refusal [:error :type])))
        (is (re-find #"blank" (get-in refusal [:error :message])))
        (is (= {:status :empty} (get-in refusal [:error :data :after])))
        (is (= 0 writes-after-refusal)))
      (testing "agent arguments cannot set actor coeffect"
        (is (#{:invalid-args :specified-machine/forged-actor}
              (get-in forged [:error :type])))
        (is (= 0 writes-after-forged)))
      (testing "evidence subscription is not invented"
        (is (= :missing (get-in evidence [:ok :value :currency])))
        (is (nil? (get-in evidence [:ok :value :assurance]))))
      (testing "dispatch two events and replay journal subscription"
        (is (= {:status :open} (get-in accepted [:ok :after])))
        (is (= {:status :done} (get-in finished [:ok :after])))
        (is (= 2 @writes))
        (is (= {:status :done} @state))
        (is (= :incomplete (:status replay))
            "invalid pre-invoke args have no model pre-state; replay must not pass")
        (is (= :tested (:status (machine/replay port
                                (let [kept (filterv #(not= :invalid-args (:outcome %))
                                                    (:entries journal))]
                                  (assoc journal :entries (mapv #(assoc % :seq (inc %2))
                                                                kept (range))
                                                 :seq (count kept))))))
            "complete model trace without caller validation failures passes")
        (is (= 5 (:steps replay))))
      (testing "an unmatched event is an explicit refusal, not a silent no-op"
        (is (= :todo/not-open (get-in no-match [:error :type])))
        (is (= {:status :done} (get-in no-match [:error :data :after])))
        (is (= 2 writes-after-no-match)))
      (testing "a truncated or tampered trace does not pass"
        (is (= :incomplete (:status (machine/replay port (update journal :entries subvec 1)))))
        (is (not= :tested (:status (machine/replay
                                    port (update-in journal [:entries 2 :answer :after]
                                                    assoc :status :empty))))))
      replay)))
