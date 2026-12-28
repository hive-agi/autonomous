(ns autonomous.ws-link-test
  "The connection loop of autonomous.ws over sockets the test plays the
   bridge on: when it dials again, that stop! is the last word, and what it
   sends in place of an answer no frame can hold. No network. Real sockets
   are autonomous.bridge.ws-test."
  (:require [autonomous.bridge.ws.codec :as codec]
            [autonomous.runtime.registry :as registry]
            [autonomous.ws :as rt]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- wait-until [ms f]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) deadline) (Thread/sleep 5) (recur))))))

(defn- fake-dial
  "A stand-in for the platform's dial that keeps every socket it makes in
   atom `sockets`: {:on (the handlers) :sent :closed?}."
  [sockets]
  (fn [_url handlers]
    (let [sent (atom []) closed? (atom false)]
      (swap! sockets conj {:on handlers :sent sent :closed? closed?})
      {:send! #(swap! sent conj %) :close! #(reset! closed? true)})))

(defn- with-link
  "(f conn sockets seen) for a connection over fake sockets. `seen` holds
   [status info] of each report; `on-status` (fn [conn-promise status nth])
   hears them too, `nth` counting the reports of that status from 1."
  [on-status f]
  (let [sockets (atom []) seen (atom []) conn (promise)]
    (with-redefs [rt/dial (fake-dial sockets)]
      (deliver conn (rt/connect! {:url "ws://b/" :token "t" :backoff {:base-ms 2 :max-ms 2}
                                  :on-status (fn [status info]
                                               (swap! seen conj [status info])
                                               (on-status conn status (count (filter #{status} (map first @seen)))))}))
      (try (f @conn sockets seen)
           (finally (rt/disconnect! @conn) (Thread/sleep 20))))))

(defn- ignore [_conn _status _nth])

;; What the bridge does on a socket.
(defn- opens [{:keys [on]}] ((:on-open on) (fn [_text])))
(defn- hears [{:keys [on]} frame] ((:on-text on) (pr-str frame)))
(defn- welcomes [socket] (hears socket {:ws/type :welcome :target "app"}))
(defn- refuses [type] (fn [socket] (hears socket {:ws/type :refused :error {:type type :message "not a frame"}})))
(defn- closes [{:keys [on closed?]}] (reset! closed? true) ((:on-close on) 1006 "gone"))

(deftest a-refusal-is-enough-to-dial-again
  (with-link ignore
    (fn [_conn sockets seen]
      (let [[socket] @sockets]
        ((refuses :ws/bad-frame) socket)
        (is (wait-until 2000 #(= 2 (count @sockets))) "no close has to follow")
        (is (= [:reconnecting "not a frame"] (let [[status info] (second @seen)] [status (:reason info)])))
        (is (wait-until 2000 #(deref (:closed? socket))) "the refused socket is closed")
        (closes socket)
        (Thread/sleep 30)
        (is (= 2 (count @sockets)) "a close that follows counts for nothing")))))

(deftest a-refusal-dialing-again-would-only-repeat-ends-the-connection
  (doseq [type [:auth/unauthorized :ws/unknown-target :ws/unsupported-protocol :ws/replaced]]
    (with-link ignore
      (fn [conn sockets _seen]
        ((refuses type) (first @sockets))
        (Thread/sleep 30)
        (is (= [:refused 1] [((:status conn)) (count @sockets)]) (str type))
        (is (wait-until 2000 #(deref (:closed? (first @sockets)))) "its socket is closed")))))

(deftest stop-is-the-last-word-whichever-status-it-is-called-from
  (doseq [[status nth-time what play dials]
          [[:connecting 2 "closes" closes 1]
           [:hello 1 "opens" opens 1]
           [:open 1 "welcomes" welcomes 1]
           [:reconnecting 1 "closes" closes 1]
           [:reconnecting 1 "refuses" (refuses :ws/bad-frame) 1]
           [:refused 1 "ends it" (refuses :auth/unauthorized) 1]]]
    (testing (str status " " nth-time ", the bridge " what)
      (with-link (fn [conn s n] (when (= [status nth-time] [s n]) (rt/disconnect! @conn)))
        (fn [conn sockets seen]
          (play (first @sockets))
          (is (wait-until 2000 #(some #{:stopped} (map first @seen))))
          (Thread/sleep 30)
          (is (= dials (count @sockets)) "it does not dial again")
          (is (wait-until 2000 #(every? (comp deref :closed?) @sockets)) "no socket is left open")
          (opens (first @sockets))
          (welcomes (first @sockets))
          (rt/disconnect! conn)
          (is (= [:stopped 1] [(first (last @seen)) (count (filter #{:stopped} (map first @seen)))])
              "nothing is said after it"))))))

(deftest a-socket-that-opens-after-stop-says-nothing
  (with-link ignore
    (fn [conn sockets _seen]
      (let [said (atom [])]
        (rt/disconnect! conn)
        ((:on-open (:on (first @sockets))) #(swap! said conj %))
        (is (= [] @said) "the token stays here")
        (is (= :stopped ((:status conn))))))))

(deftest an-answer-longer-than-a-frame-is-refused-before-it-is-sent
  (registry/add-tool! :link/big {:description "Answer n characters" :read-only? true
                                 :input       [:map [:n :int]]
                                 :handler     (fn [{:keys [n]} _] (str/join (repeat n "€")))})
  (try
    (with-link ignore
      (fn [_conn sockets _seen]
        (let [said   (atom [])
              socket (first @sockets)
              ask    (fn [id n]
                       (hears socket {:ws/type :request :id id
                                      :request (pr-str {:op :call :tool "link_big" :args {:n n} :scopes [:read]})})
                       (wait-until 10000 #(some (fn [text] (let [f (codec/read-frame text)]
                                                             (when (= id (get-in f [:ok :id])) (:ok f))))
                                                @said)))
              answer (fn [frame] (codec/-answer codec/edn :call (:answer frame)))]
          ((:on-open (:on socket)) #(swap! said conj %))
          (is (= {:ok "€€€"} (answer (ask 1 3))))
          (let [{:keys [error]} (answer (ask 2 (quot codec/max-frame-bytes 3)))]
            (is (= :tool-threw (:type error)) "the bridge can read the frame, and says so to this caller alone")
            (is (str/includes? (str (:message error)) "a frame may hold"))))))
    (finally (registry/remove-tool! :link/big))))
