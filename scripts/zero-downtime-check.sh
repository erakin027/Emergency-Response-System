#!/usr/bin/env bash
# Sample API health during a deployment. Ctrl-C prints totals.
# Optional: SAMPLES=20 bash scripts/zero-downtime-check.sh [health-url]
set -euo pipefail
HEALTH_URL="${1:-http://$(minikube ip):30080/api/health}"
SAMPLE_LIMIT="${SAMPLES:-0}"
if [[ ! "$SAMPLE_LIMIT" =~ ^[0-9]+$ ]]; then
  echo 'SAMPLES must be a nonnegative integer; 0 samples indefinitely.' >&2
  exit 2
fi
SAMPLE_LIMIT=$((10#$SAMPLE_LIMIT))
ok=0
fail=0
finish() {
  printf '\nResult: OK=%d FAILED=%d\n' "$ok" "$fail"
  if (( fail > 0 )); then exit 1; fi
  exit 0
}
trap finish INT TERM
while true; do
  code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 "$HEALTH_URL" || true)"
  if [[ "$code" == "200" ]]; then
    ok=$((ok+1))
  else
    fail=$((fail+1))
    printf '\n%s got HTTP %s\n' "$(date +%T)" "${code:-000}"
  fi
  printf '\rOK=%d FAILED=%d ' "$ok" "$fail"
  if (( SAMPLE_LIMIT > 0 && ok + fail >= SAMPLE_LIMIT )); then finish; fi
  sleep 0.5
done
