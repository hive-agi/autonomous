# OpenAPI fixtures

The lending desk of Larkfield Library, a library that does not exist. Both
files were written for the `autonomous.openapi` tests and describe no real
service. Edit them together with the tests that read them.

| file | holds |
|---|---|
| `lending.yaml` | the root document: loans, fines, branches, returns |
| `common.yaml` | shared schemas, parameters, responses and the security scheme |

Cases the documents carry on purpose:

- a `$ref` inside one file, into the sibling file, and from the sibling file
  back into itself
- a `$ref` with a sibling `description`
- `allOf`, typed `additionalProperties`, a property without a type
- bodies: required, optional and inline, multipart (refused at derivation)
- answers: an array at the top, no body, PDF, and two media types on one status
- one operation with `security: []`
