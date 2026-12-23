(ns autonomous.protobuf-test
  "The :protobuf Source against a REAL buf image: test/fixtures/protobuf is
   the .proto tree (an annotated service beside proto/autonomous/v1/options.proto)
   and image.json is what `buf build -o image.json` wrote from it. The
   end-to-end call speaks Connect JSON to a local http-kit server on
   127.0.0.1: no stub, no mock of our own functions."
  (:require [autonomous.core :as core]
            [autonomous.domain.affordance :as affordance]
            [autonomous.domain.answer :as answer]
            [autonomous.protobuf :as pb]
            [autonomous.protobuf.derive :as derive]
            [autonomous.protobuf.descriptor :as d]
            [autonomous.protobuf.invoke :as pinv]
            [autonomous.protobuf.schema :as schema]
            [autonomous.spi :as spi]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as hk]
            [autonomous.runtime.invoke :as rinvoke]
            [malli.transform :as mt]
            [malli.core :as m]))

(def image-path
  "The buf image of the fixture tree, relative to bridge/ (the kaocha root
   and `bb test` both run there)."
  "test/fixtures/protobuf/image.json")

(def image
  "The FileDescriptorSet as JSON data, string keys, exactly as buf wrote it."
  (json/read-str (slurp image-path)))

(def prefix "widgets")

(def base-placeholder "http://127.0.0.1:1")

(defn- tools-of
  "The derived [id spec] pairs of `opts` (defaults: our prefix and a
   placeholder base url), or the refusal."
  [& [opts]]
  (pb/derive-tools image (merge {:prefix prefix :base-url base-placeholder} opts)))

;; -----------------------------------------------------------------------------
;; the image

(deftest the-image-carries-the-annotation-as-the-tool-option
  (let [idx (d/index image)
        m (d/method idx "acme.widgets.v1.WidgetsService/GetWidget")]
    (is (= "acme.widgets.v1.WidgetsService/GetWidget" (:name m)))
    (is (= true (get-in m [:options "expose"])))
    (is (= "Fetch one widget by id" (get-in m [:options "description"])))
    (is (= true (get-in m [:options "read-only?"])))
    (is (= "Fetch one widget by id.\n" (str (:comment m) "\n")))
    (is (some? (d/message idx "acme.widgets.v1.Widget")))
    (is (nil? (:options (d/method idx "acme.widgets.v1.WidgetsService/RenameWidget"))))))

(deftest a-value-that-is-not-an-image-is-refused
  (is (= :protobuf/not-an-image (get-in (pb/image {:nope []}) [:error :type])))
  (is (answer/ok? (pb/image image))))

;; -----------------------------------------------------------------------------
;; opt-in derivation

