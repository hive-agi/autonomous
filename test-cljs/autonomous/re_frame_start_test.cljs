(ns autonomous.re-frame-start-test
  "autonomous.re-frame/start!: one call turns a plain re-frame app, whose
   registrations know nothing of agents, into one a bridge can operate."
  (:require [autonomous.core :as a]
            [autonomous.re-frame :as arf]
            [autonomous.re-frame.core :as mirror :include-macros true]
            [autonomous.ws :as ws]
            [cljs.test :refer [deftest is testing use-fixtures]]
            [re-frame.core :as rf]
            [re-frame.tooling :as tooling]))

(def ^:private kept-handlers (atom nil))

(defn- fresh! []
  (a/reset-registry!)
  (reset! kept-handlers @tooling/kind->id->handler)
  ;; Another test's app may have declared tools or left its observer; start
  ;; from none of either.
  (rf/clear-global-interceptor :autonomous.re-frame/journal)
  (swap! tooling/kind->id->handler dissoc :event :sub)
  (rf/reg-event-db :shop/init (fn [_ _] {:cart [] :secret "s3cret" :card "4111"}))
  (rf/reg-event-db :shop/add (fn [db [_ sku]] (update db :cart conj sku)))
  (rf/reg-sub :shop/cart (fn [db _] (:cart db)))
  (rf/dispatch-sync [:shop/init]))

(defn- restore! []
  (ws/keep-connected! nil)
  (rf/clear-global-interceptor :autonomous.re-frame/journal)
  (reset! tooling/kind->id->handler @kept-handlers))

(use-fixtures :each {:before fresh! :after restore!})

(def agent {:actor "agent-1" :scopes [:read :write]})

(defn- rpc [req] (a/rpc (merge agent req)))

(defn- manifest [] (:ok (rpc {:op :manifest})))

(def shop
  {:app   {:name "shop" :description "A shop. Fill the cart with shop_add."}
   :tools {:events {:shop/add {:description "Put an item in the cart"
                               :input [:map [:sku :string]]
                               :event-args [:sku]
                               :result-sub [:shop/cart]}}
           :subs   {:shop/cart {:description "The cart"}}}
   :db    {:paths [[:cart] [:card]] :redact [[:card]]}})

(defn- refusal
  "What start! throws for `opts`: [type message], and the tools left behind."
  [opts]
  (try (arf/start! opts)
       nil
       (catch :default e [(:autonomous/error (ex-data e)) (ex-message e)])))

(deftest one-call-is-the-whole-integration
  (is (= {:tools ["shop_add" "shop_cart"] :bridge nil} (arf/start! shop)))
  (is (= "shop" (get-in (manifest) [:app :name])))
  (is (= {:ok ["tea"]} (rpc {:op :call :tool "shop_add" :args {:sku "tea"}})))
  (is (= {:ok ["tea"]} (rpc {:op :call :tool "shop_cart" :args {}})))
  (testing "app-db shows what was asked for, redacted, and nothing else"
    (let [answer (pr-str (rpc {:op :read :uri "re-frame://app-db"}))]
      (is (re-find #"tea" answer))
      (is (re-find #"<redacted>" answer))
      (is (not (re-find #"s3cret|4111" answer)))))
  (testing "the human's events reach the journal, without their arguments"
    (rf/dispatch-sync [:shop/add "coffee"])
    (let [human (filter #(= :app (:origin %)) (:entries (:ok (rpc {:op :journal}))))]
      (is (= [:shop/add] (map :event-id human)))
      (is (not (re-find #"coffee" (pr-str human)))))))

(deftest calling-again-replaces-and-doubles-nothing
  (arf/start! shop)
  (arf/start! (assoc-in shop [:tools :subs :shop/cart :description] "The cart, reloaded"))
  (is (= ["shop_add" "shop_cart"] (sort (map :name (:tools (manifest))))))
  (is (= "The cart, reloaded"
         (:description (first (filter #(= "shop_cart" (:name %)) (:tools (manifest)))))))
  (let [before (count (:entries (:ok (rpc {:op :journal}))))]
    (rf/dispatch-sync [:shop/add "coffee"])
    (is (= (inc before) (count (:entries (:ok (rpc {:op :journal})))))
        "one observer, one entry")))

(deftest tools-declared-at-registration-join-the-explicit-ones
  (mirror/reg-event-db :shop/clear {:autonomous/tool {:description "Empty the cart"}}
                       (fn [db _] (assoc db :cart [])))
  (mirror/reg-sub :shop/cart {:autonomous/tool {:description "Declared here"}} (fn [db _] (:cart db)))
  (is (= ["shop_add" "shop_cart" "shop_clear"] (:tools (arf/start! shop))))
  (is (= "The cart" (:description (first (filter #(= "shop_cart" (:name %)) (:tools (manifest))))))
      "the explicit declaration wins"))

(deftest a-mistake-is-refused-with-nothing-installed
  (doseq [[why opts type message]
          [["no app" (dissoc shop :app) :invalid-options #":app"]
           ["a misspelled redaction" (assoc shop :db {:paths [[:cart]] :redcat [[:card]]}) :invalid-options #"redact"]
           ["an unknown option" (assoc shop :brigde {}) :invalid-options #"brigde"]
           ["a bridge without a token" (assoc shop :bridge {:url "ws://127.0.0.1:1"}) :invalid-options #"token"]
           ["an event nobody handles" (assoc-in shop [:tools :events :shop/ad] {:description "Typo"})
            :unregistered-handler #":shop/ad"]
           ["a tool without a description" (assoc-in shop [:tools :subs :shop/cart] {}) :invalid-tool #"."]
           ["a frame, which re-frame 1 has not" (assoc shop :frame :app/main) :re-frame/no-frames #"re-frame2"]]]
    (testing why
      (let [[t m] (refusal opts)]
        (is (= type t))
        (is (re-find message (str m))))
      (is (empty? (:tools (manifest))))
      (is (not= "shop" (get-in (manifest) [:app :name])))))
  (testing "a refused bridge option never shows the token"
    (is (not (re-find #"aut_secret" (pr-str (refusal (assoc shop :bridge {:url 1 :token "aut_secret"}))))))))

(deftest observation-can-be-turned-off
  (arf/start! (assoc shop :observe false))
  (rf/dispatch-sync [:shop/add "coffee"])
  (is (empty? (:entries (:ok (rpc {:op :journal}))))))

(deftest the-bridge-connection-survives-a-reload
  (let [dialed (atom [])
        socket (fn [url] (this-as this (swap! dialed conj url) (set! (.-close this) (fn [& _])) this))
        opts   (assoc shop :bridge {:url "ws://127.0.0.1:1/autonomous/ws" :token "aut_x" :websocket socket})
        first-handle (:bridge (arf/start! opts))]
    (is (= ["ws://127.0.0.1:1/autonomous/ws"] @dialed))
    (is (= :connecting ((:status first-handle))))
    (is (identical? first-handle (:bridge (arf/start! (assoc-in opts [:bridge :on-status] (fn [_ _])))))
        "same bridge, same connection: agents stay attached")
    (is (= 1 (count @dialed)))
    (testing "another bridge replaces it"
      (let [second-handle (:bridge (arf/start! (assoc-in opts [:bridge :url] "ws://127.0.0.1:2/autonomous/ws")))]
        (is (= :stopped ((:status first-handle))))
        (is (= 2 (count @dialed)))
        (testing "and leaving :bridge out hangs up"
          (is (nil? (:bridge (arf/start! shop))))
          (is (= :stopped ((:status second-handle)))))))))
