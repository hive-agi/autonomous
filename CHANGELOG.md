# Changelog

## Unreleased

### Breaking changes

MCP
- A client that negotiated `2024-11-05` or `2025-03-26` no longer gets `outputSchema` in `tools/list` nor `structuredContent` in the result of a tool call: those revisions define neither. The value stays in the text content. From `2025-06-18` on nothing changes.
- A request is refused with `-32600` when its id is no string or number, when its method starts with `rpc.`, and when its `params` are no object or array. `"params": null` still counts as none.
- When the id cannot be read, the answer carries `"id": null`, also in the body of an HTTP 404.
- A refused `initialize` gets no `Mcp-Session-Id`, and no session is kept for it.
- `autonomous.mcp.protocol/error` takes a propolis error kind, such as `:jsonrpc/invalid-params`. `error-codes` is removed.

### New

- `autonomous_run`: an agent sends a small Clojure program instead of many single calls. It runs in a WebAssembly guest, under budgets, and each call it makes is the agent's own. Off without `--sandbox-guest` ([doc/sandbox.md](doc/sandbox.md)).
- `example/protocol-go`: a runtime of the autonomous protocol in Go, with the standard library only.

## 0.4.0

### Breaking changes

Approval
- A `require-approval` tool refuses a call with `:approval-unshowable`, before anybody is asked, when an approval request cannot show the whole call: a list of more than 10000 items, values nested more than 128 deep, two keys or set items with the same text, text with half a character, or an object that is not data (a function, a pattern, a byte array, an exception).

Calls and results
- An async result belongs to the actor who made the call, from any session. Without an actor it belongs to the session, for a caller that names no actor either. What a call with neither left is collected only by a caller with neither. An empty name is no name.
- At most 1000 async results are kept. When there is no room, a caller that holds more than its share loses its own oldest one first.
- A refusal of an unknown tool or resource names only those the caller may see.
- A lease goes by the `readOnlyHint` that agents are told, also when a tool's `:annotations` set it.
- A scope keeps its namespace in manifests and refusals: `billing/write`, not `write`.
- A message nested more than 128 deep is refused on every way in.
- An exception inside a value is `{:class :message :data}`; it was one string. This holds for every value that crosses a bridge. One whose data nests more than 128 deep is still text.
- Text that leaves a runtime is whole characters: half a surrogate pair becomes U+FFFD.
- A runtime whose id another one takes over is told so (`:ws/replaced`) and does not dial again.

Journal
- `:redact` paths of `journal-calls!` compare keys by name in the journal: `[:token]` also masks `"token"` and `:user/token`. `redact-output`, `redact-refusal` and the arguments shown for approval still compare keys exactly, so `[[:id]]` leaves `:owner/id` alone there.
- `:redact` paths into the arguments also mask arguments echoed under `input` or `args` in an answer or in a refusal's data. Paths that start with `:error` mask inside the refusal.
- A refusal kept with `:errors?` is bounded, and marked with `:error/truncated?` when cut. The size bound also covers map entries, map keys, the total size and the depth. A key that is cut loses its value too, and a list of more than 10000 items is marked as cut.
- The replay of a specified machine answers `:incomplete` for an entry that was cut or masked anywhere. It used to answer `:tested` or `:failed`, or throw.

bb-mcp
- The namespace `autonomous.bb-mcp.host` is removed, with `mounted`, `MountedTransport`, `->listed`, `with-tools`, `with-list-changed` and `default-watch-ms` (now `autonomous.bb-mcp.mount/default-watch-ms`). Use `autonomous.bb-mcp.mount/serve!`, or name `autonomous.bb-mcp.main/init!` in `BB_MCP_EXTENSIONS`.
- `autonomous.bb-mcp.mount/owner` and `mount/call` are removed.
- The start waits for the first look at the apps. A new app is listed within about two seconds.

