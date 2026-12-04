#!/usr/bin/env bash
# Votes on the approval of the last submitted request (or of the request given), then follows the request.
#   demo/approve.sh                    approver-1 approves the last request
#   demo/approve.sh reject             approver-1 rejects it
#   demo/approve.sh approve --as dev-1 the requester tries to approve their own request (refused)
#   demo/approve.sh approve --request <id>
set -euo pipefail
. "$(dirname "$0")/lib.sh"

VERDICT="APPROVE"; AS="approver-1"; ID="$(cat "$STATE_DIR/last-request" 2>/dev/null || true)"
while [ $# -gt 0 ]; do
  case "$1" in
    approve) VERDICT="APPROVE"; shift;;
    reject) VERDICT="REJECT"; shift;;
    --as) AS="$2"; shift 2;;
    --request) ID="$2"; shift 2;;
    *) echo "unknown option: $1" >&2; exit 1;;
  esac
done
[ -n "$ID" ] || { echo "no request to vote on: run demo/run.sh first or pass --request <id>" >&2; exit 1; }

# The case is looked up as approver-1, so the vote of another user is the only thing that user is asked.
APPROVAL="$(api approver-1 "$BASE/api/v1/approvals?status=PENDING" | sed '$d' | jq -r --arg r "$ID" '.[] | select(.requestId == $r) | .id' | head -n1)"
[ -n "$APPROVAL" ] || { echo "request $ID has no pending approval" >&2; exit 1; }

echo "${BOLD}$AS votes $VERDICT${RESET}  ${DIM}approval $APPROVAL of request $ID${RESET}"
RESP="$(api "$AS" -H 'Content-Type: application/json' -d "{\"verdict\":\"$VERDICT\",\"comment\":\"demo\"}" "$BASE/api/v1/approvals/$APPROVAL/decisions")"
CODE="$(tail -n1 <<<"$RESP")"; BODY="$(sed '$d' <<<"$RESP")"
if [ "$CODE" != "200" ]; then
  echo "${RED}HTTP $CODE  vote refused${RESET}  $(jq -r '[.code, .message] | map(select(. != null)) | join(": ")' <<<"$BODY" 2>/dev/null || echo "$BODY")"
  exit 0
fi
echo "${GREEN}HTTP 200${RESET}  approval is now $(jq -r '.approval.status' <<<"$BODY")"

LAST=""; START=$SECONDS
while [ $((SECONDS - START)) -lt 90 ]; do
  STATUS="$(api approver-1 "$BASE/api/v1/requests/$ID" | sed '$d' | jq -r '.status')"
  [ "$STATUS" = "$LAST" ] || { echo "  $(colour_of "$STATUS")$STATUS${RESET}"; LAST="$STATUS"; }
  case "$STATUS" in COMPLETED|FAILED|*REJECTED*|*DENIED*|STALE_PLAN|APPROVAL_EXPIRED|CANCELLED) break;; esac
  sleep 1
done
print_outcome "$ID" approver-1
echo "${DIM}$CONSOLE/requests/$ID${RESET}"
