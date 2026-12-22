Fixture for `autonomous.protobuf` tests: a small annotated service tree
(`acme/widgets/v1/widgets.proto`) beside a copy of
`proto/autonomous/v1/options.proto`, and `image.json`, what
`buf build -o image.json` wrote from it in this directory.

Refresh by re-running `buf build -o image.json` (and `buf format -w .`,
`buf lint`) here. Keep the copy of `options.proto` in step with
`proto/autonomous/v1/options.proto`. `buf.yaml` pins module path `.`; the
tree builds standalone without the repository's root `buf.yaml`.