Acceptance plans
- `autonomous.acceptance.binding/new-form-markers` holds `"new"` and `:new` instead of the former non-English marker. `nil` and `:form/new` stay. An app that sends another marker names it in `:new-form-markers` (ctx of `resolve-binding`) or `:app/new-form-markers` (a workflow's app).
- A string, keyword or symbol that is no known marker is refused with `:contradictory-binding` for every effect. A `:read` binding used to accept it.
- The authority's id in plans and pins is `:authority/contract`. Stored plans and receipts with the former id differ from new ones.

Examples and fixtures
- All example documents and names are replaced by invented ones.
- The simulator example speaks to an invented control plane, so it no longer works with the 0.3.x routes.
  - Tools: the instant-payment tool is now `sim_transfer_pay`, the payment-slip tool is now `sim_slip_pay`. `sim_state` keeps its name.
  - Tool ids: `:sim.transfer/pay` and `:sim.slip/pay`.
  - Routes: `/bench/transfers/{transferId}/settle`, `/bench/slips/{slipNumber}/settle` and `/bench/ledger`.
  - Arguments of `sim_transfer_pay`: `transferId`, `amount`, `senderName` (1 to 80 characters), `senderRef` (1 to 16 of A-Z, 0-9 and `-`). `senderRef` replaces the old payer number.
  - Arguments of `sim_slip_pay`: `slipNumber`, `received`.
  - The var for the slip number's schema is now `sim.control/slip-number`.
  - `sim.control/forbidden-segments` is now `wipe`, `funds`, `outage`.
  - `sim.persona`: the providers are `301`/`Silver` and `silver-sim`/`SilverSim`; the money tools are `payment_createTransfer` and `payment_createSlip`.
  - The documented port-forward is `17400:7400`.
- The replay preview addon's default workflow uses the persona `:librarian` and the dispatches `:svc/submit` and `:svc/remove`.
- The deps.edn aliases of the three acceptance suites are now `:shelf-denial-test`, `:shelf-writer-view-test` and `:shelf-denial-model-test`. The artifact test alias is gone; that suite runs with the unit tests. The environment variables that named outside documents are gone.

### New

Any language
- The autonomous protocol, version 1: one JSON request in, one JSON answer out, over HTTP or a websocket ([doc/protocol.md](doc/protocol.md)), with a JSON Schema of every message.
- SDKs for JavaScript and Python, one file each, without dependencies; only dialing a bridge from Python needs `websockets` ([sdk/README.md](sdk/README.md)).
- `autonomous conformance` (`bb conformance`) judges a runtime in any language through `--url`, `--ws` or `--port`.
- The bridge calls an app at `--url`, with a bearer token from `--token-env`. `autonomous.ring.protocol` serves that endpoint from Ring.
- `autonomous.protobuf`: a protobuf service's unary methods as agent tools ([doc/protobuf.md](doc/protobuf.md)).

re-frame
- `autonomous.re-frame/start!` and `autonomous.re-frame2/start!`: one call makes an app operable by agents.
- `autonomous.ws/keep-connected!` keeps one connection across hot reloads.

Approval and journal
- The terminal prompt says that its text is not whole when it left characters out.
- `journal/redact-exact`, `journal/marked?`, `max-detail-nodes`, `max-detail-text`, `max-detail-depth`; `wire/exception-data`.

bb-mcp
- `autonomous.bb-mcp.main/init!`, `autonomous.bb-mcp.mount/serve!`, `with-gone` and `max-gone`, and the namespace `autonomous.bb-mcp.call-log`. Calls of app tools are not written to bb-mcp's log.

Acceptance plans
- `:new-form-markers`, `:app/new-form-markers`, `binding/unknown-marker?`.

Bridge
- The HTTP bridge names the protocol revision that the remote answered (`session/agreed-revision`). `protocol-headers` takes a session id, as before, or `{:id :revision}`.
- An app that goes down is reported once on stderr.

### Fixed

- A request or an answer longer than a websocket frame (4 MiB of UTF-8) is refused to its own caller; the connection and the other calls go on. Request bodies over HTTP are measured in bytes.
- An async result waits ten minutes from its end, not from the start of its call.
- A JSON value that is no message is answered with `-32600`, and the MCP server reads on.
- A body or frame with a second JSON value after the first is refused.
- A change of an app's tools is noticed also when its version stays the same.
- A request over plain HTTP is HTTP/1.1, so a server that ignores an upgrade offer no longer breaks the next call.
- A flat `:token-env` on an `:http` target works.
- `autonomous.ws` dials again after a refusal without waiting for the socket to close, and says nothing after `disconnect!`.
