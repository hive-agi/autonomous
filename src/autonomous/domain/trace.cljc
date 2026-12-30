(ns autonomous.domain.trace
  "Telemetry as value objects: spans that say what happened, when, and what
   caused it, across a page, its event loop, its HTTP calls and the servers
   they reach. Pure. Recording them is autonomous.runtime.trace; capturing
   them in a browser is autonomous.trace.browser and autonomous.re-frame.trace.

   The model is the one every hive library shares, hive-ttracking.trace.*:
   the span (span), W3C Trace Context (context), the readers (read) and the
   OTLP encoding (otlp). This namespace names them for autonomous and adds what
   only autonomous knows: its attribute names, the re-frame facts an outline
   shows, and its instrumentation scope.

   Language, beside that of hive-ttracking.trace.span and .read:
   Span       a click, a re-frame event, an HTTP request, an agent's tool
              call, an uncaught error.
   Trace      one root cause (a click, an agent call, a test mark) and
              everything it led to.
   Source     where a span was collected: {:target :runtime}, set by the
              bridge."
  (:require [hive-ttracking.trace.context :as ctx]
            [hive-ttracking.trace.otlp :as otlp]
            [hive-ttracking.trace.read :as read]
            [hive-ttracking.trace.span :as span]))

;; =============================================================================
;; Value objects
;; =============================================================================

(def TraceId ctx/TraceId)
(def SpanId ctx/SpanId)
(def Context ctx/Context)
(def Status span/Status)
(def Kind span/Kind)
(def Span span/Span)

(def semconv
  "Attribute names: the OpenTelemetry semantic conventions where one exists,
   autonomous.*, re-frame.* and ui.* where not. Adapters write these keys;
   readers (findings, outline, OTLP) read them."
  (merge span/semconv
         {:event-id   :re-frame.event.id
          :db-changed :re-frame.db.changed
          :effects    :re-frame.effects
          :dispatched :re-frame.dispatched
          :tool       :autonomous.tool
          :actor      :autonomous.actor
          :element    :ui.element}))

(def kind-of span/kind-of)
(def hex-id ctx/hex-id)

;; =============================================================================
;; W3C Trace Context
;; =============================================================================

(def traceparent ctx/traceparent)

(defn parse-traceparent
  "Context {:trace-id :span-id} named by `traceparent` header value `s`, or nil
   when it is absent, malformed, version ff, or an all-zero id. Case and
   surrounding whitespace are forgiven."
  [s]
  (some-> (ctx/parse-traceparent s) (select-keys [:trace-id :span-id])))

;; =============================================================================
;; Reading spans
;; =============================================================================

(def duration span/duration)
(def chronological span/chronological)
(def span-key span/span-key)
(def dedupe-spans span/dedupe-spans)
(def by-trace read/by-trace)
(def tree read/tree)
(def summary read/summary)
(def summaries read/summaries)
(def timeline read/timeline)
(def default-slow-ms read/default-slow-ms)
(def findings read/findings)
(def metrics read/metrics)

(defn- hints
  "The HTTP facts of span `s`, then what its event changed and dispatched."
  [s]
  (let [{changed :re-frame.db.changed dispatched :re-frame.dispatched} (:attrs s)]
    (cond-> (read/http-hints s)
      changed    (conj (str "db=" (pr-str changed)))
      dispatched (conj (str "dispatched=" (pr-str dispatched))))))

(defn outline
  "The tree of one trace as indented text lines, one per span: offset from
   the trace start, duration, status, type and name, and the most telling
   attributes. What an agent reads first."
  [spans]
  (read/outline spans {:hints hints}))

;; =============================================================================
;; OTLP JSON export
;; =============================================================================

(def scope
  "The instrumentation scope of the spans autonomous records. It prefixes the
   attributes that carry a span's type and actor."
  "autonomous")

(def attr-name otlp/attr-name)
(def nanos otlp/nanos)

(defn ->otlp
  "An OTLP/JSON ExportTraceServiceRequest of `spans`, one resource per source
   app. `service` names the app of a span whose source has none."
  [spans service]
  (otlp/request spans {:service service :scope scope}))
