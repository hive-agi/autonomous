# The autonomous protocol, version 1

MCP lets an agent use a server. ACP lets an editor use an agent. A2A lets an
agent use another agent. The autonomous protocol lets an **agent operate a
running application**: a browser tab, a mobile app, a backend, a CLI, a game,
in any language.

It is small on purpose. An application implements one function, a JSON
Request in and a JSON Answer out, and puts it behind an HTTP endpoint or a
websocket. The **bridge** does the rest: it speaks MCP to agents,
authenticates them, stamps who is asking on each request, keeps the ledger,
asks people for approval and joins many applications into one fleet.

```
 agent ──MCP──▶ bridge ──autonomous protocol──▶ your application
```

| you have | you need |
|---|---|
| JavaScript or TypeScript, front or back | [`sdk/js`](../sdk/js/README.md) |
| Python (WSGI, ASGI, a script, a worker) | [`sdk/python`](../sdk/python/README.md) |
| Clojure, ClojureScript, babashka | `autonomous.core`, which speaks it already; [re-frame](re-frame.md) apps call one function |
| Rust, C, Go, Zig | [`libautonomous`](cabi.md), or this page |
| a service with an OpenAPI or a protobuf description | nothing to write: [OpenAPI](openapi.md), [Protobuf](protobuf.md) |
| any other language | this page: about 200 lines for level core, 800 for everything on it, and a suite that says when you are done |

The words MUST, MUST NOT, SHOULD and MAY are used as in RFC 2119.
[`schema.json`](../resources/autonomous/protocol/v1/schema.json) is the JSON
Schema (2020-12) of every message, for validators and code generators.

## In five minutes

An application in any language, served over HTTP:

1. Accept `POST /autonomous` with a JSON body. Check the bearer token.
2. Switch on `op`:
   - `ping`: answer `{"ok": {"pong": true, "protocol": 1, "version": 1}}`
   - `manifest`: answer the tools you declare
   - `call`: check the scopes, validate the arguments, run the tool, answer
     `{"ok": <result>}`
   - anything else: answer `{"error": {"type": "unknown-op", "message": ".."}}`
3. Point the bridge at it, and an MCP client at the bridge:

   ```sh
   export SHOP_TOKEN=...                       # the secret your endpoint checks
   bb serve --url https://shop.example/autonomous --token-env SHOP_TOKEN
   ```

4. Prove it:

   ```sh
   bb conformance --url http://localhost:3000/autonomous --token-env SHOP_TOKEN
   ```

## Messages

Messages are JSON values in UTF-8. Names are case-sensitive and written
exactly as on this page, hyphens and slashes included (`input-schema`,
`run/task-id`).

Numbers are JSON numbers, and many readers keep only a double: an integer
beyond 2^53 loses its last digits in JavaScript. Declare such a value as a
string.

Text is whole characters. A surrogate without its other half has no UTF-8
form: a sender MUST escape it or put U+FFFD in its place, and SHOULD cut a
long text between characters.

A receiver MAY refuse a message whose arrays and objects nest more than 128
deep, as it refuses text that is not JSON. The bridge does. An answer too deep
costs its own call and nothing else: the caller gets an `error`, and other
requests on the same connection are answered as if it had not been there.

A receiver MUST ignore a field it does not know. A sender MUST NOT rely on
one being understood. That is how version 1 grows.

### Request

An object with a string `op`, and with these fields on every op:

| field | |
|---|---|
| `actor` | who is asking, a string. The bridge authenticated them. Absent or null: anonymous |
| `scopes` | what they may do, an array of strings. Absent: `["read"]` |
| `session` | the agent's session on the bridge, a string or null |

