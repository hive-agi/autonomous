(ns autonomous.acceptance.route
  "Project an OpenAPI document's operations into the ROUTE authority a Planos
   write binding is checked against.

   Two authorities now sit under one binding, and they answer DIFFERENT
   questions. Conflating them is what lets a generated suite assert a route
   that is not served at the operation it names:

     autonomous.acceptance.wire   an OpenAPI-shaped DomainSpec: which domain
                                  OPERATION exists (`:reference.v1/create-group`)
     this namespace               an OpenAPI document: which HTTP route serves
                                  it, over which method, answering which
                                  statuses (`createGroup` = POST
                                  /api/reference/groups, 201 and 403)

   So the identity here is the document's OWN `operationId`, never a name this
   namespace invents, and the method, the path and the statuses are READ from
   the document. The one derived value is `:route/served-path`: the document
   declares paths relative to its `servers` base URL, while the application
   mounts a full template, so the two are only comparable once the server's
   path prefix is composed in.

   Scope, stated so nothing is claimed that was not measured: this namespace
   records the request body's media type and whether the document requires
   one. It does NOT check a body schema against a running handler, and a
   record here is not evidence that the handler agrees with the document.
   Body parity is a separate proof.

   Pure: a root document and the operation entries of
   `autonomous.openapi.derive/operations` (already $ref-resolved) in, route
   records out. `autonomous.domain.answer` out for the gate."
  (:require [autonomous.domain.answer :as answer]
            [clojure.string :as str]))

(def format-tag
  "How the authority was read: an OpenAPI 3 document, as data."
  :openapi/v3.1)

;; -----------------------------------------------------------------------------
;; Reading the document

