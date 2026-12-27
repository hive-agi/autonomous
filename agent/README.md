# autonomous.agent

A standalone agent loop, published as `io.github.hive-agi/autonomous-agent`.
It is an **ACP agent** (propolis's `propolis.acp.v1.ports`) whose only tools are
an **MCP surface** (`propolis.mcp.ports`): it has no tools of its own — what it
can do is what the MCP servers it is given list. It implements the agent ports
(initialize, session/new, session/prompt, session/cancel, session/list,
session/close, session/delete), so a program calls it in process and
`propolis.acp.sdk.agent/run-stdio!` runs it as a stdio ACP agent. It does not
depend on `autonomous` at run time; the model is a port (`IModel`), and the
adapter shipped is hive-providers' OpenAI-compatible wire (`autonomous.agent.openai`).

## What it is

- `autonomous.agent/agent` — one value implementing the ACP agent ports and
  `java.io.Closeable`. Built from `:model`, `:tools` (MCP servers), `:system`,
  `:limits`, `:new-id`.
- `autonomous.agent.model` — `(defprotocol IModel (answer [this request]))`.
  Messages are neutral `propolis.core.content` blocks.
- `autonomous.agent.turn` — the turn loop: ask the model, emit
  `agent_message_chunk`, run tool calls one by one (emit `tool_call` and
  `tool_call_update`), append results, ask again. Bounded by steps, time,
  history size, result size and picture count; cancel between or during calls.
- `autonomous.agent.mcp` — the MCP client: `over-http` (JDK HttpClient) and
  `over-ring` (a Ring handler in the same process), both speaking MCP
  2025-06-18: initialize, `Mcp-Session-Id`, `notifications/initialized`,
  `tools/list` with `nextCursor`, `tools/call`; JSON or SSE bodies; re-init
  once on 404. Only http/https URLs, no cross-host redirects.
- `autonomous.agent.openai` — `IModel` over hive-providers' chat completions
  (text, pictures as `image_url` data URLs, tools, tool results with pictures).
- `autonomous.agent.scripted` — an `IModel` over a list of answers for tests
  and demos.
- `autonomous.agent.stdio` — `run!` / `-main`, over
  `propolis.acp.sdk.agent/run-stdio!` (the ACP SDK is an optional dependency,
  resolved lazily, alias `:stdio`).

## Fifteen lines of use

```clojure
(require '[autonomous.agent :as agent]
         '[autonomous.agent.mcp :as mcp]
         '[autonomous.agent.openai :as openai]
         '[propolis.acp.v1.ports :as ports])

(let [app  (my-app-ring-handler)                                ; the app you want to expose
      srv  (mcp/over-ring {:handler app})                       ; MCP over the Ring handler, in process
      a    (agent/agent {:model   (openai/model {:url (System/getenv "OPENAI_URL")
                                                 :api-key (System/getenv "OPENAI_API_KEY")
                                                 :model "gpt-4o-mini"
                                                 :max-tokens 1024})
                         :tools   [srv]
                         :system  "You edit the app."
                         :info    {:name "my-agent" :version "0.1.0"}
                         :new-id  (fn [] (str (random-uuid)))})
      sid  (:sessionId (ports/new-session a {:cwd (System/getProperty "user.dir") :mcpServers []}))]
  (ports/prompt a {:sessionId sid :prompt [{:type "text" :text "add milk"}]}
                (fn [notif] (println (:update notif)))))
```

Run it over ACP stdio (needs the `:stdio` alias for `acp-core`):

```sh
cd agent
clojure -M:stdio --url "$OPENAI_URL" --api-key-env OPENAI_API_KEY --model gpt-4o-mini
```

The key is never a command-line argument (an argument is visible to every
process listing and in shell history): `--api-key-env NAME` names the
environment variable that holds it, and `--api-key` is refused.

## What it does not do

- It starts no program: an MCP server in `session/new` that carries `:command`
  (stdio) or `:type "sse"` is refused with `:jsonrpc/invalid-params`.
- It does not advertise ACP `session/load` or `session/resume` (no restore
  port), nor audio prompts, nor client-side fs/terminal/elicitation callbacks.
- It does not stream tool arguments or token counts mid-call; `on-text` is
  called with text as the model returns it, and `usage_update` is emitted per
  model answer.
- It has no built-in tools, no shell, no filesystem, no network beyond the
  MCP servers and the model endpoint you hand it.

## Tests

```sh
cd agent && clojure -M:test
```

The `:test` alias puts this checkout's runtime (`..` ) and `../bridge/src` on
the classpath so the suite drives a real `autonomous.ring/wrap-autonomous` app
over `over-ring` and over HTTP on http-kit at port 0.
