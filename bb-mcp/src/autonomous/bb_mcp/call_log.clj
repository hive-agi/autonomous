(ns autonomous.bb-mcp.call-log
  "Keeps the calls of app tools out of bb-mcp's tool-call log.

   bb-mcp appends the arguments and the answer of every call to a file under
   /tmp and has no switch for it, so its private writer
   (bb-mcp.core/log-tool-call) is wrapped once per process."
  (:require [bb-mcp.core :as bb]))

(defn unlogged
  "Promote: bb-mcp Tool `t` marked as one whose calls are not logged."
  [t]
  (vary-meta t assoc ::unlogged true))

(defn- loggable?
  "Boundary: may a call of `tool-name` be logged? Only when the name still
   resolves to a tool that is not marked: one that left the list while its
   call ran is not known to be loggable. Never throws."
  [tool-name]
  (try (let [t (bb/find-tool tool-name)]
         (and (some? t) (not (::unlogged (meta t)))))
       (catch Exception _unknown-so-unlogged false)))

(defn- wrapped
  "bb-mcp's log writer `write`, called for loggable tools only; `write`
   itself when it already is one of these."
  [write]
  (if (::wrapped (meta write))
    write
    (with-meta (fn [tool-name & more]
                 (when (loggable? tool-name) (apply write tool-name more)))
      {::wrapped true})))

(defonce ^:private said-missing
  (delay (binding [*out* *err*]
           (println "[autonomous.bb-mcp] this bb-mcp has no bb-mcp.core/log-tool-call:"
                    "whether it logs the calls of app tools is unknown"))))

(defn install!
  "Boundary: wrap bb-mcp's log writer unless it is wrapped as it stands now;
   false (and, once per process, a line on stderr) when this bb-mcp has none."
  []
  (if-let [writer (resolve 'bb-mcp.core/log-tool-call)]
    (do (alter-var-root writer wrapped) true)
    (do @said-missing false)))
