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

Regenerate with `clojure -M:facets:generate`. Run the ladder with
`clojure -M:facets:test` (or a warm REPL: `(require 'proved-todo.full-proof-test :reload)`
then `(clojure.test/run-tests 'proved-todo.full-proof-test)`).

## The verification ladder

Each rung names what it proves, what carries it, and where the test for it is.

### 1. PROVEN — Ansatz Lean 4 kernel

The machine is `hive-domain.examples.todo`: three slot lifecycles, a limit of
two live todos, ids never reused, `:gone` final. Its 27 invariants are proven
inductive by the kernel (initial state plus every transition, every invariant as
a hypothesis) and its 96 step laws are `:relation` laws checked on their own
transition. `live`/`done` are typed `0..3` against a limit of 2 **on purpose**:
the headroom keeps an over-limit add inside the type, so the obligation is real
rather than vacuously closed — the `:narrow-type` twin proves exactly that
vacuity by passing everything.

CBOR carries the kernel's terms; no numeral is serialised as a float.

*Test:* `the-invariant-states-are-exactly-the-reachable-ones`,
`every-step-law-holds-on-every-reachable-step`.
*Refuted twins:* `the-defective-twins-are-refused` — over-limit, id-reuse and
resurrect each reach a state that breaks the invariant the good machine keeps.

### 2. MODEL-CHECKED — TLA+ / Recife, liveness

`open-eventually-settled-<r>` is a `:leads-to` law under weak fairness of
`complete-<r>`: every open todo is eventually done or gone. Liveness is never
`:proven`; it is for the model checker. The reachable state set is computed here
and must equal the 28 declared invariant states.

*Test:* the same two tests (they enumerate the real transition relation), plus
the fairness declaration on every `complete-<r>` transition.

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
