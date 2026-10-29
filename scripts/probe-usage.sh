#!/usr/bin/env bash
# Dialect spike: what usage fields does GLM's Anthropic-compatible endpoint
# actually return, with and without cache_control, streamed and not? Two
# non-streaming turns on the same prefix, then the streaming dialect.
set -euo pipefail

KEY="${GLM_API_KEY:?GLM_API_KEY must be set}"
BASE="${GLM_BASE_URL:-https://open.bigmodel.cn/api/anthropic}"
MODEL="${GLM_MODEL:-glm-5.3}"

BODY=$(cat <<EOF
{
  "model": "$MODEL",
  "max_tokens": 32,
  "system": [{"type": "text", "text": "You are a terse assistant.", "cache_control": {"type": "ephemeral"}}],
  "messages": [{"role": "user", "content": "Reply with exactly: OK"}]
}
EOF
)

STREAM_BODY=$(cat <<EOF
{
  "model": "$MODEL",
  "max_tokens": 32,
  "stream": true,
  "system": [{"type": "text", "text": "You are a terse assistant.", "cache_control": {"type": "ephemeral"}}],
  "messages": [{"role": "user", "content": "Reply with exactly: OK"}]
}
EOF
)

echo "== turn 1 (cold)"
curl -fsS "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "$BODY" | python3 -m json.tool

echo "== turn 2 (same prefix — cache should hit if supported)"
curl -fsS "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "$BODY" | python3 -m json.tool

echo "== turn 3 (streaming)"
curl -fsSN "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "$STREAM_BODY" | tee /tmp/glm-probe-stream.txt
echo
# Observational, not an assertion: show which usage-bearing SSE events the
# dialect actually emits. Only curl failing is fatal (set -euo pipefail).
grep -E "message_start|message_delta" /tmp/glm-probe-stream.txt || true
