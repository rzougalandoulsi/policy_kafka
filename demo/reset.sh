#!/usr/bin/env bash
# Returns to the starting point of the demo: everything is stopped and wiped, then set up again.
# A full reset is the only safe one: the simulators keep their state in memory and the database has no volume.
#   demo/reset.sh           reset without rebuilding (about two minutes)
#   demo/reset.sh --build   reset and rebuild the jars and the policy bundles
set -euo pipefail
cd "$(dirname "$0")"
if [ "${1:-}" = "--build" ]; then exec ./setup.sh; else exec ./setup.sh --no-build; fi