(deftest only-the-annotated-unary-method-is-exposed
  (let [r (tools-of)]
    (is (answer/ok? r) (pr-str r))
    (is (= [:widgets/acme_widgets_v1_WidgetsService_GetWidget] (mapv first (:ok r))))
    (let [[id spec] (first (:ok r))]
      (is (= :protobuf/method (:kind spec)))
      (is (= "acme_widgets_v1_WidgetsService_GetWidget" (:name spec)))
      (is (true? (:read-only? spec)))
      (is (= #{:read} (:scopes spec)) "read_only gives [:read]")
      (is (= "Fetch one widget by id" (:description spec)))
      (is (= "acme.widgets.v1.WidgetsService/GetWidget" (get-in spec [:protobuf/method :name])))
      (is (= "acme.widgets.v1.GetWidgetRequest" (get-in spec [:protobuf/method :input-type]))))))

(deftest an-unannotated-method-becomes-a-tool-only-when-named
  (let [r (tools-of {:expose ["acme.widgets.v1.WidgetsService/RenameWidget"]})]
    (is (= 2 (count (:ok r))) "both the annotated and the named method")
    (let [[_ spec] (second (:ok r))]
      (is (= "RenameWidget" (get-in spec [:protobuf/method :method])))
      (is (= "acme_widgets_v1_WidgetsService_RenameWidget" (:name spec)))
      (is (false? (:read-only? spec)))
      (is (= #{:write} (:scopes spec)) "not read_only gives [:write]")
      (is (= "Not annotated: never a tool unless opts :expose names it."
             (:description spec))
          "the leading comment from sourceCodeInfo"))))

(deftest a-streaming-method-asked-for-is-refused-by-name
  (let [r (tools-of {:expose ["acme.widgets.v1.WidgetsService/StreamWidgets"]})]
    (is (= :protobuf/streaming-method (get-in r [:error :type])))
    (is (str/includes? (get-in r [:error :message]) "acme.widgets.v1.WidgetsService/StreamWidgets"))
    (is (= :client-streaming (get-in r [:error :data :streaming])))))

(deftest a-typo-is-refused-and-nothing-is-derived
  (let [r (tools-of {:expose ["acme.widgets.v1.WidgetsService/GetWidgit"]})]
    (is (= :protobuf/unknown-method (get-in r [:error :type])))
    (is (= ["acme.widgets.v1.WidgetsService/GetWidgit"] (get-in r [:error :data :unknown])))))

(deftest colliding-tool-names-are-refused
  (let [r (tools-of {:expose {"acme.widgets.v1.WidgetsService/GetWidget" {:name "widget_fetch"}
                              "acme.widgets.v1.WidgetsService/RenameWidget" {:name "widget_fetch"}}})]
    (is (= :protobuf/name-clash (get-in r [:error :type])))
    (is (= ["widget_fetch"] (get-in r [:error :data :names])))))

(deftest option-scopes-win-and-name-overrides
  (let [small (assoc image "file"
                     (mapv (fn [f]
                             (if (= "acme/widgets/v1/widgets.proto" (get f "name"))
                               (update f "service"
                                       (fn [ss]
                                         (mapv (fn [s]
                                                 (update s "method"
                                                         (fn [ms]
                                                           (mapv (fn [m]
                                                                   (if (= "GetWidget" (get m "name"))
                                                                     (assoc-in m ["options" "[autonomous.v1.tool]"]
                                                                               {"expose" true
                                                                                "name" "get_widget"
                                                                                "description" "Fetch one widget"
                                                                                "scopes" ["widgets/read"]})
                                                                     m))
                                                                 ms))))
                                               ss)))
                               f))
                           (get image "file")))
        r (pb/derive-tools small {:prefix "widgets"})]
    (is (answer/ok? r) (pr-str r))
    (let [[id spec] (first (:ok r))]
      (is (= :widgets/get_widget id))
      (is (= "get_widget" (:name spec)))
      (is (= #{:widgets/read} (:scopes spec)))
      (is (= "Fetch one widget" (:description spec))))))

(defn- strip-annotation
  "`image` with the widgets file's GetWidget annotation description removed
   and its sourceCodeInfo dropped, so the method has no description
   anywhere."
  [image]
  (assoc image "file"
         (mapv (fn [f]
                 (if (= "acme/widgets/v1/widgets.proto" (get f "name"))
                   (-> f
                       (dissoc "sourceCodeInfo")
                       (update "service"
                               (fn [ss]
                                 (mapv (fn [s]
                                         (update s "method"
                                                 (fn [ms]
                                                   (mapv (fn [m]
                                                           (if (= "GetWidget" (get m "name"))
                                                             (update-in m ["options" "[autonomous.v1.tool]"] dissoc "description")
                                                             m))
                                                         ms))))
                                       ss))))
                   f))
               (get image "file"))))

(deftest a-method-with-no-description-anywhere-is-refused
  (let [r (pb/derive-tools (strip-annotation image) {:prefix prefix})]
    (is (= :protobuf/no-description (get-in r [:error :type])))
    (is (str/includes? (get-in r [:error :message]) "GetWidget")))
  (testing "opts :description restores it"
    (let [r (pb/derive-tools (strip-annotation image)
                             {:prefix prefix
                              :expose {"acme.widgets.v1.WidgetsService/GetWidget"
                                       {:description "From opts"}}})]
      (is (answer/ok? r) (pr-str r))
      (is (= "From opts" (:description (second (first (:ok r)))))))))

;; -----------------------------------------------------------------------------
;; input schema

(deftest the-input-schema-is-the-request-message-by-json-name
  (let [[id spec] (first (:ok (tools-of)))
        js (:json-schema spec)
        m  (:input spec)
        tool (get-in (pb/surface image {:prefix prefix :base-url base-placeholder})
                     [:ok :tools (:name spec)])]
    (is (= "object" (:type js)))
    (is (= {:id {:type "string" :description "The widget id."}}
           (:properties js))
        "properties keyed by jsonName")
    (is (false? (:additionalProperties js)))
    (is (= [:map {:closed true} [:id {:optional true} [:string {:description "The widget id."}]]]
           m))
    (is (= :widgets/acme_widgets_v1_WidgetsService_GetWidget id))
    (is (answer/ok? (affordance/conform-args tool {:id "w-1"})))
    (is (answer/ok? (affordance/conform-args tool {})))
    (is (answer/refused? (affordance/conform-args tool {:id 17})))
    (is (answer/refused? (affordance/conform-args tool {:nope 1})))))

(deftest the-widget-message-schema-covers-proto3-shapes
  (let [idx (d/index image)
        widget (d/message idx "acme.widgets.v1.Widget")
        js (schema/->json-schema idx widget)
        m  (schema/->malli idx widget)]
    (is (= #{:id :name :createdAt :tags :stock :parent :cents :label}
           (set (keys (:properties js)))
           )
        "properties by jsonName: created_at is createdAt")
    (is (= {:type "string" :format "date-time" :description "When the widget was created."}
           (get-in js [:properties :createdAt]))
        "a well-known type keeps its JSON form")
    (is (= {:type "array" :items {:type "string"}}
           (get-in js [:properties :tags]))
        "repeated field")
    (is (= {:type "object"
            :additionalProperties {:oneOf [{:type "integer" :minimum -9223372036854775808 :maximum 9223372036854775807}
                                           {:type "string" :pattern "^-?[0-9]+$"}]}}
           (get-in js [:properties :stock]))
        "map field, 64-bit value accepts integer or decimal string")
    (is (= {:$ref "#/$defs/acme.widgets.v1.Widget"}
           (get-in js [:properties :parent]))
        "a recursive message terminates by $ref")
    (is (contains? (:$defs js) :acme.widgets.v1.Widget))
    (is (= [{:not {:required ["cents" "label"]}}] (:allOf js))
        "oneof: at most one arm")
    (is (m/validate m {:id "w-1" :name "Anvil" :tags ["a"] :stock {:n "12"} :parent {:id "p"}}))
    (is (not (m/validate m {:cents "1" :label "x"})))
    (is (not (m/validate m {:nope 1})))
    (is (not (m/validate m {:createdAt 12})))))

;; -----------------------------------------------------------------------------
;; the SPI seam

(deftest the-spi-seam-answers-a-surface
  (let [s (spi/derive-surface :protobuf/descriptor-set image
                              {:prefix prefix :base-url base-placeholder})]
    (is (answer/ok? s) (pr-str s))
    (is (= "widgets" (get-in s [:ok :app :name])))
    (is (= #{"acme_widgets_v1_WidgetsService_GetWidget"} (set (keys (get-in s [:ok :tools])))))
    (testing "the registered Codec serves the tool's kind"
      (is (some? (get-method autonomous.runtime.invoke/invoke-kind :protobuf/method))))))

;; -----------------------------------------------------------------------------
;; in-process handler

(deftest a-handler-runs-in-process-with-the-decoded-args
  (let [seen (atom nil)
        r (tools-of {:handlers {"acme.widgets.v1.WidgetsService/GetWidget"
                                (fn [req grant]
                                  (reset! seen [req grant])
                                  {:widget {:id (:id req) :name "Anvil"}})}})
        [id spec] (first (:ok r))
        tool (assoc spec :id id)]
    (is (= {:ok {:widget {:id "w-1" :name "Anvil"}}}
           (pinv/call tool {:id "w-1"} {:actor "clerk" :scopes #{:read}})))
    (is (= [{:id "w-1"} {:actor "clerk" :scopes #{:read}}] @seen))))

;; -----------------------------------------------------------------------------
;; Connect unary over HTTP, end to end

(defn- connect-server
  "An http-kit server on 127.0.0.1 speaking Connect unary JSON for the
   WidgetsService: GetWidget answers the widget, or a Connect error body
   {code not_found} for id \"missing\". Records every request."
  [seen]
  (hk/run-server
   (fn [req]
     (let [body (slurp (:body req))
           path (:uri req)
           args (when (seq body) (json/read-str body :key-fn keyword))]
       (swap! seen conj {:uri path :body body :headers (:headers req)})
       (cond
         (str/ends-with? path "/acme.widgets.v1.WidgetsService/GetWidget")
         (if (= "missing" (:id args))
           {:status 404
            :headers {"content-type" "application/json"}
            :body (json/write-str {"code" "not_found"
                                   "message" "no such widget"
                                   "details" [{"type" "google.rpc.ErrorInfo"}]})}
           {:status 200
            :headers {"content-type" "application/json"}
            :body (json/write-str {"widget" {"id" (:id args) "name" "Anvil"}})})

         :else
         {:status 404
          :headers {"content-type" "application/json"}
          :body (json/write-str {"code" "unimplemented" "message" "no such method"})})))
   {:ip "127.0.0.1" :port 0 :legacy-return-value? false}))

(deftest a-connect-unary-call-crosses-a-real-local-http-server
  (let [seen (atom [])
        srv  (connect-server seen)
        port (hk/server-port srv)
        base (str "http://127.0.0.1:" port)]
    (try
      (let [r (tools-of {:base-url base
                         :principal (pinv/bearer (fn [grant] (str "tok-" (:actor grant))))})]
        (core/reset-registry!)
        (is (answer/ok? (pb/install! image {:prefix prefix :base-url base
                                            :principal (pinv/bearer (fn [grant] (str "tok-" (:actor grant))))})))
        (testing "a 2xx JSON response becomes Ok of the keyword-keyed body"
          (is (= {:ok {:widget {:id "w-7" :name "Anvil"}}}
                 (core/rpc {:op :call :tool "acme_widgets_v1_WidgetsService_GetWidget"
                            :args {:id "w-7"} :actor "clerk" :scopes [:read]})))
          (let [req (first @seen)]
            (is (= "/acme.widgets.v1.WidgetsService/GetWidget" (:uri req)))
            (is (= "{\"id\":\"w-7\"}" (:body req)) "the JSON body is keyed by jsonName")
            (is (= "Bearer tok-clerk" (get-in req [:headers "authorization"])))
            (is (= "application/json" (get-in req [:headers "content-type"])))
            (is (= "1" (get-in req [:headers "connect-protocol-version"])))))
        (testing "a Connect error body becomes a refusal typed :protobuf/<code>"
          (let [a (core/rpc {:op :call :tool "acme_widgets_v1_WidgetsService_GetWidget"
                             :args {:id "missing"} :actor "clerk" :scopes [:read]})]
            (is (= :protobuf/not_found (get-in a [:error :type])))
            (is (str/includes? (get-in a [:error :message]) "no such widget"))
            (is (= "not_found" (get-in a [:error :data :code])))))
        (testing "the scopes gate the call before any request is sent"
          (let [n (count @seen)]
            (is (= :forbidden (get-in (core/rpc {:op :call :tool "acme_widgets_v1_WidgetsService_GetWidget"
                                                 :args {:id "w-7"} :actor "viewer" :scopes [:write]})
                                      [:error :type])))
            (is (= n (count @seen)))))
        (testing "an unnamed method is never registered"
          (is (= :unknown-tool (get-in (core/rpc {:op :call :tool "acme_widgets_v1_WidgetsService_RenameWidget"
                                                  :args {:id "w-7" :name "x"} :actor "clerk" :scopes [:write]})
                                       [:error :type]))))
        (testing "the derived spec itself (not only install!) is usable"
          (let [[id spec] (first (:ok r))]
            (is (= :widgets/acme_widgets_v1_WidgetsService_GetWidget id))
            (is (answer/ok? (pinv/call (assoc spec :protobuf/client (assoc (:protobuf/client spec)
                                                                          :http (fn [req]
                                                                                  {:status 200
                                                                                   :headers {"content-type" "application/json"}
                                                                                   :body (str "{\"widget\":{\"id\":\"" (:id (:args {:id "w-1"})) "\"}}")})))
                                       {:id "w-1"} {:actor "x" :scopes #{:read}}))))))
      (finally
        (core/reset-registry!)
        @(hk/server-stop! srv {:timeout 1000})))))

(deftest a-connect-request-is-one-post-at-service-method
  (is (= "http://h:8080/acme.widgets.v1.WidgetsService/GetWidget"
         (pinv/connect-url "http://h:8080/" {:service "acme.widgets.v1.WidgetsService"
                                             :method "GetWidget"})))
  (let [req (pinv/connect-request "http://h:8080" {:service "s" :method "M"} {:id "w"})]
    (is (= :post (:method req)))
    (is (= "application/json" (get-in req [:headers "content-type"])))
    (is (= "1" (get-in req [:headers "connect-protocol-version"])))
    (is (= "{\"id\":\"w\"}" (:body req)))))

(deftest a-tool-with-nowhere-to-send-is-refused-at-call-time
  (let [[id spec] (first (:ok (pb/derive-tools image {:prefix prefix})))]
    (is (= :protobuf/no-base-url
           (get-in (pinv/call (assoc spec :protobuf/client {}) {:id "w"} {:actor "x" :scopes #{:read}})
                   [:error :type])))))

(deftest a-transport-failure-is-a-refusal-not-a-throw
  (let [[id spec] (first (:ok (tools-of {:base-url "http://127.0.0.1:1"})))
        tool (update spec :protobuf/client assoc :http (fn [_] {:error (ex-info "connection refused" {})}))]
    (is (= :protobuf/unreachable
           (get-in (pinv/call tool {:id "w"} {:actor "x" :scopes #{:read}}) [:error :type])))))

;; -----------------------------------------------------------------------------
;; shapes the fixture image does not carry

(defn- field [n type & [more]]
  (merge {"name" n "jsonName" n "type" type "label" "LABEL_OPTIONAL"} more))

(defn- wkt
  "A google.protobuf file declaring message `n` with `fields`, as an image
   that imports it carries."
  [n fields]
  {"package" "google.protobuf" "messageType" [{"name" n "field" fields}]})

(defn- small-image
  "An image of service p.v1.S with one exposed method per map in `methods`
   ({:name :request :option}), over message p.v1.Req of `fields`."
  [fields methods & files]
  {"file" (into [{"package" "p.v1"
                  "messageType" [{"name" "Req" "field" fields "oneofDecl" [{"name" "one"}]}
                                 {"name" "Res"}]
                  "service" [{"name" "S"
                              "method" (mapv (fn [{:keys [name request option]}]
                                               {"name" name
                                                "inputType" (or request ".p.v1.Req")
                                                "outputType" ".p.v1.Res"
                                                "options" {d/tool-option-key
                                                           (merge {"expose" true "description" "Do it."} option)}})
                                             methods)}]}]
                files)})

(defn- one-tool
  "The compiled tool of a one-method image, or the refusal."
  [image & [opts]]
  (let [s (pb/surface image (merge {:base-url base-placeholder} opts))]
    (if (answer/ok? s) (-> s :ok :tools vals first) s)))

(deftest the-options-title-and-hints-reach-the-tool
  (let [tool (one-tool (small-image [] [{:name "Do" :option {"title" "Do the thing"
                                                             "destructive?" true
                                                             "idempotent?" false}}]))]
    (is (= "Do the thing" (:title tool)))
    (is (= {:readOnlyHint false :destructiveHint true :idempotentHint false}
           (:annotations tool)))))

(deftest a-oneof-at-the-root-is-said-in-words
  (let [tool (one-tool (small-image [(field "cents" "TYPE_INT64" {"oneofIndex" 0})
                                     (field "label" "TYPE_STRING" {"oneofIndex" 0})]
                                    [{:name "Do"}]))]
    (testing "model APIs refuse allOf, anyOf and oneOf at the root of a tool's schema"
      (is (not-any? (:json-schema tool) [:allOf :anyOf :oneOf :not]))
      (is (= "At most one of cents, label may be set." (get-in tool [:json-schema :description]))))
    (testing "and the runtime still refuses the second arm"
      (is (answer/ok? (affordance/conform-args tool {:cents "12"})))
      (is (answer/refused? (affordance/conform-args tool {:cents "12" :label "x"}))))))

(deftest a-number-field-takes-an-integer
  (let [tool (one-tool (small-image [(field "price" "TYPE_DOUBLE")] [{:name "Do"}]))]
    (is (= {:ok {:price 3.0}} (affordance/conform-args tool {:price 3})))))

(deftest an-any-keeps-its-type-url-and-its-own-fields
  (let [tool (one-tool (small-image [(field "payload" "TYPE_MESSAGE" {"typeName" ".google.protobuf.Any"})]
                                    [{:name "Do"}]
                                    (wkt "Any" [(field "typeUrl" "TYPE_STRING") (field "value" "TYPE_BYTES")])))
        type-key (keyword "@type")]
    (is (= ["@type"] (get-in tool [:json-schema :properties :payload :required])))
    (is (answer/ok? (affordance/conform-args tool {:payload {type-key "t/p.v1.Req" :id "w"}})))
    (is (= {:ok {:payload {"@type" "t/p.v1.Req" :id "w"}}}
           (affordance/conform-args tool {:payload {"@type" "t/p.v1.Req" :id "w"}}))
        "a runtime that speaks JSON reads @type as text")
    (is (answer/refused? (affordance/conform-args tool {:payload {:id "w"}})))
    (is (answer/refused? (affordance/conform-args tool {:payload {type-key 1}})))))

(defn- message
  "Message `n` of p.v1 with `fields`, and what else `more` says of it."
  [n fields & [more]]
  (merge {"name" n "field" fields} more))

(defn- holds
  "Field `n` of message or enum type `type-name` of p.v1."
  [n type type-name & [more]]
  (field n type (merge {"typeName" (str ".p.v1." type-name)} more)))

(defn- with-messages
  "`image` with `messages` in the file of its service."
  [image & messages]
  (update-in image ["file" 0 "messageType"] into messages))

(deftest an-enum-nested-in-a-message-keeps-its-values
  (let [tool (one-tool (with-messages
                         (small-image [(holds "box" "TYPE_MESSAGE" "Box")] [{:name "Do"}])
                         (message "Box" [(holds "size" "TYPE_ENUM" "Box.Size")]
                                  {"enumType" [{"name" "Size" "value" [{"name" "S"} {"name" "M"}]}]})))]
    (is (= {:type "string" :enum ["S" "M"]}
           (get-in tool [:json-schema :properties :box :properties :size])))
    (is (answer/ok? (affordance/conform-args tool {:box {:size "M"}})))
    (is (answer/refused? (affordance/conform-args tool {:box {:size "XL"}})))))

(deftest an-integer-field-says-its-range
  (doseq [[type ok refused] [["TYPE_INT32" [-2147483648 2147483647] [-2147483649 2147483648]]
                             ["TYPE_UINT32" [0 4294967295] [-1 4294967296]]
                             ["TYPE_INT64" [-1 "-9223372036854775808"] ["x" 1.5]]
                             ["TYPE_UINT64" [0 "18446744073709551615"] [-1 "-1"]]]]
    (let [tool (one-tool (small-image [(field "n" type)] [{:name "Do"}]))]
      (doseq [v ok]
        (is (= {:ok {:n v}} (affordance/conform-args tool {:n v})) (str type " " v)))
      (doseq [v refused]
        (is (answer/refused? (affordance/conform-args tool {:n v})) (str type " " v)))))
  (is (= {:type "integer" :minimum 0 :maximum 4294967295}
         (get-in (one-tool (small-image [(field "n" "TYPE_FIXED32")] [{:name "Do"}]))
                 [:json-schema :properties :n]))))

(defn- one-field-tool
  "The tool of a method whose request is one field `n` of proto `type`."
  [type]
  (one-tool (small-image [(field "n" type)] [{:name "Do"}])))

(deftest a-64-bit-integer-may-be-a-number-over-its-whole-range
  (doseq [[type low high] [["TYPE_UINT64" 0 18446744073709551615N]
                           ["TYPE_INT64" -9223372036854775808 9223372036854775807]]
          :let [tool    (one-field-tool type)
                conform #(affordance/conform-args tool {:n %})]]
    (testing type
      (is (= {:type "integer" :minimum low :maximum high}
             (get-in tool [:json-schema :properties :n :oneOf 0]))
          "the schema shows the range")
      (doseq [v [low high]]
        (is (= {:ok {:n v}} (conform v)) "both ends are taken")
        (is (= (str "{\"n\":" v "}")
               (:body (pinv/connect-request "http://h" {} (:ok (conform v)))))
            "every digit reaches the service"))
      (doseq [v [(dec' low) (inc' high)]]
        (is (str/includes? (pr-str (:error (conform v))) (str "from " low " to " high))
            "the refusal says the range")))))

(deftest a-whole-number-read-as-a-double-keeps-its-value
  (doseq [[type json n] [["TYPE_UINT64" "1e19" 10000000000000000000N]
                         ["TYPE_UINT64" "9223372036854775808.0" 9223372036854775808N]
                         ["TYPE_UINT64" "5.0" 5]
                         ["TYPE_INT64" "-9223372036854775808.0" -9223372036854775808]]]
    (is (= {:ok {:n n}} (affordance/conform-args (one-field-tool type) {:n (json/read-str json)}))
        (str type " " json)))
  (doseq [[type v] [["TYPE_INT64" 9223372036854775808.0] ["TYPE_UINT64" 18446744073709551616.0]
                    ["TYPE_UINT64" 1.5] ["TYPE_UINT64" ##NaN] ["TYPE_UINT64" ##Inf] ["TYPE_UINT64" 1e300]]]
    (is (answer/refused? (affordance/conform-args (one-field-tool type) {:n v})) (str type " " v))))

(deftest text-for-a-64-bit-integer-is-digits-to-its-end
  (doseq [type ["TYPE_INT64" "TYPE_UINT64"]
          :let [tool (one-field-tool type)]]
    (is (= {:ok {:n "12"}} (affordance/conform-args tool {:n "12"})))
    (doseq [text ["12\n" "12\r\n" "12\u2028" "\n12" "1\n2"]]
      (is (answer/refused? (affordance/conform-args tool {:n text})) (str type " " (pr-str text))))))

(defn- map-tool
  "The tool of a method whose request holds a map `m` from proto type
   `key-type` to strings."
  [key-type]
  (let [entry (message "MEntry" [(field "key" key-type) (field "value" "TYPE_STRING")]
                       {"options" {"mapEntry" true}})]
    (one-tool (with-messages
                (small-image [(holds "m" "TYPE_MESSAGE" "MEntry" {"label" "LABEL_REPEATED"})] [{:name "Do"}])
                entry))))

(deftest a-map-key-is-spelled-as-its-type
  (doseq [[types pattern ok refused]
          [[["TYPE_INT32" "TYPE_SINT32" "TYPE_SFIXED32" "TYPE_INT64" "TYPE_SINT64" "TYPE_SFIXED64"]
            "^-?[0-9]+$" ["1" "-1"] ["zz" "" "1\n" "1.5" "+1" "a/1"]]
           [["TYPE_UINT32" "TYPE_FIXED32" "TYPE_UINT64" "TYPE_FIXED64"]
            "^[0-9]+$" ["0" "12"] ["-1" "zz" "1\n"]]
           [["TYPE_BOOL"] "^(true|false)$" ["true" "false"] ["yes" "TRUE" "true\n"]]]
          type types
          :let [tool    (map-tool type)
                conform (fn [k] (affordance/conform-args tool {:m {k "v"}}))]]
    (testing type
      (is (= {:type "object" :propertyNames {:pattern pattern} :additionalProperties {:type "string"}}
             (get-in tool [:json-schema :properties :m]))
          "the schema shows the rule")
      (doseq [k ok, spelling [k (keyword k)]]
        (is (= {:ok {:m {(keyword k) "v"}}} (conform spelling)) (pr-str spelling)))
      (doseq [k refused, spelling [k (keyword k)]]
        (is (answer/refused? (conform spelling)) (pr-str spelling)))))
  (testing "any text is a string key, and the schema has no rule to show"
    (let [tool (map-tool "TYPE_STRING")]
      (is (= {:type "object" :additionalProperties {:type "string"}}
             (get-in tool [:json-schema :properties :m])))
      (is (= {:ok {:m {:zz "v"}}} (affordance/conform-args tool {:m {"zz" "v"}}))))))

(deftest a-number-is-spelled-as-proto3-json-spells-it
  (testing "a double has three values JSON has no number for, and the schema shows them"
    (doseq [type ["TYPE_DOUBLE" "TYPE_FLOAT"]
            :let [tool (one-field-tool type)]]
      (is (= {:oneOf [{:type "number"} {:type "string" :enum ["NaN" "Infinity" "-Infinity"]}]}
             (get-in tool [:json-schema :properties :n])))
      (doseq [v ["NaN" "Infinity" "-Infinity"]]
        (is (= (str "{\"n\":\"" v "\"}")
               (:body (pinv/connect-request "http://h" {} (:ok (affordance/conform-args tool {:n v})))))
            "and each reaches the service by its name"))))
  (testing "text that is a JSON number is that number"
    (doseq [[type text n] [["TYPE_DOUBLE" "-1.5e3" -1500.0] ["TYPE_DOUBLE" "0" 0.0]
                           ["TYPE_INT32" "-12" -12] ["TYPE_UINT32" "12" 12]]]
      (is (= {:ok {:n n}} (affordance/conform-args (one-field-tool type) {:n text})))))
  (testing "text that is no JSON number is refused"
    (doseq [[types texts] {["TYPE_DOUBLE" "TYPE_FLOAT"]
                           ["+1.5" "+NaN" "nan" "1d" "0x1p3" " 5 " "5\n" ".5" "5." ""]
                           ["TYPE_INT32" "TYPE_UINT32" "TYPE_INT64" "TYPE_UINT64"]
                           ["+5" " 5" "5\n" "5.0" ""]}
            type types, text texts]
      (is (answer/refused? (affordance/conform-args (one-field-tool type) {:n text}))
          (str type " " (pr-str text))))))

(defn- layers
  "Messages M0 to M`n`, each holding the next one twice, the last a number."
  [n]
  (conj (mapv (fn [i]
                (let [next-name (str "M" (inc i))]
                  (message (str "M" i) [(holds "left" "TYPE_MESSAGE" next-name)
                                        (holds "right" "TYPE_MESSAGE" next-name)])))
              (range n))
        (message (str "M" n) [(field "n" "TYPE_INT32")])))

(deftest a-schema-is-as-small-as-its-messages
  (let [layered (fn [n]
                  (one-tool (apply with-messages
                                   (small-image [(holds "top" "TYPE_MESSAGE" "M0")] [{:name "Do"}])
                                   (layers n))))]
    (testing "thirty layers are 2^31 messages when each is written where it is held"
      (let [tool (layered 30)]
        (is (= 30 (count (get-in tool [:json-schema :$defs]))) "each held twice, defined once")
        (is (= {:$ref "#/$defs/p.v1.M2"} (get-in tool [:json-schema :$defs :p.v1.M1 :properties :left])))
        (is (answer/ok? (affordance/conform-args tool {:top {:left {:right {:left {}}}}})))
        (is (answer/refused? (affordance/conform-args tool {:top {:left {:right {:nope 1}}}})))))
    (testing "a small one needs no reference, which some model APIs do not follow"
      (is (not (contains? (:json-schema (layered 3)) :$defs))))))

(deftest a-message-that-reaches-itself-ends
  (doseq [[how image]
          {"through another"
           (with-messages (small-image [(holds "a" "TYPE_MESSAGE" "A")] [{:name "Do"}])
             (message "A" [(holds "b" "TYPE_MESSAGE" "B")])
             (message "B" [(holds "a" "TYPE_MESSAGE" "A") (field "n" "TYPE_INT32")]))
           "through a group"
           (with-messages (small-image [(holds "a" "TYPE_MESSAGE" "A")] [{:name "Do"}])
             (message "A" [(holds "b" "TYPE_GROUP" "B")])
             (message "B" [(holds "a" "TYPE_MESSAGE" "A") (field "n" "TYPE_INT32")]))
           "through the values of a map"
           (with-messages (small-image [(holds "a" "TYPE_MESSAGE" "A")] [{:name "Do"}])
             (message "A" [(holds "b" "TYPE_MESSAGE" "A.BEntry" {"label" "LABEL_REPEATED"})]
                      {"nestedType" [(message "BEntry" [(field "key" "TYPE_STRING")
                                                        (holds "value" "TYPE_MESSAGE" "B")]
                                              {"options" {"mapEntry" true}})]})
             (message "B" [(holds "a" "TYPE_MESSAGE" "A") (field "n" "TYPE_INT32")]))}]
    (let [tool (one-tool image)
          at   (if (= "through the values of a map" how) (fn [b] {:k b}) identity)]
      (is (= #{:p.v1.A :p.v1.B} (set (keys (get-in tool [:json-schema :$defs])))) how)
      (is (answer/ok? (affordance/conform-args tool {:a {:b (at {:a {:b (at {:n 1})}})}})) how)
      (is (answer/refused? (affordance/conform-args tool {:a {:b (at {:a {:b (at {:n "x"})}})}})) how))))

(deftest a-request-is-a-json-object
  (testing "Empty takes no argument, Struct takes any"
    (let [tool (one-tool (small-image [] [{:name "Do" :request ".google.protobuf.Empty"}] (wkt "Empty" [])))]
      (is (answer/ok? (affordance/conform-args tool {})))
      (is (answer/refused? (affordance/conform-args tool {:x 1}))))
    (let [tool (one-tool (small-image [] [{:name "Do" :request ".google.protobuf.Struct"}]
                                      (wkt "Struct" [(field "fields" "TYPE_MESSAGE")])))]
      (is (= {:ok {:x 1}} (affordance/conform-args tool {:x 1})))))
  (testing "a wrapper is a bare scalar in JSON, which no tool can take"
    (is (= :protobuf/request-not-an-object
           (get-in (one-tool (small-image [] [{:name "Do" :request ".google.protobuf.StringValue"}]
                                          (wkt "StringValue" [(field "value" "TYPE_STRING")])))
                   [:error :type])))))

(deftest what-is-no-image-is-refused-as-such
  (doseq [x [nil "image.json" {} {"nope" 1}]]
    (is (= :protobuf/not-an-image (get-in (pb/derive-tools x {}) [:error :type])) (pr-str x)))
  (is (= (tools-of) (pb/derive-tools (:ok (pb/image image)) {:prefix prefix :base-url base-placeholder}))
      "an index already made from an image serves as well"))

(deftest a-name-clash-names-its-methods
  (is (= {:names ["same"] :methods ["p.v1.S/A" "p.v1.S/B"]}
         (get-in (pb/derive-tools (small-image [] [{:name "A" :option {"name" "same"}}
                                                   {:name "B" :option {"name" "same"}}
                                                   {:name "C"}])
                                  {})
                 [:error :data]))
      "methods that share the first 64 characters of their names clash as well")
  (let [long-name (apply str (repeat 64 "a"))
        r (pb/derive-tools (small-image [] [{:name (str long-name "1")} {:name (str long-name "2")}]) {})]
    (is (= :protobuf/name-clash (get-in r [:error :type])))
    (is (str/includes? (get-in r [:error :message]) "set the name"))))

(deftest a-prefix-may-be-a-keyword
  (is (= :shop/p_v1_S_Do (:id (one-tool (small-image [] [{:name "Do"}]) {:prefix :shop})))))

(deftest a-refused-install-registers-nothing
  (core/reset-registry!)
  (let [image (small-image [] [{:name "A"} {:name "B"}])]
    (is (answer/refused? (pb/install! image {:base-url base-placeholder
                                             :expose {"p.v1.S/B" {:title 5}}})))
    (is (= {:tools []} (select-keys (:ok (core/rpc {:op :manifest :actor "x" :scopes [:admin]})) [:tools]))))
  (core/reset-registry!))

(deftest a-handler-throws-or-answers-as-any-tool-does
  (let [call (fn [handler]
               (pinv/call (one-tool (small-image [] [{:name "Do"}]) {:handlers {"p.v1.S/Do" handler}})
                          {} {:actor "x" :scopes #{:write}}))]
    (is (= {:type :shop/closed :message "come back at nine" :data {:opens 9}}
           (:error (call (fn [_ _] (throw (ex-info "come back at nine" {:autonomous/error :shop/closed :opens 9})))))))
    (is (= :tool-threw (get-in (call (fn [_ _] (throw (ex-info "boom" {})))) [:error :type])))
    (is (= :shop/sold-out
           (get-in (call (fn [_ _] (answer/complete (answer/refusal :shop/sold-out "none left")))) [:error :type])))
    (is (= {:ok {:error "a field of the response"}} (call (fn [_ _] {:error "a field of the response"}))))))

(deftest a-page-that-is-not-json-is-no-answer
  (let [m {:name "p.v1.S/Do"}
        type-of (fn [status ct body]
                  (get-in (pinv/http-answer m {:status status :headers {"content-type" ct} :body body}) [:error :type]))]
    (is (= :protobuf/bad-response (type-of 200 "text/html" "<html>log in</html>")))
    (is (= :protobuf/bad-response (type-of 200 "application/json" "{oops")))
    (is (= :protobuf/server-error (type-of 502 "text/html" "<html>bad gateway</html>")))
    (is (= {:ok {}} (pinv/http-answer m {:status 200 :headers {"content-type" "application/json"} :body "{}"})))))
