#!/usr/bin/env bash
# The evidence run of the proved todo machine, as ONE command:
#
#   example/proved-todo/bin/evidence.sh [bundle|smoke|mutant|suite]
#
# bundle (default): the Ansatz kernel and TLC through hive-domain's checker
#   port, then the bundle written to evidence/proved-todo.evidence.edn.
# smoke: the same with a kernel sample (live-bounded + add-3 step laws),
#   bundle in target/. mutant: add-3's guard with its limit conjunct dropped;
#   the run must FAIL (exit 1). suite: the test ladder.
#
# hive-domain's examples/ directory (the todo machine) is not on its git
# dependency's :paths, so it is taken from the git dependency's own checkout.
set -euo pipefail
cd "$(dirname "$0")/.."

mode="${1:-bundle}"
heap="${HEAP:--Xmx3g}"
sha=$(sed -n 's/.*:git\/sha "\([0-9a-f]\{40\}\)".*/\1/p' deps.edn | tail -1)
examples="${GITLIBS:-$HOME/.gitlibs}/libs/hive-domain/hive-domain/$sha/examples"
local_alias="{:aliases {:local {:extra-paths [\"$examples\"]}}}"

mkdir -p classes target
if [ "$mode" = suite ]; then
  clojure -P -M:facets:suite >/dev/null
  exec clojure -J"$heap" -Sdeps "$local_alias" -M:local:facets:suite
fi
clojure -P -M:facets:evidence >/dev/null
exec clojure -J"$heap" -Sdeps "$local_alias" -M:local:facets:evidence "$mode"
