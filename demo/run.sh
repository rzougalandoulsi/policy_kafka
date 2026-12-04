#!/usr/bin/env bash
# Submits the manifest of one demo step and follows the request until it ends or waits for a human.
#   demo/run.sh 01                 submit demo/manifests/01-*.json as dev-1
#   demo/run.sh 02 --as outsider   submit as another user
#   demo/run.sh 01 --key demo-1    choose the Idempotency-Key (send it twice to show a replay)
#   demo/run.sh 01 --dry-run       ask what would happen, without executing anything
set -euo pipefail
. "$(dirname "$0")/lib.sh"

[ $# -ge 1 ] || { sed -n '2,6p' "$0" | sed 's/^# \{0,1\}//'; echo; echo "Steps:"; (cd "$DEMO_DIR/manifests" && ls | sed 's/\.json$//; s/^/  /'); exit 1; }
STEP="$1"; shift
AS="dev-1"; KEY="$(uuidgen)"; DRY_RUN=0
while [ $# -gt 0 ]; do
  case "$1" in
    --as) AS="$2"; shift 2;;
    --key) KEY="$2"; shift 2;;
    --dry-run) DRY_RUN=1; shift;;
    *) echo "unknown option: $1" >&2; exit 1;;
  esac
done

FILE=""
for candidate in "$DEMO_DIR/manifests/$STEP.json" "$DEMO_DIR"/manifests/"$STEP"-*.json; do
  [ -f "$candidate" ] && { FILE="$candidate"; break; }
done
[ -n "$FILE" ] || { echo "no manifest for step '$STEP' in demo/manifests" >&2; exit 1; }

echo "${BOLD}Step $(basename "$FILE" .json)${RESET}  ${DIM}$(jq -r '"\(.teamId) / \(.repositoryId) / \(.environment)"' "$FILE"), sent by $AS${RESET}"
jq -r '.resources | (.topics[]? | "  topic  \(.name)  (\(.partitions) partitions)"), (.rbac[]? | "  role   \(.role) for \(.principal) on \(.resource)")' "$FILE"
[ "$(jq '[.resources.topics[]?, .resources.rbac[]?] | length' "$FILE")" != "0" ] || echo "  (no resources: everything this repository owns in this environment is removed)"

if [ "$DRY_RUN" = 1 ]; then
  BODY="$(jq '{mode: "DRY_RUN", teamId, repositoryId, environment, manifest: {resources}}' "$FILE")"
  RESP="$(api "$AS" -H "Idempotency-Key: $KEY" -H 'Content-Type: application/json' -d "$BODY" "$BASE/api/v2/manifests")"
else
  RESP="$(api "$AS" -H "Idempotency-Key: $KEY" -H 'Content-Type: application/json' -d @"$FILE" "$BASE/api/v1/manifests")"
fi
CODE="$(tail -n1 <<<"$RESP")"; BODY="$(sed '$d' <<<"$RESP")"

case "$CODE" in
  202) echo "${GREEN}HTTP 202${RESET}  received, now being checked";;
  200) echo "${GREEN}HTTP 200${RESET}  same request as before, nothing new was started";;
  422) echo "${RED}HTTP 422  refused${RESET}"; print_violations <<<"$BODY"; exit 0;;
  *)   echo "${RED}HTTP $CODE${RESET}  $(jq -r '[.code, .message] | map(select(. != null)) | join(": ")' <<<"$BODY" 2>/dev/null || echo "$BODY")"; exit 0;;
esac

ID="$(jq -r '.requestId' <<<"$BODY")"
echo "$ID" > "$STATE_DIR/last-request"
echo "  ${DIM}request $ID${RESET}"

LAST=""; START=$SECONDS
while [ $((SECONDS - START)) -lt 90 ]; do
  if [ "$DRY_RUN" = 1 ]; then
    VIEW="$(api "$AS" "$BASE/api/v2/requests/$ID" | sed '$d')"
    STATUS="$(jq -r '.status' <<<"$VIEW")"; REASON="$(jq -r '.statusReasonCode // ""' <<<"$VIEW")"; TERMINAL="$(jq -r '.terminal' <<<"$VIEW")"
    [ "$STATUS $REASON" = "$LAST" ] || { echo "  $(colour_of "$STATUS")$STATUS${RESET} $REASON"; LAST="$STATUS $REASON"; }
    [ "$TERMINAL" = "true" ] && break
  else
    STATUS="$(api "$AS" "$BASE/api/v1/requests/$ID" | sed '$d' | jq -r '.status')"
    [ "$STATUS" = "$LAST" ] || { echo "  $(colour_of "$STATUS")$STATUS${RESET}"; LAST="$STATUS"; }
    case "$STATUS" in COMPLETED|FAILED|*REJECTED*|*DENIED*|STALE_PLAN|APPROVAL_EXPIRED|CANCELLED|PENDING_APPROVAL*) break;; esac
  fi
  sleep 1
done

print_outcome "$ID" "$AS"

case "${STATUS:-}" in
  PENDING_APPROVAL*) echo "${YELLOW}Waiting for a human.${RESET} Console: $CONSOLE/approvals   or: demo/approve.sh";;
esac
echo "${DIM}$CONSOLE/requests/$ID${RESET}"
