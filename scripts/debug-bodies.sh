#!/usr/bin/env bash
# Pretty-print a captured debug body from the gateway's logs — the lines
# GATEWAY_DEBUG_BODIES=true writes. The request body is parsed and indented;
# a response body is SSE text and prints as captured. Bodies larger than the
# 64 KiB cap were truncated at capture and may not re-parse — they print raw,
# with the marker naming the full size.
#
# Usage: scripts/debug-bodies.sh [req|resp] [N]   (default: req, latest)
set -euo pipefail

WHAT="${1:-req}"
N="${2:-1}"

case "$WHAT" in
  req)  EVENT="debug_request_body" ;;
  resp) EVENT="debug_response_body" ;;
  *) echo "usage: $0 [req|resp] [N]  (req = a request body as admitted, resp = the response as copied)" >&2
     exit 2 ;;
esac

# Scan every gateway pod — breaker-adjacent state is per replica, and any
# pod may have served the latest request — then take the Nth-most-recent
# matching line across all of them, by the line's own timestamp.
LINE=$(for POD in $(kubectl -n llm get pods -l app=gateway -o jsonpath='{.items[*].metadata.name}'); do
    kubectl -n llm logs "pod/$POD" 2>/dev/null | grep "\"event\":\"$EVENT\"" | while IFS= read -r l; do
      ts=$(printf '%s' "$l" | python3 -c 'import json,sys; print(json.loads(sys.stdin.read())["time"])')
      printf '%s %s\n' "$ts" "$l"
    done
  done | sort | tail -"$N" | head -1 | cut -d' ' -f2-)
if [ -z "$LINE" ]; then
  echo "no $EVENT line found — is GATEWAY_DEBUG_BODIES=true and LOG_LEVEL=DEBUG on the gateway?" >&2
  exit 1
fi

echo "$LINE" | python3 -c '
import json, sys
d = json.loads(sys.stdin.read())
print("requestId=%s bytes=%s" % (d["requestId"], d.get("bytes")))
body = d["body"]
try:
    print(json.dumps(json.loads(body), indent=2))
except Exception:
    print(body)'
