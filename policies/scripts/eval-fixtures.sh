#!/usr/bin/env bash
# Evaluates every tests/fixtures/inputs/<name>.json through data.governance.core.evaluation (contract 4.0) with all six
# bundles loaded and compares the final decision to tests/fixtures/expected/<name>.json. The detection document of the
# same input is evaluated too and must report the same completeness.
#   eval-fixtures.sh                    bundle sources under bundles/
#   eval-fixtures.sh --artifacts DIR    the six built tarballs <name>-<revision>.tar.gz in DIR (relative to the repo root)
#   eval-fixtures.sh --out DIR          also write each decision to DIR/<name>.json and each detection document to
#                                       DIR/detection/<name>.json (schema checks read them)
#   eval-fixtures.sh --update           rewrite the expected files from the current sources (review the diff!)
# A fixture whose decision is undefined fails: with all six bundles loaded the document always exists.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
OPA=scripts/opa.sh
BUNDLES="core manifests naming quotas resources changes"
artifacts="" out="" update=0
while [ $# -gt 0 ]; do
  case "$1" in
    --artifacts) artifacts="$2"; shift 2 ;;
    --out) out="$2"; shift 2 ;;
    --update) update=1; shift ;;
    *) echo "usage: $0 [--artifacts DIR] [--out DIR] [--update]" >&2; exit 2 ;;
  esac
done
bundle_args=()
for b in $BUNDLES; do
  if [ -n "$artifacts" ]; then
    files=$(ls "$artifacts"/"$b"-*.tar.gz 2>/dev/null | grep -v '\.sha256$' || true)
    [ "$(wc -l <<< "$files" | tr -d ' ')" = 1 ] && [ -n "$files" ] || { echo "expected exactly one $b-<revision>.tar.gz in $artifacts" >&2; exit 1; }
    bundle_args+=(-b "$files")
  else
    bundle_args+=(-b "bundles/$b")
  fi
done
[ -n "$out" ] && mkdir -p "$out/detection"
status=0
count=0
for f in tests/fixtures/inputs/*.json; do
  name=$(basename "$f" .json)
  count=$((count + 1))
  raw=$($OPA eval "${bundle_args[@]}" -i "$f" --format=json --strict-builtin-errors 'data.governance.core.evaluation')
  actual=$(python3 -c '
import json, sys
r = json.loads(sys.argv[1])
if "errors" in r:
    sys.exit("opa eval failed: " + json.dumps(r["errors"]))
try:
    doc = r["result"][0]["expressions"][0]["value"]
    v = doc[sys.argv[2]]
except (KeyError, IndexError):
    sys.exit(sys.argv[2] + " is undefined (are all six bundles loaded?)")
print(json.dumps(v, indent=2, sort_keys=True))
' "$raw" decision) || { echo "FAIL $name: $actual"; status=1; continue; }
  detection=$(python3 -c '
import json, sys
doc = json.loads(sys.argv[1])["result"][0]["expressions"][0]["value"]
d, v = doc["decision"], doc["violations"]
if d["evaluationComplete"] != v["evaluationComplete"] or d["missingContext"] != v["missingContext"]:
    sys.exit("detection and decision disagree on completeness")
print(json.dumps(v, indent=2, sort_keys=True))
' "$raw") || { echo "FAIL $name: $detection"; status=1; continue; }
  if [ -n "$out" ]; then printf '%s\n' "$actual" > "$out/$name.json"; printf '%s\n' "$detection" > "$out/detection/$name.json"; fi
  expected="tests/fixtures/expected/$name.json"
  if [ $update -eq 1 ]; then
    printf '%s\n' "$actual" > "$expected"
    echo "updated $expected ($(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["outcome"])' "$actual"))"
    continue
  fi
  if [ ! -f "$expected" ]; then echo "FAIL $name: $expected missing (run with --update and review)"; status=1; continue; fi
  if ! verdict=$(python3 -c '
import difflib, json, sys
actual = json.loads(sys.argv[1])
expected = json.load(open(sys.argv[2]))
if actual != expected:
    a = json.dumps(actual, indent=2, sort_keys=True).splitlines()
    e = json.dumps(expected, indent=2, sort_keys=True).splitlines()
    sys.exit("\n".join(difflib.unified_diff(e, a, "expected", "actual", lineterm="")))
print(actual["outcome"] + ("" if actual["evaluationComplete"] else " (incomplete)"))
' "$actual" "$expected" 2>&1); then
    echo "FAIL $name:"; echo "$verdict" | sed 's/^/    /'; status=1
  else
    echo "ok   $name -> $verdict"
  fi
done
[ $count -gt 0 ] || { echo "no fixtures under tests/fixtures/inputs" >&2; exit 1; }
[ $status -eq 0 ] && [ $update -eq 0 ] && echo "fixtures OK ($count evaluated)"
exit $status
