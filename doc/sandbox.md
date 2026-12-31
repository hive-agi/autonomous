# Programs in a sandbox

An agent that needs many calls can send one small Clojure program instead.
The program runs apart from the bridge, as a WebAssembly guest with a budget
of its own, and reaches the app only through `call`. Each call is the agent's
own call: the same grant, runtime, lease, validation and journal. A program
can do nothing its agent cannot do.

It is off until the operator turns it on.

## Turn it on

It needs two things:

- `cljw` ([ClojureWasm](https://github.com/clojurewasm/ClojureWasm)) on the
  machine of the bridge, 1.15.0 or later, a build with `wasm` in
  `cljw --version`. 1.15.0 is the lowest release that passes the live tests,
  run with a guest built from 1.15.9; 1.10.1, the release before it, does not
  run a program;
- `cljw.wasm`, the same program built for WASI. No release carries it yet, so
  build it in a ClojureWasm checkout, at the version of your `cljw`:

```sh
zig build -Dtarget=wasm32-wasi -Doptimize=ReleaseSmall   # zig-out/bin/cljw.wasm
```

Then:

```sh
bb serve --dir ../todo --sandbox-guest /path/to/cljw.wasm
```

| flag | what |
|---|---|
| `--sandbox-guest FILE` | the guest; without it there is no `autonomous_run` |
| `--sandbox-cljw PATH` | the `cljw` that hosts it (default: the one on the PATH) |

`autonomous.edn` sets the rest. These are the defaults, the most any program
gets:

```clojure no-run
{:sandbox {:guest    "/path/to/cljw.wasm"
           :limits   {:fuel   1000000000  ; units of the engine, over all runs of a program
                      :memory 1024        ; pages of 64 KiB, at least 448
                      :time   30000       ; ms, calls included
                      :output 65536       ; bytes the program may print
                      :calls  50}         ; tool calls
           :programs {:per-actor 1        ; programs at once
                      :total     4}}}
```

## `autonomous_run`

| argument | what |
|---|---|
| `program` | Clojure text, up to 65536 characters |
| `limits` | any of the five budgets; a number above the operator's changes nothing |
| `tools` | the only app tools this program may call; it narrows the agent's grant and never widens it |

Inside the program:

```clojure no-run
(call "todo/add" {:text "milk"})            ; the tool's value; throws when refused
(calls [["todo/add" {:text "a"}]            ; calls that do not depend on each other:
        ["todo/add" {:text "b"}]])          ; [{:ok ..} {:error {..}}], in order
```

A tool is named by its id or by its MCP name (in a fleet, the prefixed one).
The session tools (`autonomous_*`) cannot be called from a program.

A fleet shortens a tool name that is too long, and the short name may not show
which tool it is. So the bridge looks it up first, and refuses the call while
the app has not listed its tools (`target/slow`, for example). When the app is
a fleet itself and has shortened the name, the bridge cannot see what it
stands for. It then refuses with `sandbox/hidden-tool`; the agent can still
call that tool itself.

With two errors of the bridge the call was made and only its answer is
missing, so do not repeat it to read the answer:

- `sandbox/not-carried`: the answer does not fit into the program. Either it
  is no plain data that reads back equal, or there is no memory left for it.
  The answers of a program may have 2048 characters together for each page of
  its `memory`: about 2 million at the default of 1024 pages.
- `malformed`: what the app answered is no answer of the protocol, or an error
  whose type is no keyword.

The answer:

| key | what |
|---|---|
| `outcome` | `returned`, `threw`, `ended` (a budget), `diverged`, `died` |
| `value` | the last value, when it returned |
| `error` | message and data, when it threw |
| `budget`, `evidence` | which budget ended it (`fuel`, `memory`, `time`, `output`, `calls`) and who says so |
| `reason` | what is known, when it diverged or died |
| `output`, `output-cut?` | what it printed, held to the output budget |
| `calls` | every call made: tool and outcome |
| `steps`, `limits` | how often it ran, and the limits it had |

`evidence` is `host` when the engine that ran the guest stopped it, `bridge`
when the bridge counted, and `guest` when only the guest's own runtime says so.
That last one is the case for memory: the program could print the same words,
so take it as a hint. When nobody can tell which limit was reached, no budget
is named.

### What each budget bounds

A program with calls runs several times (next section). All five budgets are
for the whole program:

- **`fuel`** is the sum over its runs. The host does not say how much a run
  used, so each run is charged all it was given: a slice, which is the limit
  divided by one more than `calls`, and at least 3 million units. A run that a
  slice is too small for runs again with twice as much, and repeats no call.
  So a program never burns more than `fuel`, but it can end on `fuel` before it
  has burnt that much. For much computing between few calls, ask for fewer
  `calls`: the slices get larger. One turn of a small loop took about 12 to 15
  units, and starting the guest close to 3 million.
- **`time`** runs from the start to the end, calls included. The engine stops
  a guest whose time is up. A host process whose engine does not ends itself
  2 seconds later, and one that does not even do that is killed 2 to 3 seconds
  after that. All three are reported as `time`.
- **`calls`** counts every call made. A program that has no fuel left for one
  more run makes no further call.
- **`output`** is what the last run printed: each run prints it all again.
- **`memory`** is what one run may use. Runs do not overlap.

### Two rules for the program

**It must make the same calls every time it runs.** A guest has one input, one
output and one run, so it cannot wait for an answer. The bridge runs the
program up to its first new call, makes that call, and runs the program again
from the start with the answer on record. No call is made twice. If a program
asks for a different call than the one on record (it used the clock or a
random number, say), it ends as `diverged`.

**A `call` costs about a second.** That is the time of one more run. `calls`
makes any number of calls in one run, so use it for calls that do not depend
on each other. For the same reason, print once: in the guest measured here
each `println` took about 60 ms, while one `print` of 2000 lines took 0.2 s.

## What it costs

Measured on 2026-12-22, one Linux x86_64 machine with 22 cores and a load
average between 23 and 52, so read the times as upper bounds. Host cljw v1.15.9, guest
built from the same tag (3,697,966 bytes).

| | time |
|---|---|
| a program with no call | 0.9 to 1.5 s, nearly all of it compiling the guest |
| 1 call | 2.9 s, 2 runs |
| 20 calls, each after the other | 20 to 26 s, 21 runs |
| 20 calls in one `calls` | 2.1 to 2.5 s, 2 runs |

A guest kept alive behind a pipe answered 20 calls in 1.3 s. It is not used:
it needs a process API that ClojureWasm, one of the bridge's three hosts, does
not have, and the engine's command line does not cap a guest's output. The
port (`autonomous.sandbox.port/IGuestRunner`) leaves room for such an adapter.

## What is confined

Each line is a live test in `live_test.clj` or `hostile_test.clj`, in
`bridge/test/autonomous/sandbox`.

| the program tries | what happens |
|---|---|
| `/etc/passwd`, `../../etc/passwd`, a write in `/tmp` or in its directory | throws in the program (its own directory: unless the bridge runs as root, see below) |
| environment variables | there are none |
| HTTP, a socket, a process of the host | throws; the module imports 32 WASI functions and none opens a socket |
| threads | the program dies |
| an endless loop | ends on `fuel` or `time` |
| endless memory | ends on `memory` |
| endless output | ends on `output`; what it printed is cut |
| 10000 calls | ends on `calls`; a batch over the budget makes none of them |
| printing text that looks like a call | it is output |
| app data that looks like a call | it is data |
| a key in the app's data that would end the record or add an answer to it | it is text; each call is made once |
| a tool that changes something while another agent holds the lease | `leased`, as for the agent itself |
| writing a frame itself, with an actor in it | refused as malformed; nothing is called |
| printing the engine's words for a trap | the budget reported does not change |
| a tool its agent may not use, also when named in `tools` | refused by the app, and journaled as that agent |

How it holds:

- **The guest gets nothing.** Its process has an empty environment but for
  `PATH`, which the guest does not see, and one empty, read-only directory
  that is new for each run and deleted after it.
- **Do not run the bridge as root.** The directory is read-only by its mode
  (0555), and a mode does not bind root: under a bridge that runs as root a
  program can write in its own directory, and no budget bounds how much. The
  rest of the disk stays out of its reach, and the directory is deleted after
  the run.
- **What a guest writes is data.** A run ends with one frame after a mark the
  bridge draws at random for that run. Text before the mark is output. A frame
  is capped at 256 KiB, read as EDN, which evaluates nothing, and checked
  against a closed schema. It has no place for an actor, a scope or an answer.
- **The mark is not a secret from the program**, which runs beside the code
  that writes it. A program that writes its own frame gets what `call` would
  have given it, and no more.
- **A trap is read from the host process**, on a stream the guest cannot
  write to.

## Partitions, and what is not partitioned

Each run has its own process, directory, memory and fuel. An actor runs one
program at a time and a bridge four, by default; the next one is refused at
once with `sandbox/busy`. The count is per actor and not per session, because
an agent can open more sessions. Over HTTP a program holds one of the server's
16 request threads, so at most 8 programs can be configured.

Not partitioned:

- **CPU of the machine.** Programs, the bridge and everything else share it.
  Fuel and time bound how long a program computes, not how much of a core it
  takes meanwhile.
- **Memory of the host process.** The memory budget covers the guest's own
  memory. The `cljw` process around it needs more: the compiled module (21 MB
  when written to disk), the program's output and the recorded answers.
- **The app.** A program's calls are as heavy for the app as the agent's own.
- **A call in progress.** The time budget is checked between calls. One that
  has started runs to its end or to the bridge's own call timeout.
- **Time and chance.** The guest can read the clock and random numbers.

The confinement is that of the engine (zwasm) inside `cljw`. An error in the
engine is an error in the sandbox. To hold it tighter, run the bridge itself
in a container with limits of its own, as a user that is not root (many images
start as root).

## Tests

`bb test` runs the pure rules and the tool over a fake runner. The live suite
runs when both parts are there, and prints `SKIPPED` for each test otherwise:

```sh
AUTONOMOUS_SANDBOX_GUEST=/path/to/cljw.wasm bb test
```
