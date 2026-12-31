# autonomous protocol, version 1 — Go example

A small standard-library-only Go implementation of the protocol in
[`doc/protocol.md`](../../doc/protocol.md). It serves every level over HTTP:
`ping`, `manifest`, `call`, `read`, `poll`, `journal`, `lease`, `release`.
No websocket binding (the standard library has none).

## Run

```sh
AUTONOMOUS_TOKEN=secret go run . -kit -addr 127.0.0.1:3000
```

- `-kit` serves the conformance kit of `resources/autonomous/protocol/v1/kit.json`.
- Without `-kit`: a small to-do list (`todo_list`, `todo_add`, `todo_done`)
  and the `todo://items` resource, as a readable example.
- `-addr 127.0.0.1:0` picks a free port and logs it; `-path` sets the URL path
  (default `/autonomous`); `-token-env` names the bearer-token variable.

## Files

- `autonomous.go` — runtime + HTTP transport; `main.go` — kit and to-do apps
- `autonomous_test.go` — concurrent calls, journal and lease under `-race`

## Prove it

```sh
go vet ./... && go test -race ./...
bb conformance --url http://127.0.0.1:3000/autonomous --token-env AUTONOMOUS_TOKEN
```
