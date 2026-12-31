# Protobuf services as agent tools

`autonomous.protobuf` turns the unary methods of a protobuf service into agent
tools. Build a buf image, then either annotate a method with the
`autonomous.v1.tool` option or name it in `:expose`, which leaves the `.proto`
file as it is. No other method becomes a tool.

```clojure
(require '[autonomous.protobuf :as protobuf]
         '[autonomous.protobuf.invoke :as pinv]
         '[clojure.data.json :as json])

;; buf build -o image.json: a FileDescriptorSet as JSON data, string keys
(def image (json/read-str (slurp "image.json")))

(protobuf/install! image
  {:prefix    "widgets"                            ; tool ids widgets/<name>
   :base-url  "https://widgets.example"            ; required unless :handlers
   :principal (pinv/bearer (fn [grant] (token-for (:actor grant))))})
;; => {:ok ["acme_widgets_v1_WidgetsService_GetWidget"]}
```

The annotation is declared in
[`proto/autonomous/v1/options.proto`](../proto/autonomous/v1/options.proto).
Copy that file into your proto tree under the same path, and import it:

```proto
import "autonomous/v1/options.proto";

service WidgetsService {
  // Fetch one widget by id.
  rpc GetWidget(GetWidgetRequest) returns (GetWidgetResponse) {
    option (autonomous.v1.tool) = {
      expose: true
      description: "Fetch one widget by id"
      scopes: ["widgets/read"]
      read_only: true
      idempotent: true
    };
  }
}
```

## How it works

| Step | Namespace | Pure? |
|------|-----------|-------|
| Read a FileDescriptorSet as JSON data into an index | `autonomous.protobuf.descriptor` | yes |
| Say each scalar and well-known type in JSON Schema and malli | `autonomous.protobuf.leaf` | yes |
| Read a message descriptor once, into Shapes | `autonomous.protobuf.shape` | yes |
| Turn the Shapes into JSON Schema and malli | `autonomous.protobuf.schema` | yes |
| Turn the methods you opt into into tool specs | `autonomous.protobuf.derive` | yes |
| encode args, call the handler or Connect over HTTP, decode the Answer | `autonomous.protobuf.invoke` | HTTP only |
| Facade: `derive-tools`, `surface`, `install!`, `register!` | `autonomous.protobuf` | yes |

- **Input is a FileDescriptorSet as JSON data**, string keys, exactly as
  `buf build -o image.json` writes it. The method option arrives as the
  extension key `"[autonomous.v1.tool]"`.
- **Opt-in only.** A method is a tool when its option says `expose: true`, or
  when `opts :expose` names it (`"pkg.Service/Method"`). Nothing else is
  exposed. An `:expose` name the image does not declare is refused
  (`:protobuf/unknown-method`).
- **Streaming methods are refused by name**, never dropped silently:
  `:protobuf/streaming-method`, carrying `:streaming :client-streaming` or
  `:server-streaming`.
- **Colliding tool names are refused** (`:protobuf/name-clash`). A tool is named
  after its method, `pkg_Service_Method`, cut at the 64 characters a tool name
  may have. Set `name` in the option or in the `:expose` entry for a name that
  reads better, or when two long names are cut to the same one.
- **Description:** the option's `description`, else `:description` of the
  method's `:expose` entry, else the method's leading comment. None of the three
  is `:protobuf/no-description`.
- **Scopes:** the option's `scopes`, else `:scopes` (or `:scope`) of the method's
  `:expose` entry, else `[:read]` for a `read_only` method and `[:write]` for any
  other.
- **Input schema:** the request message as JSON Schema (`type object`,
  `properties` by `jsonName`, `additionalProperties false`) and as the malli
  form that validates the same arguments. No property is required: proto3 has
  no required field and an absent scalar reads as its default.
  - Scalars follow proto3 JSON. `bytes` is a base64 string, enums are their
    value names. An arm of a `oneof` is set or absent, never null.
  - Integers say their range in the schema. An `int64` is a number from
    -9223372036854775808 to 9223372036854775807. A `uint64` is a number from 0
    to 18446744073709551615. Both may also be sent as decimal text, such as
    `"12"`, which reaches the service unchanged. The spelling of the text is
    checked, its size is not.
  - `float` and `double` take a number, or one of the texts `"NaN"`,
    `"Infinity"` and `"-Infinity"`.
  - Nested messages, `repeated` fields and `map` fields are supported; a
    `oneof` admits at most one arm; `proto3 optional` is optional.
  - A `map` key is spelled as its key type. An integer key is digits, with a
    leading `-` allowed when the type is signed. A `bool` key is `true` or
    `false`. The schema shows the rule as `propertyNames`. A `string` key is
    any text.
  - Well-known types keep their JSON form: `Timestamp` and `Duration` strings,
    `Struct`/`Value`/`ListValue` any JSON value, the wrappers their scalar,
    `Empty`, `FieldMask`, `Any` with its `@type`.
  - The request itself must be a JSON object. A method that takes a wrapper such
    as `StringValue` is refused (`:protobuf/request-not-an-object`).
  - Several model APIs refuse `allOf`, `anyOf` and `oneOf` at the root of a
    tool's schema, so a `oneof` of the request message is said in the schema's
    description. The runtime still refuses a second arm.
  - A recursive message terminates through `$defs` and `$ref` (malli: a
    `:schema` registry of `autonomous.protobuf/<name>` and `:ref`). A schema
    that would write more than 64 messages also defines once every message
    that several fields hold.
  - Field comments become the property descriptions.
- **Invocation**, chosen by the tool's client options:
  - *in process*: `:handlers {"pkg.Service/Method" (fn [request-map grant] response-map)}`. What it
    throws becomes a refusal as for any other tool; `:autonomous/error` in the
    ex-data names the type;
  - *Connect unary over HTTP*: `POST {base-url}/{pkg.Service}/{Method}`,
    `content-type application/json`, `connect-protocol-version: 1`, the body
    keyed by `jsonName`. An error body `{code message details}` becomes a
    refusal typed `:protobuf/<code>`; a 2xx that is not JSON is
    `:protobuf/bad-response`; a transport failure is `:protobuf/unreachable`.
- **Identity port:** `:principal (fn [grant request] request)`. Two helpers
  ship with it: `pinv/bearer` and `pinv/persona-headers`.
- **HTTP port:** `:http (fn [request] response)`, default
  `autonomous.openapi.http/request!`. Pass a stub in tests or a client with
  mTLS or a proxy in a cluster. A transport failure returns `{:error e}`
  instead of throwing.
- **SPI registration:** `register!` (also run when the namespace loads)
  installs the Source under `:protobuf/descriptor-set` and the Codec under
  `:protobuf/method` through `autonomous.spi/register-adapter!`, so
  `derive-surface` answers a Surface for a descriptor image and `invoke-kind`
  runs a derived tool.

## Fixtures

`bridge/test/fixtures/protobuf/` holds a small annotated `.proto` tree and
the `image.json` `buf build -o image.json` wrote from it (the tree carries a
copy of `proto/autonomous/v1/options.proto` so it builds standalone).
`autonomous.protobuf-test` runs against that real image, plus one end-to-end
call over a real local http-kit server speaking Connect JSON.
