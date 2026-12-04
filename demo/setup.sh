#!/usr/bin/env bash
# Brings the local stack to the starting point of the demo. Run it before the session, not during it.
# It always starts from nothing: containers of an earlier run are removed with their data, because the database
# and the simulators must agree and an old database carries an old policy release.
#   demo/setup.sh              build everything, start the stack, load the policies, prepare team-a
#   demo/setup.sh --no-build   same, without rebuilding the jars and the policy bundles
set -euo pipefail
. "$(dirname "$0")/lib.sh"
BUILD=1; [ "${1:-}" = "--no-build" ] && BUILD=0
step() { echo; echo "${BOLD}== $* ==${RESET}"; }

step "Preflight"
docker info >/dev/null 2>&1 || { echo "Docker is not running." >&2; exit 1; }
for tool in jq curl python3 uuidgen; do command -v "$tool" >/dev/null || { echo "missing tool: $tool" >&2; exit 1; }; done
[ -d "$ROOT/orchestrator-simulator" ] && [ -d "$ROOT/processor-simulator" ] || {
  echo "The simulators are not in this working copy (they are git-ignored). Without them no request gets past SUBMITTED." >&2; exit 1; }
compose down --volumes --remove-orphans >/dev/null 2>&1 || true
for port in 3000 8080 8081 9094 15432 18089; do
  OWNER="$(lsof -nP -iTCP:"$port" -sTCP:LISTEN 2>/dev/null | awk 'NR==2 {print $1" (pid "$2")"}' || true)"
  [ -n "$OWNER" ] || continue
  case "$port" in
    3000|8080) echo "${RED}port $port is in use by $OWNER.${RESET} The console and the API need it. Free it and run setup again; this script never stops another process." >&2; exit 1;;
    *) echo "${YELLOW}port $port is in use by $OWNER.${RESET} The demo does not use it from this machine; Docker decides whether it can still publish it.";;
  esac
done
echo "ok"

if [ "$BUILD" = 1 ]; then
  step "Build the services and the policy bundles"
  (cd "$ROOT" && mvn -q package -DskipTests)
  "$ROOT/policies/build.sh"
fi

step "Start the stack"
compose up --build -d
printf 'waiting for Governance'
for _ in $(seq 1 90); do
  curl -fs "$BASE/actuator/health/liveness" >/dev/null 2>&1 && break
  printf '.'; sleep 4
done
echo
curl -fs "$BASE/actuator/health/liveness" >/dev/null || { echo "Governance did not start; see: docker compose -f deploy/docker-compose.yml logs governance" >&2; exit 1; }
rm -f "$STATE_DIR"/token-* "$STATE_DIR/last-request"

step "Load the policies"
"$ROOT/deploy/scripts/upload-release.sh"
# upload-release.sh returns as soon as one bundle matches; wait until OPA runs the whole release.
printf 'waiting for OPA to run all six bundles'
for _ in $(seq 1 60); do
  [ "$(api admin-1 "$BASE/api/v1/admin/policy-releases/current" | sed '$d' | jq -r '.match and .ready' 2>/dev/null)" = "true" ] && break
  printf '.'; sleep 2
done
echo
[ "$(api admin-1 "$BASE/api/v1/admin/policy-releases/current" | sed '$d' | jq -r '.match and .ready')" = "true" ] || {
  echo "OPA does not run the release; see: docker compose -f deploy/docker-compose.yml logs opa" >&2; exit 1; }

step "Save team-a so it shows on the Teams page"
if true; then
  RESP="$(api admin-1 -X PUT -H 'Content-Type: application/json' \
    -d '{"authorizedPrefixes":["team-a."],"quotas":{},"allowedRoles":[],"environments":{},"comment":"demo setup"}' "$BASE/api/v1/admin/teams/team-a")"
  [ "$(tail -n1 <<<"$RESP")" = "200" ] || { echo "could not save team-a: $RESP" >&2; exit 1; }
  echo "team-a saved with prefix team-a."
fi

step "Create the production topic that step 03 deletes"
"$DEMO_DIR/run.sh" 00
[ "$(api dev-1 "$BASE/api/v1/requests/$(cat "$STATE_DIR/last-request")" | sed '$d' | jq -r '.status')" = "COMPLETED" ] || {
  echo "the production topic was not created; step 03 will not work" >&2; exit 1; }

step "Ready"
curl -s "$BASE/actuator/health/readiness" | jq -r '"readiness: \(.status)"'
cat <<EOF_READY
Console:            $CONSOLE   ("Sign in with OIDC" signs you in as admin-1)
Approver window:    open $CONSOLE in a second browser profile, choose the token form and paste:

$(token approver-1)

First step:         demo/run.sh 01
EOF_READY
