(ns autonomous.sandbox.frame
  "L1 Promote: what a guest wrote, read as data. A guest ends a step with one
   Frame on its standard output, after a mark the bridge drew for that step:

     <what the program printed>\\n<mark> <Frame as EDN>\\n

   Text without the mark is output and never a call, whatever it looks like.
   A Frame is held to a size before it is read, reading evaluates nothing,
   and one that does not match its schema is refused. Pure."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.wire :as wire]
            [autonomous.sandbox.schema :as schema]
            [clojure.string :as str]
            [malli.core :as m]))

(def max-frame-bytes
  "Room for a Frame, beside what the program may print."
  (* 256 1024))

(defn- no-frame
  "L1 Promote: the refusal of text that is no Frame, `message` saying why."
  [message]
  (answer/refusal :sandbox/no-frame message))

(def max-depth
  "Deepest nesting read (a map counts twice). Deeper data could be read here
   and then exhaust the stack of whoever prints it."
  200)

(defn- shallow?
  "L1 Promote: true when `x` nests at most max-depth collections."
  [x]
  (loop [level [x] depth 0]
    (let [colls (filterv coll? level)]
      (cond (empty? colls)      true
            (= max-depth depth) false
            :else               (recur (into [] cat colls) (inc depth))))))

(def ^:private too-deep (no-frame "nested too deep"))

(defn read-edn
  "L1 Promote: Ok of the EDN value in `text`, or a refusal when it does not
   read, or nests too deep."
  [text]
  (try (let [x (wire/read-edn text)]
         (if (shallow? x) (answer/ok x) too-deep))
       (catch Exception _not-edn (no-frame "not EDN"))
       (catch StackOverflowError _too-deep too-deep)))

(defn split-output
  "L1 Promote: {:printed :text} of a guest's output `out`: what the program
   printed, and the text after the last `mark`, nil when there is none."
  [mark out]
  (let [mark (str "\n" mark " ")]
    (if-let [i (str/last-index-of out mark)]
      {:printed (subs out 0 i) :text (subs out (+ i (count mark)))}
      {:printed out :text nil})))

(defn- bounded
  "L1 Promote: Ok of `text` when there is one and it is short enough to read."
  [text]
  (cond (nil? text)                      (no-frame "the program ended without a value")
        (< max-frame-bytes (count text)) (no-frame "the value or the call is too large")
        :else                            (answer/ok text)))

(defn- well-formed
  "L1 Promote: Ok of `x` when it is a Frame."
  [x]
  (if (m/validate schema/Frame x) (answer/ok x) (no-frame "the frame is malformed")))

(defn read-frame
  "L1 Promote: Ok of the Frame in `text`, or a :sandbox/no-frame refusal."
  [text]
  (answer/let-answer [t (bounded text)
                      x (read-edn t)]
    (well-formed x)))
