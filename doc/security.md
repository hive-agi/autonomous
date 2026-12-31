# Security

The bridge reaches your app through its nREPL. **An nREPL is remote code
execution by design.** The rule that follows from it: the nREPL stays on the
machine, bound to localhost, and only the MCP endpoint ever crosses a network.
That endpoint offers nothing but the scoped tools and resources the app
declared.

## stdio: local, one agent

`autonomous serve` speaks MCP over stdio by default. One process serves one
agent and inherits the trust of whoever started it, so it needs no token. The
agent's identity comes from configuration:

| flag | env | default |
|---|---|---|
| `--actor NAME` | `AUTONOMOUS_ACTOR` | `local` |
| `--scopes read,write` | | `read,write` |

Give a read-only agent `--scopes read`: it will not even see the write tools.

The actor also names every caller of HTTP served without tokens (see below).

## HTTP: remote agents and swarms

`--http [HOST:]PORT` serves MCP over HTTP instead. A bare port binds
`127.0.0.1`. The server answers on two paths:

| path | method | what |
|---|---|---|
| `/mcp` | `POST` | one JSON-RPC message; `initialize` answers an `Mcp-Session-Id` header that later requests send back |
| `/mcp` | `GET` | the session's event stream (`Accept: text/event-stream`, `Mcp-Session-Id`) |
| `/mcp` | `DELETE` | end the session named by `Mcp-Session-Id`, and its stream |
| `/health` | any | `{"status":"ok"}`, no authentication |

A body over 1 MiB gets 413.

### The event stream

The stream carries `notifications/tools/list_changed` when the tools the
session sees change: an app of the fleet goes down, comes back, or changes
its tools. The agent then lists the tools again. This is the same
notification stdio sends. The stream also carries an SSE comment
(`: keepalive`) after 15 s of silence.

Streams follow the session rules and are bounded:

- A stream is opened only on a session, and only by the actor that opened
  the session. Another actor gets 404.
- A session has at most one stream. A new `GET` replaces the old stream,
  which is closed.
- At most `:max-streams` streams (default 64) are open at once. Past that,
  `GET` gets 503.
- A stream ends with its session (`DELETE`, idle expiry). An open stream
  counts as use, so it keeps its session alive.
- A `GET` without `Accept: text/event-stream` gets 406.

The endpoint is also a Ring handler (`autonomous.mcp.http/ring-handler`), so
a host can serve `/mcp` from its own stack. Holding a stream needs the
host's server: on http-kit pass
`autonomous.mcp.http.kit/stream-response`. Without it, `GET` gets 405 and
the agent works by request and response only.

### What the transport enforces

In this order:

1. **Exposure.** Binding anything but a loopback address (`127.0.0.1`,
   `localhost`, `::1`) without tokens refuses to start, and `serve` exits
   with code 3. Anyone who reaches an open port would act on the app.
2. **Origin.** A request that carries an `Origin` header not listed in
   `:allowed-origins` gets 403. This stops a web page in the user's browser
   from reaching a loopback server by DNS rebinding. Requests with no
   `Origin` (agents, curl) pass.
3. **Authentication.** With tokens configured, every request needs
   `Authorization: Bearer <token>`. A missing or unknown token gets 401. The
   token names the actor and its scopes. Without tokens (loopback only),
   every caller acts as the configured actor (`--actor`, else
   `AUTONOMOUS_ACTOR`, else `local`) with `read` and `write`, so whoami, the
   journal and the ledger name the same actor as on stdio. Two agents without
   tokens are therefore one actor, and each may collect what the other's calls
   left pending: give each a token to tell them apart. `--scopes` sets only
   the stdio grant.
4. **Session ownership.** A session id is honoured only for the actor that
   opened it. Another actor's token with that id gets 404, the same answer as
   for an unknown session.

Then, inside the runtime, the tool's scopes are checked against the grant
again, and a request that carries no scopes gets `#{:read}`.

### Tokens

Mint one token per agent. Each agent then has its own identity in the journal
and the ledger, and one agent can be revoked without the others.

