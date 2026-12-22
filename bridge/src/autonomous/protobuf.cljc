(ns autonomous.protobuf
  "The :protobuf Source: agent tools from a protobuf service, with no change
   to the service. Opt-in: only the methods an author annotates with the
   autonomous.v1.tool option (or names in :expose) become tools.

     (def image (clojure.data.json/read-str (slurp \"image.json\")))

     (autonomous.protobuf/install! image
       {:prefix   \"widgets\"
        :base-url \"https://widgets.example\"}
       ) ; => {:ok [\"GetWidget\"]}

   The `image` is a FileDescriptorSet as JSON data (string keys), exactly as
   `buf build -o image.json` writes it. The method option arrives there as
   the extension key \"[autonomous.v1.tool]\" (proto/autonomous/v1/options.proto).

   Plain functions; the Source and Codec register with autonomous.spi
   through register-adapter! under :protobuf/descriptor-set and
   :protobuf/method, so derive-surface answers a Surface for a descriptor
   image and invoke-kind runs a derived tool."
  (:require [autonomous.core :as core]
            [autonomous.domain.affordance :as affordance]
            [autonomous.domain.answer :as answer]
            [autonomous.protobuf.derive :as derive]
            [autonomous.protobuf.descriptor :as descriptor]
            [autonomous.protobuf.invoke :as invoke]
            [autonomous.surface :as surface]
            [autonomous.spi :as spi]))

(def kind derive/kind)

(def source-kind derive/source-kind)

(defn derive-tools
  "L2 Pipeline: Ok [[id spec] ...] of the exposed methods of descriptor
   image `image`, or a refusal. See autonomous.protobuf.derive/derive-tools
   for opts."
  [image opts]
  (derive/derive-tools image opts))

(defn- empty-surface
  "L1 Promote: the initial Surface, with an explicit app or one named from
   :prefix."
  [{:keys [app prefix]}]
  {:app (or app {:name (or (some-> prefix name) "protobuf")})
   :tools {} :resources {} :interceptors []})

(defn- add-tool
  "L1 Promote: Ok of `surface` with compiled `tool` under its name, or a
   :name-clash refusal when a different tool holds that name."
  [surface {:keys [name] :as tool}]
  (let [other (get-in surface [:tools name])]
    (if (and other (not= (:id other) (:id tool)))
      (answer/refusal :name-clash (str "tool name " name " is derived twice"))
      (answer/ok (assoc-in surface [:tools name] tool)))))

(defn- add-tool-spec
  "L2 Pipeline: one fold step: compile tool spec [id spec] and add it."
  [surface [id spec]]
  (answer/bind (affordance/->tool id spec) #(add-tool surface %)))

(defn surface
  "L2 Pipeline: Ok Surface of the exposed methods, or the first refusal.
   opts as derive-tools, plus :app or :prefix naming the surface."
  [image opts]
  (answer/bind (derive-tools image opts)
               #(answer/reduce-answer add-tool-spec (empty-surface opts) %)))

(defn install!
  "L3 Boundary: register the exposed methods in this runtime. Answers Ok of
   the tool names, or the derivation refusal without registering anything."
  [image opts]
  (answer/bind (derive-tools image opts)
               #(answer/ok (mapv (fn [[id spec]] (core/reg-tool id spec)) %))))

(defn image
  "L3 Boundary: Ok of the descriptor index of `image` (a FileDescriptorSet
   as JSON data), or a :protobuf/not-an-image refusal."
  [image]
  (if (descriptor/file? image)
    (answer/ok (descriptor/index image))
    (answer/refusal :protobuf/not-an-image
                    "not a FileDescriptorSet: expected a map with a \"file\" array (buf build -o image.json)")))

(defn- derive-surface
  "L3 Source: the :protobuf/descriptor-set method body (autonomous.spi calls
   a Source derive with source and opts): Ok Surface of `image` with `opts`,
   or a refusal."
  [image opts]
  (surface image opts))

(defn register!
  "L3 Boundary: install the Source and the Codec on autonomous.spi through
   register-adapter! under :protobuf/descriptor-set and :protobuf/method.
   Answers Ok of the declaration, or its refusal. Idempotent: re-running
   replaces the two methods."
  []
  (spi/register-adapter! {:source-kind source-kind
                          :derive derive-surface
                          :kind kind
                          :codec invoke/codec
                          :invoke invoke/host}))

(def registered?
  "Whether loading this namespace installed the Source and Codec."
  (delay (register!)))

(register!)
