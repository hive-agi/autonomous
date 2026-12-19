# Proved fullstack todo

One todo list, carried from a **single proto contract** through **eight
verification rungs**, with a real UI, a real agent surface and a real machine
underneath. Every rung in the ladder below is executed by
`test/proved_todo/full_proof_test.clj`: the ladder is not a claim in this file,
it is a suite that fails when the claim does.

```
                    proto/proved_todo/v1/todo.proto      <- the ONE authority
                                  |
             +--------------------+--------------------+
             |                    |                    |
        transpile!            emit.adt            emit.typed
             |                    |                    |
    Malli product registry    defadt sums        TypedClojure defalias
             |                    |                    |
             +----------+---------+----------+---------+
                        |                    |
                  proof obligations     the wire codec
                        |                    |
   +--------------------+------+   +---------+-----------+
   |  spec.cljc (ONE DomainSpec)  |   |  generated/codec.clj |
   |  machine + triples + flow    |   +---------+-----------+
   |  + compat + :satisfies       |             |
   +---------------+--------------+             |
                   |                            |
           backend.clj  <-- exhaustive adt-case --+
             |        \
             |         `--> autonomous tools + journal
             |                       ^
      ui_client.cljc                 |
      (exhaustive adt-case)   agent / human, one machine
```

## The shape

| file | what it is |
|---|---|
| `proto/proved_todo/v1/todo.proto` | proto3, the only place a message is named. `SlotState` enum with a zero sentinel; `TodoCommand` oneof Add/Complete/Reopen/Remove; `TodoReply` oneof Ok/Refusal |
| `src/proved_todo/spec.cljc` | the **single** DomainSpec: the proven todo machine, twelve Hoare triples, the flow lattice, the UI-required/backend-provided compat pair, `:satisfies` on every law |
| `src/proved_todo/generated/` | `domain.cljc` (Malli registry), `adt.cljc` (`defadt` + `adt-case` sums), `typed_anns.cljc` (`defalias`), `codec.clj` (`wire->adt`/`adt->wire`). Generated, committed, never hand-edited |
| `src/proved_todo/backend.clj` | the runtime: boundary-validated tools, exhaustive `adt-case` dispatch onto the machine, typed refusals, `autonomous` journal |
| `src/proved_todo/ui_client.cljc` | the portable UI state machine and dispatcher, one affordance per backend tool, exhaustive `adt-case` over `TodoReply` |

`deps.edn` pins hive-domain to staging commit `85c2129`. The checker port and
the evidence API are already in `b804f05`; `85c2129` is the newest staging
commit and adds what this run relies on: `:ansatz` asks the kernel only for the
requested obligations (`checker.ansatz/wanted?`), a kernel that runs out of
budget is `:solver-budget` (an open obligation, never a refusal), and the
evidence stamp checks (`:expected`, `MutantRefusal`, `stamp-below?`). The todo
machine this spec builds on lives in hive-domain's `examples/` directory, which
is not on the git dependency's `:paths`, so name it on the command line. The
git dependency's own checkout carries it; fetch the dependencies once, then
point at it:

```
example/proved-todo/bin/evidence.sh            # rung 0: kernel + TLC, writes evidence/proved-todo.evidence.edn
example/proved-todo/bin/evidence.sh mutant     # add-3's limit conjunct dropped: must exit 1
example/proved-todo/bin/evidence.sh smoke      # rung 0 with a kernel sample, bundle in target/
example/proved-todo/bin/evidence.sh suite      # the test ladder (rungs 1-8)
```

The script fetches the dependencies, takes `examples/` from the git
dependency's own checkout and runs one JVM (`HEAP`, default `-Xmx3g`). By hand,
the suite is:

```
cd example/proved-todo
clojure -P -M:facets:suite
EXAMPLES=${GITLIBS:-$HOME/.gitlibs}/libs/hive-domain/hive-domain/85c21292ee8b27cdd549fb746fb37d929bdeaa62/examples
clojure -J-Xmx3g \
  -Sdeps "{:aliases {:local {:extra-paths [\"$EXAMPLES\"]}}}" \
  -M:local:facets:suite
