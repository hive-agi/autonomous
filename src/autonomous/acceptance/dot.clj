(ns autonomous.acceptance.dot
  "Pure, deterministic presentation of a canonical acceptance graph as Graphviz DOT.

   This namespace consumes only :graph/nodes and :graph/edges. It neither
   compiles workflows nor invokes Graphviz."
  (:require [clojure.string :as str]))

(def ^:private styles
  {:workflow {:label "Workflow" :color "#173454" :fontcolor "#173454" :fillcolor "#eaf2ff"}
   :case {:label "Acceptance case" :color "#374f6b" :fontcolor "#374f6b" :fillcolor "#eef5ff"}
   :step {:label "" :color "#335c70" :fontcolor "#335c70" :fillcolor "#ecf8fc"}
   :operation {:label "" :color "#335849" :fontcolor "#335849" :fillcolor "#eaf7ee"}
   :check {:label "" :color "#674319" :fontcolor "#674319" :fillcolor "#fff4dc"}})

(defn- literal [x]
  (cond
    (keyword? x) (if-let [n (namespace x)] (str n "/" (name x)) (name x))
    (symbol? x) (str x)
    (nil? x) "nil"
    :else (str x)))

(defn- quote-dot [s]
  (str "\"" (-> (str s)
                  (str/replace "\\" "\\\\")
                  (str/replace "\"" "\\\"")
                  (str/replace "\n" "\\n")
                  (str/replace "\r" "\\r")
                  (str/replace "\t" "\\t")) "\""))

(defn- check-label [node]
  (let [expect (:check/expect node)
        expectation (when (map? expect)
                      (or (:expect/status expect)
                          (:expect/refusal expect)
                          (:expect/value expect)))]
    (str (literal (:check/obligation node))
         (when (some? expectation)
           (str "\nExpected HTTP " (literal expectation))))))

(defn- operation-label [node]
  (let [route (:op/route node)
        method (:route/method route)
        template (or (:route/template route) (:route/path route))]
    (str (when method
           (str (str/upper-case (literal method)) " " (literal template) "\n"))
         (literal (or (get-in node [:op/contract :contract/operation])
                      (:node/source-id node))))))

(defn- label [node]
  (case (:node/type node)
    :workflow (str "Workflow · " (literal (:node/source-id node))
                   (when-let [version (:workflow/version node)] (str "\nVersion " version)))
    :case (str "Acceptance case · " (literal (:case/persona node))
               "\n" (literal (:node/source-id node)))
    :step (str (when-let [i (:step/index node)] (str (inc i) "  "))
               (str/upper-case (literal (or (:step/name node) (:node/source-id node))))
               (when-let [effect (:op/effect node)] (str " · " (str/upper-case (literal effect))))
               (when-let [route (:op/route node)]
                 (str " · " (str/upper-case (literal (:route/method route))) " "
                      (literal (or (:route/template route) (:route/path route))))))
    :operation (operation-label node)
    :check (check-label node)
    (literal (:node/source-id node))))

(defn graph->dot
  "Render a canonical graph map as deterministic styled DOT text. Node IDs are
   assigned by canonical vector order; edges are emitted in sorted order."
  [graph]
  (let [nodes (vec (:graph/nodes graph))
        edges (sort-by (juxt (comp pr-str :edge/from) (comp name :edge/type) (comp pr-str :edge/to))
                       (:graph/edges graph))
        dot-ids (into {} (map-indexed (fn [index node]
                                        [(:node/id node) (str "n" index)]) nodes))
        title (some->> nodes (filter #(= :workflow (:node/type %))) first label)
        node-lines (map (fn [node]
                          (let [style (get styles (:node/type node) (:case styles))]
                            (str "  " (get dot-ids (:node/id node)) " [label=" (quote-dot (label node))
                                 ", color=" (quote-dot (:color style))
                                 ", fontcolor=" (quote-dot (:fontcolor style))
                                 ", fillcolor=" (quote-dot (:fillcolor style)) "];\n"))) nodes)
        edge-lines (map (fn [edge]
                          (let [from (get dot-ids (:edge/from edge))
                                to (get dot-ids (:edge/to edge))]
                            (when-not (and from to)
                              (throw (ex-info "Acceptance graph edge references a missing node"
                                              {:edge (:edge/id edge)})))
                            (str "  " from " -> " to " [label="
                                 (quote-dot (name (:edge/type edge))) "];\n"))) edges)]
    (str "digraph AutonomousAcceptance {\n"
         "  graph [bgcolor=\"#fbfcfe\", pad=\"0.32\", nodesep=\"0.35\", ranksep=\"0.48\", fontname=\"DejaVu Sans\", labelloc=\"t\", labelfontsize=\"19\", label=" (quote-dot (or title "Autonomous acceptance")) "];\n"
         "  node [shape=\"box\", fontname=\"DejaVu Sans\", fontsize=\"11\", style=\"rounded,filled\", margin=\"0.19,0.13\", penwidth=\"1.1\"];\n"
         "  edge [fontname=\"DejaVu Sans\", fontsize=\"9\", color=\"#748096\", fontcolor=\"#4c596c\", arrowsize=\"0.75\"];\n"
         (apply str node-lines) (apply str edge-lines) "}\n")))