```sh
# in a checkout of this repository
clojure -M:token --actor agent-1 --scopes read,write
bb token --actor agent-1 --scopes read,write

# anywhere, from the released jar
clojure -Sdeps '{:deps {io.github.hive-agi/autonomous {:mvn/version "0.1.2"}}}' \
  -M -m autonomous.cli token --actor agent-1 --scopes read,write
```

The command prints the token once (`aut_` and 32 random bytes, base64url) and
a config entry:

```clojure no-run
{:sha256 "<64 hex characters>" :actor "agent-1" :scopes [:read :write]}
```

Give the token to the agent and store it like a password. The configuration
holds only its SHA-256, so a leaked config file grants nothing. Tokens are
compared in constant time, against every entry.

Put the entries in either place:

- `:tokens` in `autonomous.edn` (the default `--config` file, read from the
  working directory),
- the `AUTONOMOUS_TOKENS` environment variable, as an EDN vector of entries.

The environment wins over the file, and command-line flags win over both.

### A configuration file

`--config PATH` (default `./autonomous.edn`) holds anything the flags set,
plus the settings that have no flag, such as `:allowed-origins`:

```clojure no-run
{:transport :http
 :http      {:bind "127.0.0.1" :port 7777
             :allowed-origins ["http://localhost:8280"]}
 :tokens    [{:sha256 "…" :actor "agent-1" :scopes [:read :write]}]
 :ledger    {:ledger/kind :datahike :datahike/path ".autonomous/ledger"}
 :call-timeout-ms 30000}
```

Run it with `serve --dir <app>` (or give the file an explicit `:target`).
The file is validated against `autonomous.bridge.schema/Config`; an invalid
one stops `serve` with exit code 2 and says which key is wrong.

## Reaching the bridge from elsewhere

Keep the bridge on loopback next to the app and carry the port over a tunnel,
not an open port:

```sh
# on the dev box, next to the app
clojure -Sdeps '{:deps {io.github.hive-agi/autonomous {:mvn/version "0.1.2"}}}' \
  -M -m autonomous.cli serve --dir ../todo --http 127.0.0.1:7777

# on the agent's machine
ssh -N -L 7777:127.0.0.1:7777 dev-box
```

Tailscale or WireGuard work the same way. If you do bind a routable address
(`--http 0.0.0.0:7777`), the bridge insists on tokens, and you should still
put TLS in front of it: the transport itself is plain HTTP.

## Secrets with hive-compose

