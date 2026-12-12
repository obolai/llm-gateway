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

LINE=$(kubectl -n llm logs deployment/gateway 2>/dev/null \
  | grep "\"event\":\"$EVENT\"" | tail -"$N" | head -1)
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
