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
            :additionalProperties {:oneOf [{:type "integer"} {:type "string" :pattern "^-?[0-9]+$"}]}}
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