hive-compose (the hive tool that runs a project's containers and host
programs) can run the bridge
as a host program and inject the token entries from
[pass](https://www.passwordstore.org/) when it starts the process, so they
never sit in a file:

```clojure no-run
{:program/id      "todo-bridge"
 :program/dir     "~/PP/todo"
 :program/command ["clojure" "-Sdeps"
                   "{:deps {io.github.hive-agi/autonomous {:mvn/version \"0.1.2\"}}}"
                   "-M" "-m" "autonomous.cli" "serve"
                   "--dir" "." "--http" "127.0.0.1:7777"]
 :program/env     {"AUTONOMOUS_TOKENS" {:pass "autonomous/todo/tokens"}}}
```

The pass entry holds the EDN vector of token entries. Any other secret store
that sets `AUTONOMOUS_TOKENS` works the same way.

## Programs agents send

`--sandbox-guest FILE` lets agents send programs, each run in a WebAssembly
guest under the operator's limits. Without it the bridge runs nobody's code.
What the guest cannot reach, and what is shared all the same (the machine's
CPU, for one), is in [sandbox.md](sandbox.md).

## Development tools

`autonomous.re-frame/install-dev-tools!` registers tools that dispatch any
event and read any app-db path. They require `:admin`, so an agent without it
neither sees nor calls them. Still, install them only in development builds
(the example passes `goog.DEBUG`).

## What an approval request holds

A `require-approval` tool asks a human about the whole call. A call whose
request could not hold all of its arguments is refused `:approval-unshowable`
before anybody is asked, and the tool does not run: a list of more than 10000
items, values nested more than 128 deep, two map keys or set items with the
same text, text with half a character, or an object that is not data. The
refusal names what it met and the limit. Two things are shown in a shorter
form, and say so: a value behind a `:redact` path is `<redacted>`, in the
request and in its hash, and the terminal prompt cuts a long value or path
with a `(+N chars)` note and a line that says the shown text is not whole.

The human does not see what is behind `<redacted>`, and the hash does not
cover it: two calls that differ only behind a `:redact` path have the same
hash. Do not redact a value that the human must judge. Here a path matches
exact keys only: `[:id]` hides `:id`, not `"id"` and not `:owner/id`.

## The signed approval gate's console

`autonomous.approval.signed` prints each request on the gate's own console
(`:console`, stderr by default) before it asks anyone, and the operator
reads the request there (hive-cloak `doc/signed-approval.md`). After the
flush the gate checks whether a write to the console failed, and when one
did the request is denied and nothing is asked. What it detects:

- the default console: the error flag of `System/err` (a broken pipe, a
  full disk). The gate writes to a `PrintWriter` built straight over
  `System/err` for this, because Clojure's own `*err*` never reports the
  `IOException` that `System/err` swallows;
- a `:console` that is a `PrintWriter`: its `checkError`, which also asks
  a `PrintStream` it was built over. Clojure's root `*err*` passed as
  `:console` is checked through `System/err`'s flag;
- any other `:console` writer: an `IOException` thrown while printing.

When no `:console` is given and `*err*` is rebound to another writer (an
nREPL session, a test), that writer is the console and is checked as
itself, not as stderr. The error flags are sticky: after one
failed write the gate denies every later request until it is restarted
with a working console. A console that accepts the text and throws it
away cannot be detected: with stderr redirected to `/dev/null`, or closed
when the gate starts, the ask still goes out and the operator sees nothing.
Run the gate with its stderr on a terminal or a log the operator reads.

## An app that the bridge calls over HTTP

A `--url` target ([protocol](protocol.md)) is an app that serves one endpoint
to the bridge. Each request names the agent and its scopes, as the bridge
authenticated them, so whoever can post to that endpoint can be anyone:

- The bearer token (`--token-env NAME`) is what makes the bridge the only one.
  It is a secret between the two, not an agent's token. The bridge refuses to
  send it over plain HTTP beyond this host.
- The endpoint refuses a request with an `Origin` header and any content type
  but `application/json`, so a web page cannot reach it through a visitor's
  browser.
- `autonomous.ring.protocol` and the [SDKs](../sdk/README.md) do this, and
  refuse to start with a missing or blank token. For an endpoint of your own,
  `bb conformance --url ..` checks each of them.
- For development they serve their own host without a token when told to
  (`:loopback? true`, `{ loopback: true }`, `loopback=True`). Every process on
  the host can then be anyone. Never do it behind a reverse proxy on the same
  host: one that adds no `X-Forwarded-For` makes the whole network look local.

## What to check before exposing an app

- The nREPL port is bound to localhost and not forwarded anywhere.
- Every agent has its own token, with the fewest scopes it needs.
- Tools that move money or delete data declare a scope of their own (for
  example `:billing`), not only `:write`.
- `expose-db!` lists `:paths` and `:redact`s anything personal.
- `observe-events!` keeps `:payloads?` off unless the journal may hold what
  users type.
- `journal-calls!` keeps `:args?` off unless the journal (and the ledger it
  drains into) may hold what agents send, and `:redact`s every args path
  that carries a secret or personal data. `:errors?` keeps refusal
  messages, which may quote what the tool threw.
- `:redact` reaches the args, the args echoed under a key named `input` or
  `args` in an answer or in a refusal's data, and, with a path that starts
  with `:answer`, `:error`, `:caller` or `:approval`, that part of the entry.
  In the journal keys are compared by name, so `[:token]` masks `"token"` and
  `:user/token` as well. `redact-output`, `redact-refusal` and the arguments
  shown for approval compare keys exactly: `[:token]` masks `:token` only. An
  exception kept as data is its class, message and data, so a path can mask
  inside its data; one whose data nests more than 128 deep is kept as text.
- `:redact` does not find a secret inside a message or another text (mask the
  whole message with `[:error :message]`), inside a map key, or in args
  echoed under any other key.
- Everything the journal keeps of a call is bounded. An entry that was cut
  says so with `:args/truncated?`, `:answer/truncated?`, `:error/truncated?`
  or `:caller/truncated?`. The replay of a specified machine's journal answers
  `:incomplete` for an entry that was cut or masked.
