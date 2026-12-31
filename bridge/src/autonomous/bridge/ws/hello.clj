(ns autonomous.bridge.ws.hello
  "Who may join: the first frame of a runtime judged against its token. The
   token must grant scope :runtime itself, and the runtime joins the target
   the token's actor names, so a token for one app cannot serve another.
   Pure."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.manifest :as manifest]))

(def runtime-scope
  "The scope a token needs to register a runtime."
  :runtime)

(def ^:private id-chars
  (set "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-"))

(defn valid-runtime-id?
  "L0 Promote: true for 1 to 64 characters of [A-Za-z0-9._-]."
  [s]
  (and (string? s) (<= 1 (count s) 64) (every? id-chars s)))

(defn- label-of
  "L0 Promote: the label `frame` proposes, at most 120 characters of it."
  [frame]
  (let [l (str (or (:runtime/label frame) "websocket runtime"))]
    (subs l 0 (min 120 (count l)))))

(def ^:private unauthorized
  (answer/refusal :auth/unauthorized "this token does not grant the runtime scope"))

(defn- authenticated
  "L1 Promote: authenticate result `a` as an Answer: its refusal alone when
   it carries :error (even beside :ok), else `a` when Ok, else the
   :auth/unauthorized refusal."
  [a]
  (cond (answer/refused? a) {:error (:error a)}
        (answer/ok? a)      a
        :else               unauthorized))

(defn- runtime-grant
  "L1 Promote: Ok of grant `g` when its scopes include :runtime itself, else
   an :auth/unauthorized refusal; :admin alone does not qualify."
  [g]
  (if (contains? (set (:scopes g)) runtime-scope) (answer/ok g) unauthorized))

(defn- runtime-of
  "L1 Promote: the directory row {:runtime/id :runtime/kind :runtime/label}
   `frame` proposes; an invalid or absent id takes (fresh-id)."
  [frame fresh-id]
  (let [{:runtime/keys [id kind]} frame]
    {:runtime/id    (if (valid-runtime-id? id) id (fresh-id))
     :runtime/kind  (if (keyword? kind) kind :unknown)
     :runtime/label (label-of frame)}))

(defn- hello-frame
  "L1 Promote: Ok of `frame` when it says :hello, else a :ws/bad-frame
   refusal."
  [frame]
  (if (= :hello (:ws/type frame))
    (answer/ok frame)
    (answer/refusal :ws/bad-frame "the first frame must be hello")))

(defn- spoken-protocol
  "L1 Promote: Ok of the protocol version `frame` speaks (none named: the
   first), or a :ws/unsupported-protocol refusal naming the one this bridge
   speaks."
  [frame]
  (let [v (or (:protocol frame) manifest/protocol-version)]
    (if (and (number? v) (== manifest/protocol-version v))
      (answer/ok v)
      (answer/refusal :ws/unsupported-protocol
                      (str "this bridge speaks protocol " manifest/protocol-version)
                      {:supported [manifest/protocol-version]}))))

(defn hello-grant
  "L2 Promote: Ok {:target :runtime {:runtime/id :runtime/kind
   :runtime/label}} for `frame`, the first frame a runtime sends, checked by
   `authenticate` (fn [token] Answer of a grant {:actor :scopes}); else a
   refusal. `fresh-id` (fn [] id) names a runtime that proposes no valid id."
  [authenticate frame fresh-id]
  (answer/let-answer [f (hello-frame frame)
                      _ (spoken-protocol f)
                      g (authenticated (authenticate (:token f)))
                      g (runtime-grant g)]
    (answer/ok {:target (:actor g) :runtime (runtime-of f fresh-id)})))

(defn close-kind
  "L0 Promote: the kind of close (autonomous.bridge.ws.hub/close-codes) that
   refusal `error` of a hello calls for."
  [error]
  (get {:auth/unauthorized       :unauthorized
        :ws/unsupported-protocol :unsupported-protocol}
       (:type error) :bad-frame))
