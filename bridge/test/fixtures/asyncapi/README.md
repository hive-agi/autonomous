# AsyncAPI fixtures

The event bus of Larkfield Library, a library that does not exist. The files
were written for the `autonomous.asyncapi` tests and describe no real system.
Edit them together with the tests that read them.

| file | holds |
|---|---|
| `library-events.yaml` | the root document: six channels, one operation each |
| `schemas/members.json` | payloads as `$defs`, one of them with `if`/`then`/`else` |
| `schemas/joining.json` | a payload whose `$defs` refer to each other |

The document declares no `lending.fine.*` channel on purpose. The tests
subscribe to `lending.fine.*.entry` anyway: a wildcard may be watched before
the document names its subjects, and it then has no schema to validate with.