(defn- status-int
  "HTTP status `s` (a document key, so usually a string) as an int, or nil
   when it is not one — a range key like \"2XX\" is not a status."
  [s]
  (when (and s (re-matches #"\d{3}" (str s)))
    (parse-long (str s))))

(defn- json-media?
  "Spec content keys that designate a JSON schema (application/json or any
   +json, which is what problem+json is)."
  [media]
  (let [m (str/lower-case (str media))]
    (or (= m "application/json") (str/ends-with? m "+json"))))

(defn- media-of
  "First JSON media type `node` declares under \"content\", or nil."
  [node]
  (first (filter json-media? (keys (get node "content")))))

(defn server-base-path
  "The path prefix of the document's first `servers` URL, `\"\"` when the
   document declares no server. \"https://localhost:10000/api/reference\"
   answers \"/api/reference\"."
  [doc]
  (if-let [url (get-in doc ["servers" 0 "url"])]
    (let [path (or (second (re-find #"^[a-zA-Z][a-zA-Z0-9+.\-]*://[^/?#]*(/[^?#]*)?" (str url)))
                   "")]
      (str/replace path #"/+$" ""))
    ""))

(defn served-path
  "The template a request actually lands on: `base` (a server's path prefix)
   composed with the document's own `path`. Slashes are normalised, so a
   document path of \"/groups\" under \"/api/reference\" answers
   \"/api/reference/groups\" — which is what the application mounts."
  [base path]
  (let [p (str/replace (str path) #"/+$" "")]
    (if (str/blank? base) p (str (str/replace base #"/+$" "") p))))

(defn statuses
  "The statuses `op` declares, as a sorted map of int -> {:status/declared?
   true :status/media m}.

   The key being present is the whole claim: the document declares that status
   an outcome of this operation. `:status/media` is the JSON media type the
   response carries, or nil when the document declares none."
  [op]
  (into (sorted-map)
        (keep (fn [[k v]]
                (when-let [i (status-int k)]
                  [i {:status/declared? true :status/media (media-of v)}])))
        (get op "responses")))

(defn- request-body
  "The request body the document declares, without judging its schema: media
   and requiredness. nil when the operation takes no body."
  [op]
  (when-let [body (get op "requestBody")]
    {:body/required? (true? (get body "required"))
     :body/media     (or (media-of body) (first (keys (get body "content"))))}))

;; -----------------------------------------------------------------------------
;; One operation, and the inventory of them

(defn operation-record
  "The route record of one `autonomous.openapi.derive/operations` entry, whose
   `:op` the caller has already resolved. `base` is `server-base-path`.

   Every field is read from the document except `:route/served-path`, which is
   composed from the document's own base path and path."
  [{:keys [operation-id method path op]} base]
  (let [st (statuses op)]
    {:route/format       format-tag
     :route/operation    operation-id
     :route/method       (keyword method)
     :route/path         path
     :route/served-path  (served-path base path)
     :route/statuses     st
     :route/status-codes (vec (keys st))
     :route/request-body (request-body op)
     :route/summary      (get op "summary")
     :route/tags         (vec (get op "tags" []))}))

(defn inventory
  "The route authority of a document: its identity from `info`, the server
   prefix it addresses, and every operation keyed by the `operationId` the
   document itself carries.

   `doc` is the ROOT document; `entries` are `autonomous.openapi.derive/
   operations` entries with `:op` resolved. An operation with no operationId
   is skipped: an unnamed operation is not addressable, so a binding can never
   legitimately name it."
  [doc entries]
  (let [base (server-base-path doc)]
    {:route/format     format-tag
     :route/title      (get-in doc ["info" "title"])
     :route/version    (get-in doc ["info" "version"])
     :route/openapi    (get doc "openapi")
     :route/base-path  base
     :route/operations (into {}
                             (keep (fn [{:keys [operation-id] :as e}]
                                     (when-not (str/blank? (str operation-id))
                                       [operation-id (operation-record e base)])))
                             entries)}))

(defn declared?
  "Does `inv` declare operationId `op`?"
  [inv op]
  (boolean (and inv op (contains? (:route/operations inv) op))))

(defn operation
  "The route record of operationId `op` in `inv`, or nil."
  [inv op]
  (get (:route/operations inv) op))

(defn declared-status?
  "Does route record `rec` declare `status` an outcome?"
  [rec status]
  (contains? (:route/statuses rec) status))

(defn describe
  "One line naming what the authority is, for a refusal message."
  [inv]
  (when inv
    (str (pr-str (:route/title inv)) " v" (:route/version inv)
         " (" (count (:route/operations inv)) " declared operations)")))

(defn format-line
  "The route identity a plan can print, so a route change stays
   distinguishable from a wire change and an authority change."
  [inv]
  (when inv
    {:route/title     (:route/title inv)
     :route/version   (:route/version inv)
     :route/format    (:route/format inv)
     :route/base-path (:route/base-path inv)}))

;; -----------------------------------------------------------------------------
;; The gate, in two stages
;;
;; Membership is a property of the BINDING alone, so it is checked before any
;; route is resolved: an operationId the document does not declare is refused
;; whether or not the app happens to serve something at that path. Whether the
;; route the app serves is the one the document declares needs the resolved
;; route, so it is a second check.

(defn- segments [path]
  (into [] (remove str/blank?) (str/split (str path) #"/")))

(defn- param-segment? [s]
  (boolean (re-matches #"\{[^}/]+\}" s)))

(defn- param-name [s]
  (keyword (subs s 1 (dec (count s)))))

(defn template-path
  "The served template of a route: `:route/template`, else `:route/path`."
  [route]
  (or (:route/template route) (:route/path route)))

(defn match-template
  "The params concrete `path` supplies for `template`, or nil when it does not
   match. A `{name}` segment matches any single non-blank segment."
  [template path]
  (let [ts (segments template)
        ps (segments path)]
    (when (= (count ts) (count ps))
      (reduce (fn [acc [t p]]
                (cond
                  (nil? acc)         (reduced nil)
                  (param-segment? t) (if (str/blank? p) (reduced nil)
                                         (assoc acc (param-name t) p))
                  (= t p)            acc
                  :else              (reduced nil)))
              {} (map vector ts ps)))))

(defn- template-shape
  "A path as a comparable shape: every `{name}` segment becomes `{}`, so two
   documents that name the same placeholder differently still compare equal."
  [path]
  (mapv #(if (param-segment? %) "{}" %) (segments path)))

(defn op-defect
  "Why operationId `op` cannot be discharged by the authority `inv` at all, or
   nil. Needs no resolved route: an unknown operationId is unknown regardless
   of what the app serves."
  [inv op]
  (when inv
    (cond
      (str/blank? (str op))
      {:reason  :no-operation
       :message "the binding names no OpenAPI operationId, so no route authority can discharge it"}

      (not (declared? inv op))
      {:reason  :unknown-operation
       :message (str "the route authority " (describe inv) " declares no operationId "
                     (pr-str op) "; the case would assert a route that is not served")
       :want    op
       :known   (vec (sort (keys (:route/operations inv))))})))

(defn fit-defect
  "Why the route the app resolves (method `method`, concrete `path`, served by
   `route`) is not the one `inv` declares for operationId `op`, or nil.

   `expect-status`, when given, must be a status the document declares for that
   operation. `route` (optional) is the app-side descriptor, so a template that
   drifted from the document is named rather than silently accepted."
  [inv op {:keys [method path expect-status route]}]
  (when (and inv (declared? inv op))
    (let [rec (operation inv op)]
      (cond
        (not= (:route/method rec) method)
        {:reason  :method-mismatch
         :message (str "operationId " (pr-str op) " is served over "
                       (str/upper-case (name (:route/method rec))) ", not "
                       (str/upper-case (name (or method :nil))))
         :want    (:route/method rec) :got method :operation (:route/operation rec)}

        (and path (not (match-template (:route/served-path rec) path)))
        {:reason  :path-mismatch
         :message (str "operationId " (pr-str op) " is served at "
                       (pr-str (:route/served-path rec)) ", not " (pr-str path))
         :want    (:route/served-path rec) :got path}

        (and route (not= (template-shape (template-path route))
                         (template-shape (:route/served-path rec))))
        {:reason  :template-drift
         :message (str "the app serves " (pr-str (template-path route))
                       ", but operationId " (pr-str op) " is served at "
                       (pr-str (:route/served-path rec)))
         :want    (:route/served-path rec) :got (template-path route)
         :handler (:route/handler route)}

        (and expect-status (not (declared-status? rec expect-status)))
        {:reason  :status-undeclared
         :message (str "operationId " (pr-str op) " does not declare status "
                       expect-status "; it declares " (pr-str (:route/status-codes rec)))
         :want    (:route/status-codes rec) :got expect-status}

        :else nil))))

(def ^:private refusal-types
  "The refusal type each route defect becomes. Kept distinct from the wire's
   `:wire-operation-undeclared` because the repairs differ: an absent
   operationId is a route-document gap, a method or path mismatch is a binding
   written against the wrong endpoint, an undeclared status is an expectation
   the document never promised, and a drifted template is the app mounting
   somewhere the document does not say."
  {:no-operation      :unsupplied-route-operation
   :unknown-operation :openapi/unknown-operation
   :method-mismatch   :wire-route-method-mismatch
   :path-mismatch     :wire-route-path-mismatch
   :template-drift    :wire-route-template-drift
   :status-undeclared :wire-status-undeclared})

(defn refuse
  "The Answer refusal a `defect` becomes, or nil when there is no defect."
  [d]
  (when d
    (answer/refusal (get refusal-types (:reason d) :wire-route-mismatch)
                    (:message d)
                    (dissoc d :message))))
