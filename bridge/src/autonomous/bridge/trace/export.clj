(ns autonomous.bridge.trace.export
  "The bridge's span exporters: those of hive-ttracking.trace.export, which
   signs what it sends with autonomous's name.

   Shipped providers, each {:exporter/kind ... :exporter/name ...}: :memory,
   :file (OTLP JSON, JSON Lines or EDN under a directory) and :otlp-http (an
   OpenTelemetry collector, so Tempo, Jaeger, Grafana and the rest read the
   run). A new backend is a new method of `make`, the shared multimethod."
  (:require [autonomous.domain.trace :as dt]
            [hive-ttracking.trace.export :as export]))

(def make
  "An ISpanExporter for config {:exporter/kind ...}. Providers add a method."
  export/make)

(def ^:private defaults {:otlp/service "autonomous" :otlp/scope dt/scope})

(defn open
  "Load the provider this library ships for `cfg`'s kind (a third party loads
   its own), then `make` it. A key without a value counts as absent. Answers Ok
   of the exporter, or a refusal :export/unavailable."
  [cfg]
  (export/open (into defaults (remove (comp nil? val)) cfg)))

(def exporter-name export/exporter-name)
(def export-all export/export-all)