The bridge sets all three; the agent cannot. A runtime therefore trusts them
exactly as far as it trusts the connection ([Security](#security)).

### Answer

An object with **exactly one** of:

| | |
|---|---|
| `{"ok": value}` | it was done. `value` is any JSON value, `null` included |
| `{"pending": id}` | it is being done. Ask again with `poll` and this string |
| `{"error": {"type", "message", "data"?}}` | it was not done, or it failed |

`message` is read by the agent. It SHOULD say what to change: "sku must be a
string", not "bad input". `data` is optional and holds whatever helps.
A runtime MUST NOT put a stack trace or a secret in either.

`type` is read by code. The protocol's own types:

| type | when |
|---|---|
| `unknown-op` | the runtime does not implement this `op` |
| `bad-request` | the Request is malformed: no `tool` in a `call`, not an object |
| `unknown-tool`, `unknown-resource` | no such name is declared |
| `invalid-args` | the arguments do not satisfy `input-schema` |
| `forbidden` | the scopes do not cover what the tool or resource needs |
| `leased` | another actor holds the write lease |
| `tool-threw` | the tool failed unexpectedly |
| `unknown-pending` | no such pending id, or its answer is gone: collected, expired, or dropped to make room |
| `not-owner` | the pending answer belongs to another actor |

An application refuses with types of its own, which SHOULD carry a namespace:
`shop/out-of-stock`.

Every Request gets an Answer. A failure of the runtime is an `error` answer
too, never a dropped connection or a missing reply.

Requests come from several agents at once. A runtime MUST be safe when the
next one arrives before the last is answered.

## Operations

Version 1 has five levels. **core** is REQUIRED. The others are optional, each
as a whole; a runtime answers `unknown-op` to the operations it leaves out,
and agents still have everything else.

| level | operations | gives the agent |
|---|---|---|
| core | `ping`, `manifest`, `call` | the application's tools |
| resources | `read` | what the application shows, by URI |
| async | `poll` | tools that take longer than a request should |
| journal | `journal` | what happened: its own calls, other agents', the human's |
| lease | `lease`, `release` | several steps without another agent in between |

`trace`, `trace-mark` and `trace-config` are the telemetry extension
([telemetry](telemetry.md)). They are in the schema and outside conformance.

### ping

```json
{"op": "ping"}
{"ok": {"pong": true, "protocol": 1, "version": 3}}
```

`protocol` is the protocol's version, the integer `1`. `version` is an
integer, the same one as in the manifest. It MUST change whenever the
manifest does while the runtime lives; counting registrations is enough. A
new build may start again at the same number: the bridge compares the tools
of the manifests it reads as well, and tells agents when they differ.

### manifest

```json
{"op": "manifest", "actor": "ada", "scopes": ["read"]}
{"ok": {"protocol": 1, "version": 3,
        "app": {"name": "shop", "description": "A small shop. ..", "version": "2.4.0"},
        "tools": [{"name": "cart_add",
                   "description": "Put one item in the cart.",
                   "input-schema": {"type": "object",
                                    "properties": {"sku": {"type": "string"}},
                                    "required": ["sku"]},
                   "annotations": {"readOnlyHint": false},
                   "scopes": ["write"]}],
        "resources": [{"uri": "shop://cart", "name": "cart",
                       "description": "The cart as JSON", "mime": "application/json"}]}}
```

- The manifest MUST list only what the request's scopes allow. A refusal
  MUST NOT name the rest either: `unknown-tool` may list the tools there
  are, but only those the caller would see here.
- `name` MUST match `[A-Za-z0-9_-]{1,64}` and be unique in the application.
- `input-schema` is a JSON Schema whose `type` is `object`. Optional:
  `output-schema`, `title`, `annotations` (MCP tool annotations), and
  `scopes`, which MUST be there when the tool needs others than the default
  below.
- An agent believes the schema it is shown. A runtime that cannot check one
  of its keywords SHOULD refuse the tool when it is declared, not ignore the
  keyword when it is called.
- `app.description` and each tool's `description` are what an agent knows of
  the application. Say what a tool changes, and when to use it.

**Scopes.** A tool needs every scope in its `scopes`. A request whose
`scopes` are `[]` has none; only one that leaves them out may read. `read` and `write` are
the two that everyone knows; an application adds its own (`shop/refund`).
`admin` in a request covers every scope. A tool that names none needs `write`,
unless its annotations say `readOnlyHint: true`, and then `read`. A resource
that names none needs `read`. Scopes say **who** may call a tool. Whether it
changes anything is what `readOnlyHint` says, and a [lease](#lease-and-release)
goes by that alone.

### call

```json
{"op": "call", "tool": "cart_add", "args": {"sku": "mug-01"}, "actor": "ada", "scopes": ["read", "write"]}
{"ok": {"items": 1}}
```

The runtime checks in this order, and the first that fails is the answer:

1. the tool is declared, else `unknown-tool`
2. the scopes cover it, else `forbidden`
3. no other actor holds the lease, else `leased` (level lease; a tool whose
   annotations say `readOnlyHint: true` is never held up)
4. the arguments satisfy `input-schema`, else `invalid-args`, and the tool
   MUST NOT run

Absent or null `args` are `{}`. The tool runs on behalf of `actor`, and the
application SHOULD be able to see who that is. A runtime MAY convert an
argument whose meaning is plain, such as `"3"` for an integer, and refuses it
otherwise.

`caller` is optional and says which step of which agent run issued the call:
`{"chat-point": {"run-id", "seq", "turn"}, "run/task-id", "run/attempt",
"trace/traceparent", "trace/tracestate"}`. A runtime MAY ignore it, and SHOULD
continue the W3C trace if it traces.

### read

```json
{"op": "read", "uri": "shop://cart", "scopes": ["read"]}
{"ok": {"uri": "shop://cart", "mime": "application/json", "value": {"items": 1}}}
```

`value` is the resource itself, any JSON value, not a string of JSON. The
scopes are checked as for a tool: `unknown-resource`, then `forbidden`. A
resource that fails to read is `tool-threw`.

### poll

A call MAY be answered `{"pending": "p-81"}` when the tool takes long. Which
calls are is the runtime's choice: by a flag on the tool, or, as the SDKs do,
when it has not answered within a few milliseconds. Then:

```json
{"op": "poll", "id": "p-81", "actor": "ada"}
{"pending": "p-81"}
{"ok": {"items": 1}}
```

- While it runs, the answer is the same `pending`. Then it is the tool's own
  answer, `ok` or `error`, once: a second poll finds `unknown-pending`.
- Only the actor who made the call may collect it, from any `session`. Anyone
  else gets `not-owner`, or `unknown-pending` from a runtime that prefers not
  to tell, and the answer stays for its owner. Scopes are not checked again.
- A call without an actor belongs to its `session`: only a poll that names no
  actor either, in that session, collects it. With no session either, only a
  poll that names neither does. An empty actor name counts as no name.
- A runtime SHOULD keep a settled answer for 10 minutes, counted from the end
  of the call, and MAY then drop it. A call that still runs is never dropped
  for its age. A runtime SHOULD bound how many it keeps; 1000 is a good
  number. To make room for a call it SHOULD drop from the caller who holds the
  most with that call counted, and from the one who makes it when others hold
  as many. Then whoever holds no more than an equal share, the bound divided
  by the callers there are, loses nothing to the calls of another. Only with
  more callers than the bound is there no such share, and the oldest answer
  goes.
- An application whose requests share no memory (one process per request,
  several replicas behind a balancer) MUST NOT answer `pending` unless every
  one of them can answer the poll. It answers when the tool is done.

### journal

```json
{"op": "journal", "since": 41, "limit": 100}
{"ok": {"seq": 43, "epoch": 1782000000000,
        "entries": [{"seq": 42, "at": 1782000001000, "kind": "autonomous/call",
                     "actor": "ada", "tool": "cart_add", "outcome": "ok", "ms": 3},
                    {"seq": 43, "at": 1782000002000, "kind": "shop/checkout", "actor": null}]}}
```

- Needs scope `read`, else `forbidden`.
- `seq` counts from 1 and never goes back while the runtime lives. `epoch`
  is when this life began: another epoch means the count started again. It and
  `at` are milliseconds since the Unix epoch.
- The answer holds entries after `since` (default 0, everything), oldest
  first, at most `limit` (default 100). The top-level `seq` is the newest there is, so a reader that
  is behind knows it.
- A runtime records every call as `autonomous/call` with its `tool`, `actor`
  and `outcome` (`ok`, `pending` or the error type), the ones it refused
  included. A call that was answered `pending` carries that id as `pending`,
  and `autonomous/settled` with the same `pending` and an `outcome` records
  its end. Leases are `autonomous/lease` and `autonomous/release`.
- Arguments and results MUST NOT be recorded unless the application asked for
  it: they may hold secrets, and every agent with `read` sees the journal.
- The application adds entries of its own, under a namespaced kind. What the
  human did is the most useful thing an agent can read here.
- Entries MAY be dropped, oldest first. 500 is a good number to keep.

### lease and release

```json
{"op": "lease", "ttl-ms": 30000, "actor": "ada", "scopes": ["read", "write"]}
{"ok": {"actor": "ada", "until": 1782000030000}}
```

While the lease lasts, a call by another actor to any tool is answered
`leased`, unless the tool's annotations say `readOnlyHint: true`. Its scopes do
not matter: a tool that needs only `read` and does not say that it changes
nothing is held up. Resources, the journal and polls never are. The holder
renews by asking again.

- Needs scope `write`, else `forbidden`. Held by another: `leased`, whose
  `data` MAY be the lease, `{"actor", "until"}`.
- Default 60 000 ms. A runtime grants at most 300 000 ms, so that an agent
  that died does not stop the others for long. Asked for more, it grants that.
- `release` gives it back and answers `{"ok": {"released": true}}`. It needs
  no scope. Releasing what one does not hold changes nothing, and the answer is
  the same.

## Transports

### HTTP: the bridge calls the application

For anything that serves requests. The application exposes one URL.

- The bridge sends `POST` with `content-type: application/json`, a Request as
  the body and `authorization: Bearer <token>`.
- The reply is `200` with an Answer as JSON, **for refusals too**: `404` is
  not how to say `unknown-tool`.
- Other statuses are about the HTTP exchange. The body is an `error` answer
  each time:

| status | when |
|---|---|
| 405 | not a `POST` |
| 403 | the request carries an `Origin` header, or comes from elsewhere to an endpoint with no token |
| 415 | the content type is not `application/json`; parameters such as `charset=utf-8` are fine |
| 401 | the bearer token is missing or wrong; the word `Bearer` is matched in any case |
| 413 | the body is larger than the endpoint accepts (4 MiB is a good limit) |
| 400 | the body is not exactly one JSON value |

This is also a good order to check in: nothing of the body is read for a
caller who may not send one. The error's `type` is `auth/unauthorized` with
401, `auth/forbidden` with 403 and `bad-request` with the others.

The endpoint MUST authenticate the bridge, MUST refuse an `Origin` header and
MUST refuse other content types. The last two keep a web page from reaching
it through a visitor's browser. See [Security](#security).

The bridge keeps connections open and uses them again. A server that closes
one after a reply MUST say so with `connection: close`, as every HTTP server
made for production does; Python's own `wsgiref` does not.

The bridge does not follow redirects and does not retry a call whose outcome
it does not know.

### Websocket: the application dials the bridge

For anything that cannot be called: a browser tab, a mobile or desktop app, a
worker behind NAT. The application connects to the bridge's `/autonomous/ws`
and stays connected.

One JSON object per text message:

```
app -> bridge   {"ws/type": "hello", "protocol": 1, "token": "aut_..",
                 "runtime/id": "tab-7f3a", "runtime/kind": "browser", "runtime/label": "Checkout"}
bridge -> app   {"ws/type": "welcome", "protocol": 1, "target": "shop", "runtime/id": "tab-7f3a"}
bridge -> app   {"ws/type": "request", "id": 12, "request": {"op": "ping"}}
app -> bridge   {"ws/type": "response", "id": 12, "answer": {"ok": {"pong": true, "protocol": 1, "version": 1}}}
bridge -> app   {"ws/type": "refused", "error": {"type": "auth/unauthorized", "message": ".."}}   then close
```

- `hello` comes first, within 10 seconds. `token` is a **runtime token**; the
  application it belongs to is the token's own, never something the
  application says.
- `runtime/id` matches `[A-Za-z0-9._-]{1,64}`. Keep it across redials, so that
  agents attached to this instance stay attached. When it is absent or does
  not match, the bridge picks one, and `welcome` says which.
- `protocol` MAY be left out, and then means `1`.
- Requests may overlap. Each is answered once, in any order, with its `id`.
- A frame holds at most 4 MiB of UTF-8, in either direction. A longer one
  closes the connection, and every request in flight on it is lost. A runtime
  SHOULD measure an answer first and send `tool-threw` in place of one too
  long. The bridge measures a request the same way: one too long is answered
  `bad-request` to its caller and not sent.
- The frame counts as a level of [nesting](#messages), and so does the answer
  in it. A runtime SHOULD send `tool-threw` in place of an answer that makes
  the frame too deep. The bridge refuses such a `response` to the caller whose
  `id` it names and keeps the connection. Any other frame that is too deep, or
  one without a readable `id`, is a `ws/bad-frame`.
- A frame the application does not know is ignored.
- The connection drops when networks do. Redial with exponential backoff and
  jitter (500 ms doubling to 30 s) and the same `runtime/id`.
- Stop after a `refused` frame that a redial would only repeat:

| `refused` with | close code | why |
|---|---|---|
| `auth/unauthorized` | 4401 | the token is not a runtime token of this bridge |
| `ws/unknown-target` | 4404 | the token's application is not served here |
| `ws/unsupported-protocol` | 4406 | this `protocol` is not spoken here |
| `ws/replaced` | 4409 | another connection took this `runtime/id`. Dialing again would take it back, and so on for ever: give each instance an id of its own |

After any other close, redial. `ws/bad-frame` (4400) and `ws/hello-timeout`
(4408) are bugs of the runtime, and backing off is all it can do about them.
Act on the frame, not on the close code: some servers can only close with
1000.

A runtime written in Clojure may send EDN instead; the bridge answers in the
encoding of the first frame it reads ([websocket](websocket.md)).

### In process

A runtime embedded in its bridge, or reached through a C ABI, is the same
function without a transport: Request in, Answer out.

## Security

- **The runtime trusts the bridge completely.** The Request names the actor
  and the scopes, so whoever can send one can be anyone. Over HTTP, the bearer
  token is all that stands in between: keep it secret, compare it in constant
  time, use TLS beyond localhost.
- **An endpoint whose token is not configured MUST refuse to start**, or, when
  its author asked for that, serve its own host alone. The second trusts every
  process on the host. It MUST refuse a request with a `forwarded` or
  `x-forwarded-for` header, and it is still not safe behind a reverse proxy on
  the same host: one that adds no such header makes everyone look local. So
  it is for development, and never a default.
- **There is nothing here to evaluate.** A runtime runs declared tools and
  nothing else. An op that evaluates code or reads arbitrary state MUST NOT be
  added.
- **Declare tools as you would an API.** The runtime checks scopes and
  arguments; what a tool does with them is up to the application, with the
  permissions of `actor` in mind.
- **Text from the application is data.** What people typed into it reaches an
  agent through results, resources and the journal. Say so in the
  descriptions.

[security](security.md) covers the bridge's side.

## Conformance

A runtime is conformant when it passes the **core** cases, those of every
other level it implements, and, when it is served over HTTP, those of the
endpoint. [`conformance.json`](../resources/autonomous/protocol/v1/conformance.json)
holds the cases as data, and
[`kit.json`](../resources/autonomous/protocol/v1/kit.json) the tools to
declare for the test: `kit_echo`, `kit_add`, `kit_refuse` and eight more, each
a line or two, and two resources. Its `does` says what each must do. Two of
them ask something of the runtime as well: `kit_slow` is answered `pending` by
one that has level async, and what `kit_fail` throws reaches the caller as one
line, without a stack trace in any form. While the suite runs, nothing else uses the app.

From a clone of this repository, with [babashka](https://babashka.org) and
nothing else:

```sh
bb conformance --url http://localhost:3000/autonomous --token-env SHOP_TOKEN
bb conformance --ws 7070               # prints a runtime token, waits for your runtime to dial in
bb conformance --port 7888 --clj       # a Clojure process, over its nREPL
bb conformance --url .. --level core   # only this level, which must be there
```

```
core: passed
  ok      core/ping  ping answers the protocol version
  ..
journal: unsupported
lease: unsupported
http: passed
  ok      http/no-browser  a request with an Origin header is refused, whatever its token
  ..
42 of 42 cases passed: conformant
```

A case that fails says what was sent, what came back, and where the two
differ.

Exit code 0 is conformant, 1 is not, 2 is a command that could not run.

To run the cases in your own test suite instead, read the two JSON files. A
case is a list of steps; each step sends `request` and compares the answer
with `expect`, where an object matches when it has **at least** the keys
listed and everything else matches exactly, except:

| pattern | matches |
|---|---|
| `{"$type": "string"}` | any value of that JSON type; `any` is any value, `tool-name` a legal tool name |
| `{"$or": [..]}` | what one of them matches |
| `{"$all": [..]}` | what every one of them matches |
| `{"$has": [..]}` | an array holding a match for each |
| `{"$lacks": [..]}` | an array holding a match for none |
| `{"$each": p}` | an array whose elements all match `p` |
| `{"$distinct": "name"}` | an array of objects, no two with the same `name` |
| `{"$nowhere": "text"}` | a value with `text` in no string and no key, at any depth |
| `{"$without": p}` | a value in which nothing, at any depth, matches `p` |
| `{"$near": [m, n]}` | a number at most `n` away from `m` |
| `{"$ascending": "seq"}` | an array of objects whose numbers under `seq` grow from each to the next |
| `{"$count": [m, n]}` | an array of at least `m` and at most `n` elements |
| `{"$unlike": "regex"}` | a value in which no string and no key, at any depth, holds a match |
| `{"$get": "name"}` | what an earlier step bound |

`bind` keeps a part of the answer by path, `within-ms` repeats the step until
it matches, `times` sends it that often, and `bare` sends the request exactly as written; otherwise
`actor` and `scopes` are filled in. A level whose `probe` is answered
`unknown-op` is unsupported, and its cases are skipped. So is a case whose
`needs` names a level that is.

### What the suite cannot see

It asks over the wire, for a few seconds. These rules are the runtime's own to
test:

- `version` changes when a tool comes, goes or changes;
- a request that is too large is a 413, and a token is compared in constant
  time;
- an endpoint without a token refuses another host (the suite sees this only
  when it runs without `--token-env`, and then by a forwarded request);
- a settled answer waits 10 minutes, and a call that runs longer than that is
  still collected;
- the websocket's side of things: the same `runtime/id` when redialing,
  backing off, stopping for good when told to, and an answer too long for a
  frame;
- no secret and no stack trace in a message.

## Versions

`protocol` is one integer. Fields, ops, levels and error types may be added to
version 1, because receivers ignore what they do not know and answer
`unknown-op` to an op they lack. Anything else is version 2, and a bridge that
speaks it will still speak this one.
