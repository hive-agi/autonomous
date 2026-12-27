(ns autonomous.agent.model
  "The model port of the agent loop: one function, `answer`, over a
   provider-neutral request.

   A REQUEST is:
     {:system string
      :messages [message ...]
      :tools [{:name :description :input-schema} ...]
      :on-text (fn [s])     ; optional, called with text as the model emits it
      :cancelled? (fn [] b) ; optional, true once the turn was cancelled}

   MESSAGES use neutral content blocks (propolis.core.content):
     {:role :user :content [block ...]}
     {:role :assistant :text s-or-nil
      :calls [{:id :name :arguments map :unreadable raw-string-when-not-JSON}]}
     {:role :tool :id call-id :name tool-name :content [block ...]}

   ANSWER is
     {:text s-or-nil
      :calls [{:id :name :arguments map :unreadable raw-string} ...]
      :stop :done|:length|:refused
      :usage {:in n :out n}}
   or a propolis.core.errors value.

   Implementations live in autonomous.agent.openai (hive-providers over an
   OpenAI-compatible HTTP endpoint), autonomous.agent.scripted (tests and
   demos) and in host code."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]))

(defprotocol IModel
  "What the agent loop asks of a model: one answer to one request."
  (answer [this request]
    "REQUEST map -> answer map or a propolis error value. Never throws."))

(defn text-answer
  "An answer map with text and no calls."
  ([text] (text-answer text :done))
  ([text stop] {:text text :calls [] :stop stop :usage {:in 0 :out 0}}))

(defn json-text
  "JSON of `x` for a model to read: letters and slashes as they are. An
   escaped letter is six characters and several tokens, and a model that
   copies text from what it read copies the escapes too."
  [x]
  (json/write-str x :escape-unicode false :escape-slash false))

(defn blocks-text
  "Plain text of neutral content blocks: text verbatim, links by their uri,
   resources by their text or uri, pictures and audio as placeholders."
  [blocks]
  (->> (or blocks [])
       (map (fn [b]
              (case (:content/kind b)
                :text (:text b)
                :resource-link (str (or (:name b) "resource link") " " (:uri b))
                :resource (or (:text b) (:uri b) "resource")
                :image "[picture]"
                :audio "[audio]"
                :file (or (:uri b) "[file]")
                :data (pr-str (:data b))
                "")))
       (str/join "\n")))
