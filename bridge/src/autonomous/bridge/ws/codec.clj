(ns autonomous.bridge.ws.codec
  "A websocket frame as text, in EDN or in JSON (doc/protocol.md,
   doc/websocket.md). A runtime chooses with its first frame, and the bridge
   writes to it in that codec from then on. Whatever differs between the two
   is a method of the role `IFrameCodec`: the rest of the bridge works on
   frames as maps and never asks which codec it holds. Reading evaluates
   nothing. Pure."
  (:require [autonomous.domain.answer :as answer]
            [autonomous.domain.manifest :as manifest]
            [autonomous.domain.message :as message]
            [autonomous.domain.wire :as wire]
            [autonomous.mcp.json :as json]
            [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)))

(def max-frame-bytes
  "Longest frame read, in bytes of UTF-8 (doc/protocol.md)."
  (* 4 1024 1024))

(defprotocol IFrameCodec
  "How the frames of one runtime are written and read."
  (-write [codec frame]
    "Frame map `frame` as text.")
  (-read [codec text]
    "The frame map in `text`, or nil when it holds none.")
  (-request [codec request]
    "`request` as the :request of a frame carries it.")
  (-answer [codec op carried]
    "The Answer to a request of `op` that the :answer of a frame carries as
     `carried`, or a :channel/bad-answer refusal.")
  (-welcome [codec frame]
    "Welcome frame `frame` with what else a runtime of this codec is told."))

;; =============================================================================
;; EDN
;; =============================================================================

(def ^:private too-deep
  (answer/refusal :ws/not-edn "nested too deep"))

(defn- read-edn
  "L1 Collect: Ok of the EDN value in `text`, or a :ws/not-edn refusal when
   it does not read, or nests deeper than anything here walks."
  [text]
  (try (let [x (wire/read-edn text)]
         (if (wire/nested-within? wire/max-depth x) (answer/ok x) too-deep))
       (catch Exception _not-edn (answer/refusal :ws/not-edn "not EDN"))
       (catch StackOverflowError _ too-deep)))

(defn- answer-shape?
  "L0 Promote: an Answer carries exactly one of :ok, :pending, :error."
  [a]
  (and (map? a) (= 1 (count (select-keys a [:ok :pending :error])))))

(defn- edn-answer
  "L1 Promote: the Answer EDN text `carried` reads as, or a
   :channel/bad-answer refusal."
  [carried]
  (let [a (when (string? carried) (:ok (read-edn carried)))]
    (if (answer-shape? a)
      a
      (answer/refusal :channel/bad-answer "the runtime answered something that is not an Answer"))))

(defrecord EdnCodec []
  IFrameCodec
  (-write [_ frame] (wire/print-edn frame))
  (-read [_ text] (:ok (read-edn text)))
  (-request [_ request] (wire/print-edn request))
  (-answer [_ _op carried] (edn-answer carried))
  (-welcome [_ frame] frame))

(def edn
  "The codec of autonomous.ws: a request and an answer travel as EDN text
   inside the frame."
  (->EdnCodec))

;; =============================================================================
;; JSON
;; =============================================================================

(defn- deep-response
  "L2 Collect: the :response frame in JSON text `text`, which nests too deep,
   when it says which request it answers, else nil. It carries no answer, so
   that request is refused and no other is."
  [text]
  (let [frame (message/read-frame (:ok (json/read-outline text)))]
    (when (and (= :response (:ws/type frame)) (some? (:id frame))) frame)))

(defn- json-frame
  "L3 Collect: the frame map in JSON text `text`, or nil."
  [text]
  (let [value (json/read-one text)]
    (if (= :json/too-deep (get-in value [:error :type]))
      (deep-response text)
      (message/read-frame (:ok value)))))

(defrecord JsonCodec []
  IFrameCodec
  (-write [_ frame] (json/write frame))
  (-read [_ text] (json-frame text))
  (-request [_ request] request)
  (-answer [_ op carried] (message/read-answer op carried))
  (-welcome [_ frame] (assoc frame :protocol manifest/protocol-version)))

(def json
  "The codec of every other language: a request and an answer are objects of
   the frame, and an answer stays JSON data until its request is known."
  (->JsonCodec))

;; =============================================================================
;; Which one, and reading with it
;; =============================================================================

(def ^:private peek-chars
  "How much of a frame `codec-of` looks at."
  64)

(defn codec-of
  "L1 Promote: the codec `text` is written in: JSON when its first key is a
   JSON string, else EDN (an EDN frame's keys are keywords)."
  [text]
  (let [head (str/triml (subs text 0 (min peek-chars (count text))))]
    (if (and (str/starts-with? head "{")
             (str/starts-with? (str/triml (subs head 1)) "\""))
      json
      edn)))

(def ^:private bad-frame
  (answer/refusal :ws/bad-frame "a frame is one EDN map or JSON object naming its ws/type"))

(defn- fits?
  "L0 Promote: is `text` at most max-frame-bytes long? No text has fewer
   bytes than characters, so most of what is too long is not encoded."
  [^String text]
  (and (<= (count text) max-frame-bytes)
       (<= (alength (.getBytes text StandardCharsets/UTF_8)) max-frame-bytes)))

(defn sendable
  "L1 Promote: Ok of :request frame `frame` as text in `codec`, or a
   :bad-request refusal when it is longer than a frame may be: a runtime may
   close the connection on such a one, and everyone's calls with it."
  [codec frame]
  (let [text (-write codec frame)]
    (if (fits? text)
      (answer/ok text)
      (answer/refusal :bad-request
                      (str "the request is longer than the " max-frame-bytes
                           " bytes a frame may hold: send less")))))

(defn- bounded
  "L1 Promote: Ok of `text` when it is a string that fits a frame, else the
   :ws/bad-frame refusal."
  [text]
  (if (and (string? text) (fits? text)) (answer/ok text) bad-frame))

(defn- framed
  "L1 Promote: Ok of `x` when it is a map with a keyword :ws/type, else the
   :ws/bad-frame refusal."
  [x]
  (if (and (map? x) (keyword? (:ws/type x))) (answer/ok x) bad-frame))

(defn read-frame
  "L2 Promote: Ok of the frame in `text`, in either codec, or a
   :ws/bad-frame refusal."
  [text]
  (answer/let-answer [t (bounded text)]
    (framed (-read (codec-of t) t))))
