#!/usr/bin/env bash
# End-to-end smoke through the kind NodePort: non-stream + stream against the
# deployed gateway. Fails closed on missing config.
set -euo pipefail

BASE="${LLM_PROXY_URL:-http://127.0.0.1:30080}"
KEY="${GATEWAY_STATIC_KEY:-$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.gateway-static-key}' | base64 -d)}"
MODEL="${GLM_MODEL:-glm-4.6}"

echo "== healthz"
curl -fsS "$BASE/healthz" && echo

echo "== non-streaming /v1/messages"
curl -fsS "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "{\"model\":\"$MODEL\",\"max_tokens\":16,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}" \
  | tee /tmp/llm-smoke-nonstream.json
echo
python3 - <<'EOF'
import json
with open("/tmp/llm-smoke-nonstream.json") as f:
    body = json.load(f)
assert body.get("usage", {}).get("input_tokens", 0) > 0, f"no input_tokens in {body}"
print("non-stream OK: usage", body["usage"])
EOF

echo "== streaming /v1/messages"
curl -fsSN "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "{\"model\":\"$MODEL\",\"max_tokens\":16,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}" \
  | tee /tmp/llm-smoke-stream.txt
echo
grep -q "event: message_start" /tmp/llm-smoke-stream.txt
grep -q "event: message_stop" /tmp/llm-smoke-stream.txt
echo "stream OK"

echo "== /metrics"
# The NodePort load-balances each curl to a random replica, so per-replica
# counters observed here are not the counters that served the calls above.
# Assert what every replica exposes uniformly: the counter's TYPE line and
# the streams gauge back at 0 now that both calls have completed.
METRICS="$(curl -fsS "$BASE/metrics")"
grep -q "^# TYPE gateway_requests_total counter$" <<<"$METRICS" || {
  echo "metrics missing gateway_requests_total counter"; exit 1; }
grep -q "^gateway_streams_active 0$" <<<"$METRICS" || {
  echo "metrics missing gateway_streams_active 0"; exit 1; }
echo "smoke-lite green"