```

and the evidence run the same with `-M:local:facets:evidence [mode]` after
`mkdir -p classes`.

Any hive-domain checkout at that commit serves as well
(`EXAMPLES=<checkout>/examples`).

It runs the suite, prints a `SUITE RESULT:` line with the exact counts, and
exits non-zero on any failure or error. Use `:generate` in place of `:suite` to
regenerate. (`:test` prints the same summary but the JVM does not exit
afterwards.)

## Last observed run

Against hive-domain `85c2129`, one JVM each (`-Xmx3g`), 2026-12-19:

- `bin/evidence.sh suite`: `SUITE RESULT: 21 tests, 1109 assertions, 0
  failures, 0 errors`, exit 0.
- `bin/evidence.sh` (bundle, committed at `evidence/proved-todo.evidence.edn`,
  spec hash `sha256:65c01cec...dec6b`): kernel asked 555 obligations in 27 min,
  403 `:holds` (403 certificates in the bundle, the same set), 152 not proven
  (126 `:solver-budget`, 26 `:kernel-refused`; none `:violated`). TLC: 30 of 30
  laws `:holds`, 28 distinct states, unbounded. Stamps: 96 step laws `:proven`;
  invariants `:proven` 7 (live-bounded, live-le-allocated, next-in-range,
  unallocated-is-free-1..3, free-is-unallocated-3), `:model-checked` 20 (the
  16 counting invariants, done-le-live, free-is-unallocated-1/2,
  id-3-follows-a-removal); liveness `:model-checked` 3. Guard mutants: 16, none
  unjustified. `evidence/audit` `[]`, run verdict `:verified`, exit 0.
- `bin/evidence.sh mutant`: TLC refutes `live-bounded` after 4 states
  (add-1, add-2, add-3: three live), and the recheck refutes
  `id-3-follows-a-removal`; both entries `:failed`, run verdict `:failures`,
  `EVIDENCE RESULT: mutant FAIL`, exit 1. The kernel leaves live-bounded's
  add-3 step open (`:solver-budget`), never `:holds`.

The certificates the bundle names are content-addressed artifacts under
`target/certificates/bundle/` and are not committed; `evidence/verify` needs
them (or a rerun). The Clojure CLI warns that a path outside the project is
deprecated (the `EXAMPLES` path); the warning does not change the run.

## The verification ladder

Each rung names what it proves, what carries it, and where the test for it is.

### 0. KERNEL-PROVEN and MODEL-CHECKED — the evidence bundle

`bin/evidence.sh` (namespace `proved-todo.evidence`, alias `:evidence`) runs the
machine's laws through hive-domain's checker port
(`hive-domain.checker/check-machine-with`) and writes the bundle with
`hive-domain.evidence`:

- `:ansatz` sends every obligation of the compiled machine to the Ansatz kernel
  (hive-ansatz 0.1.7, ansatz 0.2.715): the 96 step laws and the inductive
  obligations (initial state and one per transition) of the 27 invariants. A
  certificate counts only after the kernel re-checks the stored artifact.
- `:tlc` runs TLC through recife over the machine's declared 28-state domain:
  the 27 invariants and the 3 `open-eventually-settled` liveness laws under
  the weak fairness of `complete-<r>`.
- the guard-mutant report (`mutate/unjustified`, every guard conjunct dropped
  in turn) and a `:tests` record: each invariant and step law evaluated on
  every declared state (seeds `[]`, trials = the states its premise holds on).

The stamps are hive-domain's, and `evidence/audit` recomputes each from the
bundle's own data: `:proven` only for a law with a kernel-verified certificate
(an invariant only when ALL its inductive obligations are), `:model-checked`
for a law a full (unbounded) TLC run covered, `:tested` for the evaluation
record alone, `:unproven` otherwise. An obligation the kernel did not close
keeps its resource reason (`:solver-budget`); it is never read as a refusal or
as a pass. The bundle's subject is the machine (`spec/base-spec`): the wire
`:note` string, the flow labels and the compat/triple metadata of `spec/spec`
are read by no guard and no law, and recife has no string values.

The run exits 0 only when `evidence/run-verdict` is `:verified`, TLC answered
`:holds` for every law, no kernel obligation is `:violated`, and the kernel's
`:holds` set equals the bundle's certified set. `bin/evidence.sh mutant` drops
the limit conjunct of `add-3`'s guard (the same defect as the `:over-limit`
twin, over the whole state type) and must exit 1: TLC finds the over-limit
trace and the bundle's verdict is `:failures`.

What this rung does NOT establish: a TLC `:holds` is about the 28 states of
this one instance; a kernel `:holds` for an inductive step quantifies over the
enumerated input domain and assumes the next state stays in the state type
(hive-domain's `checker.ansatz/strength` says so in its `:fragment`); liveness
is never `:proven`.

### 1. ENUMERATED on a bound (the suite)

The machine is `hive-domain.examples.todo`: three slot lifecycles, a limit of
two live todos, ids never reused, `:gone` final. The SUITE does not run the
Ansatz kernel (rung 0 does). It walks every state reachable from the initial
state, bounded by the declared state domain (or, for a defective twin, which
declares none, by the whole finite state type), and evaluates the 27
invariants and the 96 step laws on every reached state and step. `live`/`done` are typed `0..3` against a limit of 2 **on purpose**:
the headroom keeps an over-limit add inside the type, so the obligation is real
rather than vacuously closed — the `:narrow-type` twin proves exactly that
vacuity by passing everything.


*Test:* `the-invariant-states-are-exactly-the-reachable-ones`,
`every-step-law-holds-on-every-reachable-step`.
*Refuted twins:* `the-defective-twins-are-refused` — over-limit, id-reuse and
resurrect each reach a state that breaks the invariant the good machine keeps.

### 2. REACHABILITY TESTED (the suite; TLC runs in rung 0)

`open-eventually-settled-<r>` is a `:leads-to` law under weak fairness of
`complete-<r>`: every open todo is eventually done or gone. TLC checks it in
rung 0 (stamp `:model-checked`); the suite runs neither TLC nor recife. What
the suite runs is the bounded walk of rung 1: the reachable state set must
equal the 28 declared invariant states.

*Test:* the same two tests (they enumerate the real transition relation), and
`every-twin-walk-is-bounded-by-its-state-type`.

### 3. TYPE-CHECKED — TypedClojure, Malli, exhaustive `adt-case`

`generated/typed_anns.cljc` is the typed vocabulary (`clojure -M:facets:typed`
with `typed.clj.checker`). The backend and the UI both dispatch the generated
sums through `adt-case`, which **fails at macro-expansion** on a missing or
unknown arm — so a fifth command in the proto is a compile error in two files,
not a runtime surprise.

*Test:* `the-generated-adts-are-closed-and-exhaustive`,
`the-ui-matches-every-reply-arm-exhaustively`.

### 4. FLOW-CHECKED — information-flow control

`(:flow/lattice [:public :internal :personal])` orders the levels. The user's
note is the only `:personal` field; the counts are `:public`; `:next` is
`:internal`. The one narrowing flow (the allocator deciding which public slot
opens) is declassified with a written reason, and every transition declares its
`:derives` — computed from its own guard, so the declaration cannot drift.

*Test:* `the-flow-lattice-is-checked-and-clean` (including removing the lattice
and getting `:no-lattice` by name).

### 5. COMPAT-CHECKED — ArchiCorC / behavioural subtyping

The UI *requires* and the backend *provides*. The UI demands more of its input
(slot in 1..3, it draws at most three rows) and settles for less of the answer;
the backend accepts any int and promises a typed refusal. Both obligations
lower. A provider that weakens its precondition gets a counterexample.

*Test:* `the-ui-required-contract-is-met-by-the-provided-one`.

### 6. REFINEMENT-CHECKED — Hoare triples

`spec/triples` states `{P} stmt {Q}` per command and slot: twelve triples, every
side condition stated, none refused. A triple whose frame drops a written slot
is refused rather than silently accepted.

*Test:* `the-refinement-triples-are-stated-and-complete`.

### 7. TRACED — Datalog

Every accepted **and refused** command is journaled with its command, slot and
outcome, so the record is queryable and the agent reads the same history a human
does.

*Test:* `a-human-and-an-agent-drive-the-same-proved-machine`,
`the-proved-limits-refuse-with-a-typed-refusal-adt`.

### 7b. BOUNDARY-VALIDATED — tool `:input`

Every mutating tool declares `:input (backend/command-input arm)`: exactly
`{:command {<its own arm> payload}}`, closed at every level, the payload the
proto's own message schema from `generated/domain.cljc` with the slot narrowed
to `backend-provided`'s precondition (`slot >= 1`) and an add's text non-empty;
`todos_state` takes `{}`. The autonomous runtime refuses a non-conforming call
as `:invalid-args` before the handler runs, so it never reaches the machine or
the journal. The out-of-model slot (`slot > 3`) still passes the boundary and is
the machine's typed `out-of-slots` refusal, as the compat pair promises.

*Test:* `proved-todo.boundary-test`.

### 8. E2E-DRIVEN — autonomous

The agent calls `todos_add` / `todos_complete` / `todos_reopen` / `todos_remove`
/ `todos_state`; the human's dispatcher produces the same `TodoCommand` and goes
through the same `execute`. One machine, two callers.

*Test:* the (c) group, plus (d) which asserts no UI/backend drift in either
direction: five tools, five affordances, and the spec's own table agreeing with
both.

## What is deliberately refused

An over-limit add, a reopen of a removed id and an out-of-range slot are *not*
exceptions and *not* silent no-ops: each is an ADT refusal value of the same
`TodoReply` oneof the success path uses, rendered by the UI as a banner and
journaled as unaccepted. `a-removed-id-never-returns-and-reopen-says-so` pins
that the refusal is the *machine's* answer, not the boundary's guess.

## Reading the code

`backend/apply-command` is the whole decision surface. It is one `adt-case` over
four arms; each arm asks the machine a guard question and either steps or
refuses. `transition-for` is the only place a command is turned into a
transition, and a remove picks the open or done transition from the state, which
is what makes "never resurrect" structural rather than a convention.
