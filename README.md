<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="doc/img/hero-dark.png">
    <img src="doc/img/hero-light.png" alt="autonomous" width="448">
  </picture>
</p>

<!-- hive-badges -->

[![staging-gate](https://github.com/hive-agi/autonomous/actions/workflows/staging-gate.yml/badge.svg)](https://github.com/hive-agi/autonomous/actions/workflows/staging-gate.yml)
[![release](https://github.com/hive-agi/autonomous/actions/workflows/release.yml/badge.svg)](https://github.com/hive-agi/autonomous/actions/workflows/release.yml)
[![Clojars Project](https://img.shields.io/clojars/v/io.github.hive-agi/autonomous.svg)](https://clojars.org/io.github.hive-agi/autonomous)
[![License: MIT + No Capture License 1.1](https://img.shields.io/badge/License-MITNC--1.1-blue.svg)](https://github.com/the-shop/mitnc/blob/v1.1/LICENSE)

<!-- /hive-badges -->

Make a running application agent-operable. The app declares, inside the
running program, what an agent may **do** (tools) and **see** (resources), in
its own vocabulary. A bridge serves that surface over MCP, so any MCP client
(Claude Code, a hive swarm, your own agent) can drive the app: locally over
stdio, or remotely over authenticated HTTP. The runtime is `.cljc` with a
re-frame adapter; the bridge runs on the JVM, babashka and ClojureWasm.

The app does not have to be Clojure, and it does not have to open a port:

- **Any language, any framework.** One small protocol connects an app to the
  bridge: a JSON request in, a JSON answer out, over HTTP or a websocket.
  There is an SDK file for JavaScript and one for Python, and a conformance
  suite for every other language ([doc/protocol.md](doc/protocol.md)).
- **Or a C library.** `libautonomous` is the runtime as a C library. A Rust,
  C, Go or Zig app declares its tools and keeps validation, scopes and the
  journal in process ([doc/cabi.md](doc/cabi.md)).
- **Production without a REPL.** The app dials the bridge over a websocket
  with a runtime token ([doc/websocket.md](doc/websocket.md)).
- **No code change at all.** An OpenAPI 3 service becomes agent tools from
  its spec ([doc/openapi.md](doc/openapi.md)), a protobuf service from its
  descriptors ([doc/protobuf.md](doc/protobuf.md)), and a Ring/reitit app opts
  routes in with route data, like a logging middleware
  ([doc/middleware.md](doc/middleware.md)).
- **Many apps, one bridge.** A fleet serves UI builds and services side by
  side, also from inside bb-mcp ([doc/fleet.md](doc/fleet.md)).

## Why

Agents that drive a UI through screenshots and clicks are slow and brittle,
and they see none of the app's own meaning. Agents that get a raw REPL can do
anything, which is too much. `autonomous` sits between the two. The app names
the operations it supports, with malli schemas, scopes and descriptions. An
agent calls them like any MCP tool, and the call runs through the same code
path a human click does (for re-frame: a real `dispatch-sync` through
interceptors and effects). Every call is
attributed to an actor and recorded, so several agents can share one app.

## Try it live

<https://autonomous.buddhilw.com> runs the [fullstack todo](example/fullstack)
for anyone: one shared list, a Rust backend that agents drive over MCP, and an
Elm page that shows what they do. The page prints the command that connects
your own agent. The list resets every 10 minutes, and todo text is untrusted
input written by other visitors. How the sandbox is built:
[deploy/playground](deploy/playground/README.md).

## Quickstart

The repository ships a re-frame todo app (`example/`). Run it and drive it
from Claude Code. You need the Clojure CLI, Node.js and npm.

```sh
git clone https://github.com/hive-agi/autonomous && cd autonomous
npm install
clojure -M:cljs -m shadow.cljs.devtools.cli watch app
```

Open <http://localhost:8280/>. The page loads the app and its agent surface.
In another terminal, register the bridge with your MCP client:

```sh
claude mcp add todo -- clojure \
  -Sdeps '{:deps {io.github.hive-agi/autonomous {:mvn/version "0.2.0"}}}' \
  -M -m autonomous.cli serve --dir "$PWD" --build app
```

The agent now sees `todo_add`, `todo_toggle`, `todos_visible` and the other
app tools, plus the `autonomous_*` session tools. Ask it to add a todo and
watch the page change. `--build app` matters here: without it the bridge
picks the first build in `shadow-cljs.edn`, which is `:test`.

### One command: `bb demo`

```sh
bb demo
```

![An agent drives the todo app over MCP; the caption names each call](doc/img/demo.gif)

`bb demo` starts shadow-cljs (`watch app`) on ports next to the defaults
(nREPL 7889, dev-http 8281, so your own watch on 7888/8280 keeps running),
starts the bridge over loopback HTTP (`http://127.0.0.1:7777/mcp`, no
token), and opens the page. With no display, it prints the URL instead. A
scripted agent (`example/demo-script.json`) then makes one MCP call every
1.5 s: it adds, ticks, filters and removes todos, and sends one empty todo
that the malli schema refuses. The demo also prints the commands that
point Claude Code or a hive ling at the same endpoint. Ctrl-C stops
everything it started.

| flag | effect |
|---|---|
| `--no-script` | no scripted agent: bring your own |
| `--no-open` | print the URL, do not open a browser |
| `--exit` | stop once the script has run |
| `--step-ms N` | pause between scripted calls |
| `--record OUT.gif` | record the GIF above with headless Playwright ([doc/demo/record.py](doc/demo/record.py), needs `pip install playwright` and ffmpeg) |

Your own app needs two things. First, the library on its classpath (malli
comes along; re-frame and datahike stay your choice):

```clojure no-run
;; deps.edn
io.github.hive-agi/autonomous {:mvn/version "0.2.0"}
```

Second, one call from your init, once the namespaces that register handlers
are loaded. Your registrations stay as they are, and every tool an agent may
use is listed in that one file:

```clojure no-run
(ns todo.agentic
  (:require [autonomous.re-frame :as arf]))   ; autonomous.re-frame2 on re-frame2

(defn install! []
  (arf/start!
    {:app   {:name "todo" :description "A todo list. Add with todo_add, read todos_visible."}
     :tools {:events {:todo/add {:description "Add a todo item. Answers the visible todos."
                                 :input [:map [:text [:string {:min 1 :max 200}]]]
                                 :event-args [:text]              ; {:text "milk"} -> [:todo/add "milk"]
                                 :result-sub [:todos/visible]}}
             :subs   {:todos/visible {:description "The todos currently visible under the active filter."}}}
     :db    {:paths [[:todos] [:filter]]}                       ; the part of app-db an agent may read
     :dev?  goog.DEBUG}))
```

The bridge reaches a development build through shadow-cljs's nREPL. A
deployed app adds `:bridge {:url "wss://..." :token "aut_..."}` and dials it
([doc/websocket.md](doc/websocket.md)). A misspelled option, an event nobody
handles or a bad schema throws at once, with nothing installed. A hot reload
calls it again safely.

Or declare each tool where its event or subscription is registered. Swap
`re-frame.core` for the mirror `autonomous.re-frame.core` and put the spec
under `:autonomous/tool` in the registration's metadata map; `start!` then
needs no `:tools`. The example app does it this way
([example/src/todo/model.cljs](example/src/todo/model.cljs)):

```clojure no-run
(ns todo.model
  (:require [autonomous.re-frame.core :as rf]))   ; was re-frame.core

(rf/reg-event-db :todo/add
  {:autonomous/tool {:description "Add a todo item. Answers the visible todos."
                     :input [:map [:text [:string {:min 1 :max 200}]]]
                     :event-args [:text]
                     :result-sub [:todos/visible]}}
  (fn [db [_ text]] ...))
```

On re-frame2 the same map goes into `rf/reg-event`'s own metadata. The
journal effect, the actor coeffect, the journal interceptor, settle and dry
run, and declared tools are described for both generations in
[doc/re-frame.md](doc/re-frame.md).

## Core concepts

- **Tool**: something an agent may do. A name, a description, a malli input
  schema (published as JSON Schema), required scopes, and a handler.
- **Resource**: something an agent may read, at a URI.
- **Scope**: a permission keyword. `:read`, `:write`, `:admin` (covers every
  scope) or any keyword the app invents. A request with no scopes gets
  `#{:read}`.
- **Runtime**: one running program that carries the registry: a browser tab, a
  node process, a JVM.
- **Session**: one agent's conversation with the bridge: its actor, its
  scopes and the runtime it is attached to.
- **Lease**: one actor's exclusive right to write to a runtime for a while.
  Reads stay open to everyone.
- **Journal and ledger**: each runtime keeps a bounded journal of calls,
  leases and app events. The bridge drains journals into a ledger (in memory
  or datahike) that agents can query.

[doc/concepts.md](doc/concepts.md) explains each one.

## Guides

| guide | what |
|---|---|
| [concepts](doc/concepts.md) | tools, resources, scopes, grants, sessions, leases, journal, ledger, actors |
| [re-frame](doc/re-frame.md) | the re-frame 1 and re-frame2 adapters, one artifact per domino: journal effect, actor coeffect, journal interceptor, settle and dry run, tools declared at registration |
| [naming](doc/naming.md) | how a tool id becomes its MCP name: `[A-Za-z0-9_-]{1,64}`, hyphens kept, fleet names |
| [security](doc/security.md) | remote exposure, tokens, Origin checks, tunnels, secrets via hive-compose |
| [sandbox](doc/sandbox.md) | an agent's program in a WebAssembly guest: budgets, what is confined and what is not |
| [swarms](doc/swarms.md) | many agents on one app: spread over instances or share one under leases |
| [fleet](doc/fleet.md) | one bridge over many apps: UI builds and microservices, each with its own tools and nREPL |
| [fleet demo](doc/fleet-demo.md) | one bridge drives the todo UI, a JVM orders service and a bb inventory service |
| [websocket](doc/websocket.md) | production: the app dials the bridge with a runtime token, no nREPL, no inbound port |
| [protocol](doc/protocol.md) | the standard between an app and the bridge, for any language: messages, HTTP and websocket transports, JSON Schema, conformance |
| [SDKs](sdk/README.md) | the protocol in one file for [JavaScript](sdk/js/README.md) and [Python](sdk/python/README.md) |
| [C library](doc/cabi.md) | `libautonomous`, the runtime as a C library: apps in Rust, C, Go, Zig dial the bridge and keep validation, scopes and the journal |
| [OpenAPI](doc/openapi.md) | an OpenAPI 3 service's operations as agent tools, with no change to the service |
| [Protobuf](doc/protobuf.md) | a protobuf service's unary methods as agent tools: annotate a method, or name it |
| [telemetry](doc/telemetry.md) | OpenTelemetry spans of a run: clicks, re-frame events, requests, server spans, agent calls and errors, one trace per cause; findings, metrics, OTLP export |
| [middleware](doc/middleware.md) | `autonomous.ring`: MCP from the app's own Ring/reitit stack, routes opted in by route data |
| [agent](agent/README.md) | `autonomous.agent`: a standalone ACP agent whose only tools are an MCP surface, over propolis's ports and hive-providers' OpenAI wire |
| [sim](doc/sim.md) | provider allowlist on money-moving tools; agents pay a simulated bank over a port-forward |
| [bb-mcp](doc/bb-mcp.md) | an app fleet mounted inside bb-mcp, beside its own tools |
| [babashka](doc/babashka.md) | the bridge on babashka (stdio and HTTP) and ClojureWasm (stdio), `bb` tasks, `bb e2e` |
| [architecture](doc/architecture.md) | strata, ports and adapters, how a call travels |
| [hive](doc/hive.md) | the `autonomous` IAddon for hive-mcp, and hive-compose programs |
| [releasing](doc/releasing.md) | staging gate, a patch release per push to main, Clojars |
| [logo](doc/logo-construction.md) | the golden-ratio construction and palette of the mark |

### Fleet and cheap hosts

- **Fleet:** one bridge serves many apps at once (UI builds and microservices,
  each hosting its own autonomous tools over its own nREPL). Repeat `--dir` or
  `--port`, or list `:targets`; tools become `<app>__<tool>`, the session tools
  take a `target`, `autonomous_apps` shows each app's status, and an app that is
  down or slow drops out without affecting the others.
- **Backend examples:** [example/orders](example/orders/README.md) is a JVM
  service and [example/inventory](example/inventory/README.md) a babashka
  microservice, each hosting its own tools, a resource, an app-defined scope
  and an asynchronous tool over its own nREPL; each keeps its whole agent
  surface in one namespace. `bb example/probe.clj` drives either (or both as
  a fleet) through the bridge over stdio.
- **Cheap hosts:** the same bridge runs on babashka (`bb serve`, stdio and
  HTTP, same security pipeline) and on ClojureWasm (stdio). `bb e2e` proves the
  swarm story live from a bb bridge.

### Programs in a sandbox

An agent can send one small Clojure program instead of many single calls. It
runs as a WebAssembly guest with no network, environment or files, under
budgets of fuel, memory, time, output and calls, and each call it makes is the
agent's own: same scopes, lease and journal. Off by default; it needs `cljw`
and a guest file ([doc/sandbox.md](doc/sandbox.md)).

## Develop and test

```sh
clojure -M:test unit                                     # JVM suite (runtime)
(cd bridge && clojure -Sdeps '{:aliases {:dev/local {:override-deps {io.github.hive-agi/autonomous {:local/root ".."}}}}}' -M:dev/local:test unit)  # JVM suite (bridge)
bb test                                                  # babashka suite
bb e2e                                                   # live swarm story from a bb bridge
bb cabi && bb cabi-rust && bb cabi-e2e                   # libautonomous, C smoke, Rust app live (needs jolt)
bb test-cljs                                             # ClojureScript suite on re-frame 1 (node)
bb test-rf2                                              # autonomous.re-frame2 against real re-frame2 (node)
bb test-sdk                                              # JavaScript and Python SDKs, with conformance (node 22, pip install websockets)
```

`bb test-cljs` and `bb test-rf2` are the ClojureScript gate; both run
`npm ci` first when `node_modules` is absent.

The `:integration` suite (`clojure -M:dev/local:test integration` in `bridge/`, with the `-Sdeps` above) needs live runtimes:
compile and watch the `:e2e` build at the repo root, start two
`node target/e2e/main.js`, then run it from `bridge/` with
`AUTONOMOUS_E2E_PORT_FILE=../.shadow-cljs/nrepl.port` (shadow writes the port
file at the root). It proves isolation across instances, lease coordination and ledger
attribution over the real nREPL channel.

## Status

Experimental, on Clojars. 0.2.0 adds the websocket channel, apps in any
language through `libautonomous`, OpenAPI tools, the Ring/reitit middleware,
bb-mcp fleets and the `bb demo` / fleet demos. Every library change merged to
`main` releases a patch (see [releasing](doc/releasing.md)). Next: Go and Zig
bindings, resource subscriptions, re-frame2 frames.

## License

MIT + No Capture License 1.1 (source-available, not OSI open source); see
[LICENSE](LICENSE). Versions up to 0.3.9 were published under MIT and stay so.
