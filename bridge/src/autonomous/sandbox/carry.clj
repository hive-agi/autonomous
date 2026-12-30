(ns autonomous.sandbox.carry
  "L1 Promote: values in a form in which they cannot be syntax.

   What crosses between the bridge and a guest is printed as EDN and read on
   the other side. A keyword prints without escaping, and an app's data can
   name one: JSON {\"k 1}\": 2} from a remote app holds the keyword \"k 1}\". So a
   keyword or symbol travels as itself only when its text is plain, and as a
   string otherwise; strings are always escaped. What still does not read
   back equal is not carried at all. Pure."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [autonomous.sandbox.frame :as frame]))

(defmacro ^:private defshared
  "Define `forms` here, and `source` as their text for the guest, so both
   sides follow one rule. The forms use clojure.core only."
  [source & forms]
  `(do ~@forms (def ~source '~(vec forms))))

(defshared source
  (defn plain?
    "L1 Promote: true when `text` reads as one name on every reader: ASCII,
     not begun like a number, at most one namespace."
    [text]
    (boolean (and (re-matches #"([A-Za-z_*!?$<>=][A-Za-z0-9_*+!?$<>=.-]*/)?[A-Za-z_*!?$<>=][A-Za-z0-9_*+!?$<>=.-]*" text)
                  (not (contains? #{"nil" "true" "false"} text)))))

  (defn encode-name
    "L1 Promote: keyword or symbol `x`, or its text when that is not plain."
    [x]
    (let [text (if (keyword? x) (subs (str x) 1) (str x))]
      (if (plain? text) x text)))

  (defn encode
    "L1 Promote: `x` with every name in it that is not plain as a string."
    [x]
    (cond (or (keyword? x) (symbol? x)) (encode-name x)
          (map? x)        (into {} (map (fn [[k v]] [(encode k) (encode v)])) x)
          (set? x)        (into #{} (map encode) x)
          (sequential? x) (mapv encode x)
          :else           x))

  (defn kept?
    "L1 Promote: true when encoding `x` as `e` made no two keys one."
    [x e]
    (= (count (tree-seq coll? seq x)) (count (tree-seq coll? seq e)))))

(defn- not-carried
  "L1 Promote: the refusal of an answer that no program can be handed, `why`
   saying what is wrong with it."
  [why]
  (answer/refusal :sandbox/not-carried
                  (str "the call was made, but " why "; do not repeat it to read it")))

(def too-large
  "The refusal of an answer the guest has no memory for."
  (not-carried "this program has no memory left for its answer"))

(defn- piped-text
  "L1 Promote: `s` as it comes out of a pipe, which carries UTF-8: half of a
   surrogate pair has no bytes there and becomes `?`."
  [^String s]
  (String. (.getBytes s "UTF-8") "UTF-8"))

(defn- piped
  "L1 Promote: encoded `x` with every text in it as it comes out of a pipe."
  [x]
  (cond (string? x)     (piped-text x)
        (map? x)        (into {} (map (fn [[k v]] [(piped k) (piped v)])) x)
        (set? x)        (into #{} (map piped) x)
        (sequential? x) (mapv piped x)
        :else           x))

(defn carried
  "L1 Promote: Ok of `x` encoded, its texts as a pipe leaves them, or a
   :sandbox/not-carried refusal when it does not read back equal."
  [x]
  (let [e (piped (encode x))]
    (if (and (kept? x e) (= (answer/ok e) (frame/read-edn (wire/print-edn e))))
      (answer/ok e)
      (not-carried "its answer cannot be handed to a program"))))
