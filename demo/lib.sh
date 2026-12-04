#!/usr/bin/env bash
# Shared helpers of the demo scripts. Sourced, never run.
DEMO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$DEMO_DIR/.." && pwd)"
BASE="${GOVERNANCE_URL:-http://localhost:8080}"
CONSOLE="${CONSOLE_URL:-http://localhost:3000}"
STATE_DIR="${TMPDIR:-/tmp}/governance-demo"
mkdir -p "$STATE_DIR"

if [ -t 1 ]; then
  BOLD=$'\033[1m'; DIM=$'\033[2m'; RED=$'\033[31m'; GREEN=$'\033[32m'; YELLOW=$'\033[33m'; RESET=$'\033[0m'
else
  BOLD=""; DIM=""; RED=""; GREEN=""; YELLOW=""; RESET=""
fi

compose() { COMPOSE_PROFILES=simulators docker compose -f "$ROOT/deploy/docker-compose.yml" "$@"; }

# Access token of a mock login user (dev-1 | approver-1 | admin-1 | outsider), kept for ten minutes.
token() {
  local user="$1" cache="$STATE_DIR/token-$1"
  if [ -n "$(find "$cache" -mmin -10 2>/dev/null)" ]; then cat "$cache"; return; fi
  "$ROOT/deploy/scripts/token.sh" "$user" > "$cache.new"
  mv "$cache.new" "$cache"
  cat "$cache"
}

# api <user> <curl args...>: prints the body, then the HTTP code on the last line.
api() {
  local user="$1"; shift
  curl -sS -w '\n%{http_code}' -H "Authorization: Bearer $(token "$user")" "$@"
}

colour_of() {
  case "$1" in
    COMPLETED|ALLOW|ACCEPTED|APPROVED|DRY_RUN_COMPLETED) printf '%s' "$GREEN";;
    *DENIED*|*REJECTED*|FAILED|DENY|ERROR|STALE_PLAN|APPROVAL_EXPIRED|EVALUATION_ERROR) printf '%s' "$RED";;
    PENDING_APPROVAL*|REQUIRE_APPROVAL) printf '%s' "$YELLOW";;
    *) printf '%s' "$BOLD";;
  esac
}

# Findings of a v1 answer or of one decision, one per line.
print_violations() {
  jq -r '(.violations // [])[] |
    "    - \(.policyId): \(.message)" +
    (if .exempted == true then "  [lifted by an exception]"
     elif .severity == "HARD_DENY" or .bypassable == false then "  [no exception can lift this]"
     elif .bypassable == true then "  [an exception can lift this]"
     else "" end)'
}

# The plan, the decisions and the failure reason of a request, read as the given user.
print_outcome() {
  local id="$1" as="$2" plan view reason
  plan="$(api "$as" "$BASE/api/v1/requests/$id/plan")"
  if [ "$(tail -n1 <<<"$plan")" = "200" ]; then
    echo "Plan computed by the Orchestrator:"
    sed '$d' <<<"$plan" | jq -r 'if (.actions | length) == 0 then "  (nothing to change)" else .actions[] | "  \(.operation) \(.payload.resourceType // .resourceType) \(.resourceName)" end'
  fi
  echo "Decisions:"
  api "$as" "$BASE/api/v1/requests/$id/decisions" | sed '$d' | jq -c '.[]' | while read -r decision; do
    local stage type label
    stage="$(jq -r '.stage' <<<"$decision")"; type="$(jq -r '.type' <<<"$decision")"
    case "$stage" in REQUEST) label="the request";; ACTION_PLAN) label="the plan   ";; *) label="$stage";; esac
    echo "  $label  $(colour_of "$type")$type${RESET}$(jq -r 'if ((.appliedExceptions // []) | length) > 0 then "  (exception \(.appliedExceptions | join(", ")) applied)" else "" end' <<<"$decision")"
    print_violations <<<"$decision"
    jq -r '(.approvalRequirements // [])[] | "    - \(.policyId): \(.message)  [a human must approve]"' <<<"$decision"
    jq -r 'select(.errorMessage != null) | "    - \(.errorMessage)"' <<<"$decision"
  done
  view="$(api "$as" "$BASE/api/v1/requests/$id" | sed '$d')"
  reason="$(jq -r '.failureReason // empty' <<<"$view")"
  [ -z "$reason" ] || echo "${BOLD}$reason${RESET}"
}
