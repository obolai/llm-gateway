#!/usr/bin/env bash
# Read the bodies GATEWAY_DEBUG_BODIES=true captured from the gateway's logs.
#
#   scripts/debug-bodies.sh req [N]     pretty-print the Nth-most-recent request body
#   scripts/debug-bodies.sh resp [N]    print the Nth-most-recent response (SSE as captured)
#   scripts/debug-bodies.sh dump [N]    write the Nth-most-recent request/response PAIR
#                                      to two pretty JSON files under /tmp and print the paths
#
# Every gateway pod is scanned — any replica may have served the request —
# and lines are ranked by their own timestamp. Bodies larger than the 64 KiB
# capture cap were truncated at capture: they are written as-is with their
# truncation marker and cannot be pretty-parsed.
set -euo pipefail

WHAT="${1:-req}"
N="${2:-1}"

# The Nth-most-recent captured line for one event, across all gateway pods.
pick_line() {
  local event="$1" nth="$2"
  for POD in $(kubectl -n llm get pods -l app=gateway -o jsonpath='{.items[*].metadata.name}'); do
    kubectl -n llm logs "pod/$POD" 2>/dev/null | grep "\"event\":\"$event\"" | while IFS= read -r l; do
      ts=$(printf '%s' "$l" | python3 -c 'import json,sys; print(json.loads(sys.stdin.read())["time"])')
      printf '%s %s\n' "$ts" "$l"
    done
  done | sort | tail -"$nth" | head -1 | cut -d' ' -f2-
}

# The captured line for one event and one requestId, matched by FIELD
# equality in python — a request id can appear inside a later payload's
# text (transcripts quote logs), and grep cannot tell the field from the
# quotation. The id travels as an environment variable, never as
# interpolated source.
line_for() {
  local event="$1" rid="$2"
  for POD in $(kubectl -n llm get pods -l app=gateway -o jsonpath='{.items[*].metadata.name}'); do
    if L=$(kubectl -n llm logs "pod/$POD" 2>/dev/null | grep "\"event\":\"$event\"" | RID="$rid" python3 -c '
import json, os, sys
rid = os.environ["RID"]
for l in sys.stdin:
    try:
        if json.loads(l).get("requestId") == rid:
            print(l, end="")
            sys.exit(0)
    except Exception:
        pass
sys.exit(1)'); then
      printf '%s' "$L"
      return 0
    fi
  done
  return 1
}

case "$WHAT" in
  req|resp)
    EVENT="debug_request_body"; [ "$WHAT" = resp ] && EVENT="debug_response_body"
    LINE=$(pick_line "$EVENT" "$N")
    if [ -z "$LINE" ]; then
      echo "no $EVENT line found — is GATEWAY_DEBUG_BODIES=true and LOG_LEVEL=DEBUG on the gateway?" >&2
      exit 1
    fi
    printf '%s\n' "$LINE" | python3 -c '
import json, sys
d = json.loads(sys.stdin.read())
print("requestId=%s bytes=%s" % (d["requestId"], d.get("bytes")))
body = d["body"]
try:
    print(json.dumps(json.loads(body), indent=2))
except Exception:
    print(body)'
    ;;

  dump)
    # Prefer a COMPLETED pair: while a response streams, its request is the
    # latest line but has no response yet — walk back until both exist.
    REQ_LINE=""
    for K in $(seq "$N" $((N + 8))); do
      CAND=$(pick_line debug_request_body "$K")
      [ -z "$CAND" ] && break
      RID_K=$(printf '%s' "$CAND" | python3 -c 'import json,sys; print(json.loads(sys.stdin.read())["requestId"])')
      if line_for debug_response_body "$RID_K" >/dev/null; then
        REQ_LINE="$CAND"
        break
      fi
    done
    if [ -z "$REQ_LINE" ]; then
      echo "no captured request found — is GATEWAY_DEBUG_BODIES=true and LOG_LEVEL=DEBUG on the gateway?" >&2
      exit 1
    fi
    printf '%s\n%s\n' "$REQ_LINE" "$(line_for debug_response_body \
      "$(printf '%s' "$REQ_LINE" | python3 -c 'import json,sys; print(json.loads(sys.stdin.read())["requestId"])')" \
      || true)" | python3 -c '
import json, sys, os

blocks = sys.stdin.read().strip().split("\n")
req = json.loads(blocks[0])
rid = req["requestId"]
short = rid[:16]
base = "/tmp/debug-%s" % short

def write(path, text):
    with open(path, "w") as f:
        f.write(text)
    print("%s  (%d bytes)" % (path, os.path.getsize(path)))

# Request: one JSON document when it parses; raw with its marker otherwise.
try:
    body = json.dumps(json.loads(req["body"]), indent=2) + "\n"
    write(base + "-request.json", body)
except Exception:
    write(base + "-request.raw", req["body"])
    print("  (truncated at capture — the full request was %s bytes; raw kept)" % req.get("bytes"))

# Response: a single JSON document, or an SSE stream rendered as one pretty
# array of {event, data} frames.
if len(blocks) > 1 and blocks[1]:
    resp = json.loads(blocks[1])
    raw = resp["body"]
    try:
        body = json.dumps(json.loads(raw), indent=2) + "\n"
        write(base + "-response.json", body)
    except Exception:
        frames = []
        event = None
        for ln in raw.split("\n"):
            if ln.startswith("event: "):
                event = ln[7:].strip()
            elif ln.startswith("data: ") and '"usage"' not in ln[:6]:
                try:
                    frames.append({"event": event, "data": json.loads(ln[6:])})
                    continue
                except Exception:
                    pass
                frames.append({"event": event, "data": ln[6:]})
        write(base + "-response.json", json.dumps(frames, indent=2) + "\n")
else:
    print("(no captured response for %s — the request may have failed before a body was copied)" % rid)
'
    ;;

  *)
    echo "usage: $0 [req|resp|dump] [N]" >&2
    exit 2 ;;
esac
