(ns autonomous.ws.frame
  "The text of the :response frame a runtime sends its bridge, never longer
   than a bridge reads. Pure."
  (:require [autonomous.domain.wire :as wire]))

(def max-bytes
  "Longest frame a bridge reads, in bytes of UTF-8 (doc/protocol.md). It
   closes the socket on a longer one."
  (* 4 1024 1024))

(defn- utf8-bytes
  "L0 Promote: how many bytes text `s` is in UTF-8."
  [s]
  #?(:clj  (alength (.getBytes ^String s "UTF-8"))
     :cljs (.-length (.encode (js/TextEncoder.) s))))

(defn- too-long
  "L0 Promote: the Answer sent in place of one that makes a frame of `size`
   bytes."
  [size]
  {:error {:type    :tool-threw
           :message (str "the answer has " size " bytes, more than the " max-bytes
                         " a frame may hold: ask for less")}})

(defn response-text
  "L1 Promote: the text of :response frame `response`. An answer too long for
   a frame is refused to its caller here: sent, it would cost every other
   caller the connection."
  [response]
  (let [text (wire/print-edn response)
        size (utf8-bytes text)]
    (if (<= size max-bytes)
      text
      (wire/print-edn (assoc response :answer (wire/print-edn (too-long size)))))))
