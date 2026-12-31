# Acceptance fixtures

What the acceptance compiler reads, for the catalog of Larkfield Library,
a library that does not exist. They were written for the tests.

| file | input |
|---|---|
| `catalog.yaml` | the route authority, an OpenAPI document |
| `catalog-denial.yaml` | the same routes, where an update also answers a named 403 |
| `common.yaml` | what both documents refer to |
| `catalog_spec.edn` | the wire authority, a file in the form a DomainSpec generator emits |
| `authority.edn` | who may do what, edition 2.4.0 |
| `authority-next.edn` | the edition after it, which the pins refuse |

The tests pin these files by SHA-256. After an edit, run `sha256sum` on the
file and change the pin in the test that names it.
