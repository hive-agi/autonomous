# App fleets through bb-mcp

Every hive client already runs [bb-mcp](https://github.com/hive-agi/bb-mcp).
`autonomous.bb-mcp` mounts an autonomous fleet into that same process: the
client sees bb-mcp's tools (`bash`, `clojure_eval`, the hive tools) and,
beside them, the tools of every configured app, named `<app>__<tool>`, plus
the `autonomous_*` built-ins. One babashka process, no JVM in the path: apps
are reached over their own nREPLs (autonomous.bridge.fleet).

```sh
bb -m autonomous.bb-mcp.main --port 7001 --target-id orders --dir ../todo
# or: bb bb-mcp [fleet options]
```

The fleet is configured exactly like `autonomous serve` ([fleet.md](fleet.md)):
fleet options on the command line, or `:targets` in the EDN file named by
`--config`, else `AUTONOMOUS_FLEET`, else `autonomous.edn` in the client's
project directory (`BB_MCP_CALLER_CWD`). With no app configured it is plain
bb-mcp. Fleet naming is always on, so an app tool never shadows a bb-mcp tool
(and a name bb-mcp already lists is never replaced).

Each head acts as its agent: the ling id bb-mcp stamps (`BB_MCP_AGENT_ID`,
`BB_MCP_CLIENT_ID`, `CLAUDE_SWARM_SLAVE_ID`, else `coordinator`;
`AUTONOMOUS_ACTOR` overrides). Lings therefore get the app tools for free,
each with its own session on every app, and the apps' journals and ledger
say which ling did what.

## Design: a Mount for a new host

| namespace | role |
|---|---|
| `autonomous.bb-mcp.addon` | IAddon `autonomous.fleet` over a fleet server: live tool list, one session per agent, MCP CallToolResults; hooks `:mount/owns?`, `:mount/call`, `:mount/fingerprint` |
| `autonomous.bb-mcp.mount` | IAddons as `bb-mcp.tool/Tool` records; `serve!` registers them as one tool source with `bb-mcp.tool-sources` and announces a changed list |
| `autonomous.bb-mcp.call-log` | keeps the calls of app tools out of bb-mcp's log |
| `autonomous.bb-mcp.main` | entry: `init!` collects the config, initializes the addon and registers it; `-main` serves bb-mcp with it |

`bb-mcp.tool-sources` is bb-mcp's public seam for added tools. bb-mcp lists, calls and cancels them like its own, and a source
can add a tool but never replace one of bb-mcp's.

bb-mcp asks every source on every lookup, so the source answers the last
look at the fleet and no call waits for a slow app. The start does: it takes
the first look, up to two probes long when an app is slow (about three
seconds). A watcher looks again every two seconds; when the list moved, the
client gets `notifications/tools/list_changed`. An app that was down at the
start is an unknown tool until it has been listed once. An app that goes away
leaves the list, and a call to one of its tools answers that app's own
refusal; the last 256 such tools are remembered.

## The log, the guard and other extensions

- **Log.** bb-mcp appends the arguments and the answer of every tool call to
  `/tmp/bb-mcp-<user>.log`. It has no switch for that, so the mount wraps its
  log writer: calls of app tools are not written, all others are as before. A
  later bb-mcp without that writer makes the mount say on stderr that it could
  not do so.
- **Guard.** The hive guard judges bb-mcp's own tools and the hive tools. It
  does not judge calls of app tools; the app's scopes and approvals do.
- **Extensions.** `autonomous.bb-mcp.main` does not load what
  `BB_MCP_EXTENSIONS` names. To run the fleet beside other extensions, use a
  stock bb-mcp head as below.

## A stock bb-mcp head

A stock bb-mcp head, with `autonomous.bb-mcp.main` on its classpath, mounts
the same fleet as an extension:

```sh
BB_MCP_EXTENSIONS=autonomous.bb-mcp.main/init!
```

The call log is kept free of app calls there too.

Tests: `bb test` (suite `autonomous.bb-mcp.mount-test`, stub channels, runs
bb-mcp's own `run-server`).
