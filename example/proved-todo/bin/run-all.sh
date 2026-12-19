#!/usr/bin/env bash
# The three runs the README reports, one JVM at a time, logs under target/:
# the mutated guard (must exit 1), the test ladder, then the full bundle.
cd "$(dirname "$0")/.."
mkdir -p target
timeout 2400 bin/evidence.sh mutant > target/mutant.log 2>&1; echo "EXIT=$?" >> target/mutant.log
timeout 2400 bin/evidence.sh suite > target/suite.log 2>&1; echo "EXIT=$?" >> target/suite.log
timeout 7200 bin/evidence.sh bundle > target/bundle.log 2>&1; echo "EXIT=$?" >> target/bundle.log
