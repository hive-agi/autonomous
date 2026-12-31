# SDKs

An SDK is the [autonomous protocol](../doc/protocol.md) in one file: declare
tools, then serve them over HTTP or dial a bridge.

| | |
|---|---|
| [`js`](js/README.md) | browsers, Node, Deno, Bun, workers; any framework |
| [`python`](python/README.md) | WSGI (Flask, Django), ASGI (FastAPI, Starlette), scripts and workers |

Clojure, ClojureScript and babashka need none: `autonomous.core` is the
reference runtime. Rust, C, Go and Zig can link
[`libautonomous`](../doc/cabi.md).

Neither package is on npm or PyPI yet. Both are a single file without
dependencies: copy it, or install from this repository.

```sh
bb test-sdk            # unit tests and conformance of each, over every transport, with a token and without
bb test-sdk js         # one of them
```

## Writing one for another language

1. Read [the protocol](../doc/protocol.md). `answer(request)` is the whole
   runtime; everything else is plumbing around it.
2. Write a kit program that registers the tools of
   [`kit.json`](../resources/autonomous/protocol/v1/kit.json).
   [`js/conformance/kit.js`](js/conformance/kit.js) does it in fewer than 70 lines.
3. Run `bb conformance` against it until it says `conformant`.
4. Add it to `sdks` in `test/autonomous/e2e/sdk_runner.clj`, and CI keeps it so.
