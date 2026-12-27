(ns autonomous.agent.openai
  "The OpenAI-compatible model adapter: autonomous.agent.model/IModel over
   hive-providers' chat completions (hive-providers.openai.chat), against any
   OpenAI-compatible endpoint.

     (openai/model {:url \"https://api.example/v1/chat/completions\"
                    :api-key (System/getenv \"MY_KEY\")
                    :model \"gpt-4o-mini\"
                    :max-tokens 1024
                    :temperature 0.2
                    :body-extra {}          ; merged into the body last
                    :timeouts {:connect-ms 15000 :read-ms 300000}
                    :retry {:max-retries 5 :initial-ms 1000 :max-ms 60000}
                    :handlers {}})          ; extra hive-providers effect handlers

   The key never appears in an error, a log or a printed value: the record's
   print-method hides it and error messages are scrubbed of it. When the
   request's :cancelled? turns true no further HTTP request is sent, retries
   included: the :http/request and :sleep/ms handlers are wrapped, so a retry
   after a cancel answers with status 499 (not retryable) and a backoff sleep
   ends as soon as the flag moves.

   Pictures are sent as image_url data URLs. A tool message holds text only,
   so the pictures of a tool result follow in one user message after the tool
   messages of that step."
  (:require [autonomous.agent.model :as model]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [hive-providers.effect :as fx]
            [hive-providers.host.jvm :as jvm]
            [hive-providers.openai.chat :as chat]
            [hive-providers.result :as r]
            [propolis.core.errors :as errors]))

(def default-retry {:max-retries 5 :initial-ms 1000 :max-ms 60000})

(def default-timeouts {:connect-ms 15000 :read-ms 300000})

(defn- scrub
  "String `s` with `secret` replaced by <hidden>."
  [s secret]
  (let [s (str s)]
    (if (and (string? secret) (not (str/blank? secret)) (str/includes? s secret))
      (str/replace s secret "<hidden>")
      s)))

(defn- image-url [block]
  (str "data:" (or (:media-type block) "image/png") ";base64," (:bytes block)))

(defn- block-part
  "OpenAI content part of neutral block `b`."
  [b]
  (case (:content/kind b)
    :text {:type "text" :text (str (:text b))}
    :image {:type "image_url" :image_url {:url (image-url b)}}
    :resource-link {:type "text" :text (str (or (:name b) "resource_link") " " (:uri b))}
    :resource {:type "text" :text (str (or (:text b) (:uri b) "resource"))}
    :file {:type "text" :text (str (or (:uri b) "[file]"))}
    :audio {:type "text" :text "[audio]"}
    :data {:type "text" :text (json/write-str (:data b))}
    {:type "text" :text ""}))

(defn- content-of
  "OpenAI message content of neutral blocks `blocks`: a plain string when
   only one text block, else an array of content parts (pictures as
   image_url data URLs)."
  [blocks]
  (let [blocks (vec (or blocks []))]
    (if (and (= 1 (count blocks)) (= :text (:content/kind (first blocks))))
      (str (:text (first blocks)))
      (mapv block-part blocks))))

(defn- calls->wire
  "OpenAI tool_calls of neutral calls."
  [calls]
  (mapv (fn [c]
          {:id (:id c)
           :type "function"
           :function {:name (:name c)
                      :arguments (if (some? (:unreadable c))
                                   (:unreadable c)
                                   (json/write-str (or (:arguments c) {})))}})
        calls))

(defn- tool-message
  "OpenAI tool message of neutral tool message `m`."
  [m]
  {:role "tool"
   :tool_call_id (:id m)
   :content (str (model/blocks-text (:content m)))})

(def ^:private pictures-note "Pictures from the tool results above:")

(defn- pictures-message [pics]
  {:role "user"
   :content (into [{:type "text" :text pictures-note}] pics)})

(defn- messages->wire
  "OpenAI wire messages of neutral `messages` (with `system` prepended when
   non-blank, and the pictures of tool results moved into one user message
   after the tool messages)."
  [system messages]
  (let [sys (when (and (string? system) (not (str/blank? system)))
              [{:role "system" :content system}])
        flush (fn [out pics] (if (seq pics) (conj out (pictures-message pics)) out))]
    (loop [ms (seq messages) out (vec sys) pics []]
      (if-not ms
        (flush out pics)
        (let [m (first ms)]
          (cond
            (= :tool (:role m))
            (let [blocks (vec (:content m))
                  ipics (mapv block-part (filter #(= :image (:content/kind %)) blocks))
                  restb (remove #(= :image (:content/kind %)) blocks)]
              (recur (next ms)
                     (conj out (tool-message (assoc m :content restb)))
                     (into pics ipics)))

            (= :user (:role m))
            (recur (next ms)
                   (conj (flush out pics) {:role "user" :content (content-of (:content m))})
                   [])

            (= :assistant (:role m))
            (let [calls (:calls m)]
              (recur (next ms)
                     (conj (flush out pics)
                           (cond-> {:role "assistant"
                                    :content (or (:text m) (when (empty? calls) ""))}
                             (seq calls) (assoc :tool_calls (calls->wire calls))))
                     []))

            :else (recur (next ms) out pics)))))))

(defn- tools->wire
  "OpenAI function tools of the request's tool definitions."
  [tools]
  (mapv (fn [{:keys [name description input-schema]}]
          {:type "function"
           :function (cond-> {:name name
                              :parameters (or input-schema {:type "object"})}
                       description (assoc :description description))})
        (or tools [])))

(defn- parse-args
  "Arguments of an OpenAI tool call arguments string `s`: {:arguments map}
   or {:unreadable raw-string}."
  [s]
  (let [s (if (string? s) s "")]
    (if (str/blank? (str/trim s))
      {:arguments {}}
      (let [v (try (json/read-str s :key-fn keyword) (catch Exception _ ::unreadable))]
        (if (and (not= ::unreadable v) (map? v))
          {:arguments v}
          {:unreadable s})))))

(defn- answer-of
  "Answer map of a hive-providers response message."
  [msg]
  (let [calls (mapv (fn [tc]
                      (let [f (:function tc)
                            {:keys [arguments unreadable]} (parse-args (:arguments f))]
                        (cond-> {:id (:id tc) :name (:name f)}
                          (some? unreadable) (assoc :unreadable unreadable)
                          (nil? unreadable) (assoc :arguments arguments))))
                    (:tool_calls msg))
        finish (:finish_reason msg)
        usage (:usage msg)
        stop (cond
               (= "length" finish) :length
               (or (= "content_filter" finish) (= "refusal" finish)) :refused
               :else :done)]
    (cond-> {:text (:content msg)
             :calls calls
             :stop stop}
      (map? usage) (assoc :usage {:in (long (or (:prompt_tokens usage) 0))
                                  :out (long (or (:completion_tokens usage) 0))}))))

(defn- cancelled-handlers
  "Handlers `base` with :http/request and :sleep/ms wrapped so that a
   cancelled turn sends no further request, retries included, and a backoff
   sleep ends as soon as `cancelled?` turns true."
  [base cancelled?]
  (let [http (:http/request base)
        sleep (:sleep/ms base)
        step-ms 50]
    (cond-> base
      http (assoc :http/request
                  (fn [req]
                    (if (cancelled?)
                      {:status 499 :error "cancelled"}
                      (http req))))
      sleep (assoc :sleep/ms
                   (fn [{:keys [ms]}]
                     (let [end (+ (System/currentTimeMillis) (long (or ms 0)))]
                       (loop []
                         (when (and (< (System/currentTimeMillis) end) (not (cancelled?)))
                           (sleep {:ms (min step-ms (- end (System/currentTimeMillis)))})
                           (recur)))
                       nil))))))

(defrecord Model [url api-key model max-tokens temperature body-extra timeouts retry handlers]
  model/IModel
  (answer [this request]
    (let [cancelled? (let [f (:cancelled? request)]
                       (if (ifn? f) (fn [] (try (boolean (f)) (catch Throwable _ false)))
                           (constantly false)))
          params (cond-> {:provider :agent
                          :model model
                          :messages (messages->wire (:system request) (:messages request))
                          :retry (merge default-retry retry)
                          :timeouts (merge default-timeouts timeouts)}
                   (some? api-key) (assoc :api-key api-key)
                   (seq (:tools request)) (assoc :tools (tools->wire (:tools request)))
                   (some? max-tokens) (assoc :max_tokens max-tokens)
                   (some? temperature) (assoc :temperature temperature)
                   (seq body-extra) (assoc :body-extra body-extra))
          registry {:agent {:api-url url :api-key-env nil :default-model model}}
          base (merge (jvm/handlers) (or handlers {}))
          res (try
                (fx/run-sync (cancelled-handlers base cancelled?)
                             (chat/chat-program registry params))
                (catch Throwable e
                  (r/err :llm/exception {:message (or (ex-message e) (.getName (class e)))})))]
      (if (r/err? res)
        (let [msg (str "model request failed: "
                       (or (:category res) "")
                       (when (:status res) (str " (HTTP " (:status res) ")"))
                       (when (:message res) (str " " (:message res)))
                       (when (and (:body res) (not (str/blank? (str (:body res)))))
                         (str " " (:body res))))]
          (errors/error :jsonrpc/internal-error
                        {:message (scrub msg api-key)}))
        (answer-of (:ok res)))))

  Object
  (toString [_]
    (str "#autonomous.agent.openai.Model{:url " (pr-str url)
         " :api-key \"<hidden>\" :model " (pr-str model) "}")))

(defn- hidden-print [m w]
  (.write w (str "#autonomous.agent.openai.Model{:url " (pr-str (:url m))
                " :api-key \"<hidden>\""
                " :model " (pr-str (:model m))
                " :max-tokens " (pr-str (:max-tokens m))
                " :temperature " (pr-str (:temperature m)) "}")))

(defmethod print-method Model [m w] (hidden-print m w))
(defmethod print-dup Model [m w] (hidden-print m w))

(defn model
  "An autonomous.agent.model/IModel over hive-providers' OpenAI-compatible
   chat completions.
   opts: {:url string, :api-key string, :model string, :max-tokens n,
          :temperature n, :body-extra map, :timeouts {:connect-ms :read-ms},
          :retry {:max-retries n :initial-ms n :max-ms n},
          :handlers extra effect handlers}.
   The key is hidden from printed values and scrubbed from errors."
  [{:keys [url api-key model max-tokens temperature body-extra timeouts retry handlers]}]
  (->Model url api-key model max-tokens temperature body-extra timeouts retry handlers))
