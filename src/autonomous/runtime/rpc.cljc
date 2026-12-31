(ns autonomous.runtime.rpc
  "Boundary stratum of the runtime: the one entry every bridge speaks.

   A Request (autonomous.domain.schema/Request) comes in as data or EDN text,
   is validated, dispatched on :op through `handle` (open: an adapter may add
   an op) and answered with an Answer. `rpc` never throws."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.decision :as decision]
            [autonomous.domain.journal :as journal]
            [autonomous.domain.manifest :as manifest]
            [autonomous.domain.message :as message]
            [autonomous.domain.pending :as pending]
            [autonomous.domain.schema :as s]
            [autonomous.domain.scope :as scope]
            [autonomous.domain.wire :as wire]
            [autonomous.runtime.invoke :as invoke]
            [autonomous.runtime.registry :as registry]
            [autonomous.runtime.trace :as trace]
            [malli.core :as m]
            [malli.error :as me]))

(defmulti handle
  "Answer request `req` (already validated) for `grant`. Dispatches on :op."
  (fn [req _grant] (:op req)))

(defn- requires [grant required f]
  (if (scope/allowed? required (:scopes grant))
    (f)
    (answer/refusal :forbidden (str "requires scopes " (scope/names required)))))

(defmethod handle :ping [_ _]
  (answer/ok {:pong true
              :protocol manifest/protocol-version
              :version (:version (registry/snapshot))}))

(defmethod handle :manifest [_ grant]
  (answer/ok (manifest/project (registry/snapshot) grant)))

(defmethod handle :call [req grant]
  (invoke/call! (:tool req) (or (:args req) {}) grant (:caller req)))

(defmethod handle :read [req grant]
  (invoke/read! (:uri req) grant))

(defmethod handle :poll [req grant]
  (registry/take-settled! (:id req) (pending/owner-of grant)))

(defmethod handle :journal [req grant]
  (requires grant #{:read}
            #(let [snap (registry/snapshot)]
               (answer/ok (assoc (journal/since (:journal snap) (:since req) (:limit req))
                                 :epoch (:epoch snap))))))

(defmethod handle :lease [req grant]
  (requires grant #{:write}
            #(let [a (registry/acquire-lease! (:actor grant) (:ttl-ms req))]
               (registry/record! {:kind :autonomous/lease :actor (:actor grant)
                                  :outcome (answer/outcome a)})
               a)))

(defmethod handle :release [_ grant]
  (registry/record! {:kind :autonomous/release :actor (:actor grant)})
  (registry/release-lease! (:actor grant)))

(defmethod handle :trace [req grant]
  (requires grant #{:read}
            #(let [snap (registry/snapshot)]
               (answer/ok (assoc (journal/since (:trace snap) (:since req) (or (:limit req) 1000))
                                 :epoch (:epoch snap)
                                 :enabled? (boolean (get-in snap [:trace-opts :enabled?])))))))

(defmethod handle :trace-mark [req grant]
  (requires grant #{:read}
            #(answer/ok {:trace-id (trace/mark! (:label req) {:actor (:actor grant)
                                                               :attrs (some-> (:attrs req) journal/shown)})
                         :recorded? (trace/enabled?)})))

(defmethod handle :trace-config [req grant]
  (requires grant #{:admin}
            #(answer/ok (registry/configure-trace! (select-keys req [:enabled? :payloads? :cap])))))

(defmethod handle :default [req _]
  (answer/refusal :unknown-op (str "unknown op " (pr-str (:op req)))))

(def ^:private request-explainer (m/explainer s/Request))

(defn rpc
  "Answer one Request map. Never throws."
  [req]
  (try
    (if-let [e (and (contains? (methods handle) (:op req)) (request-explainer req))]
      (answer/refusal :bad-request "request does not match its op's schema" (me/humanize e))
      (handle req (decision/grant-of req)))
    (catch #?(:clj Throwable :cljs :default) e
      (answer/from-exception e))))

(defn rpc-json
  "`rpc` over the protocol's JSON form: a Request as JSON data (string
   keys), its Answer as JSON data. The platform's own JSON codec turns
   either into text. Never throws."
  [json]
  (message/write
   (let [req (message/read-request json)]
     (if (map? req)
       (rpc req)
       (answer/refusal :bad-request "a request is a JSON object")))))

(def ^:private unreadable
  (str "the request is not EDN that can be read, or it nests more than " wire/max-depth " deep"))

(defn- read-text
  "L1 Collect: Ok of the EDN value in text `s`, or a :bad-request refusal in
   words: a reader that ran out of stack has none of its own."
  [s]
  (try
    (let [x (wire/read-edn s)]
      (if (wire/nested-within? wire/max-depth x) (answer/ok x) (answer/refusal :bad-request unreadable)))
    (catch #?(:clj Throwable :cljs :default) e
      (answer/refusal :bad-request (or (ex-message e) unreadable)))))

(defn ^:export rpc-str
  "`rpc` over text: read an EDN Request, answer printed EDN. A bridge
   evaluates this through a REPL, so neither side depends on how that REPL
   prints values."
  [s]
  (wire/print-edn (answer/bind (read-text s) rpc)))
