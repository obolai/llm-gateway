#!/usr/bin/env bash
# End-to-end smoke through the kind NodePort with a REAL virtual key:
# create ephemeral key via admin api -> gateway non-stream + stream -> revoke.
set -euo pipefail

BASE="${LLM_PROXY_URL:-http://127.0.0.1:30080}"
ADMIN="${LLM_ADMIN_URL:-http://127.0.0.1:31081}"
MODEL="${GLM_MODEL:-glm-5.3}"
TEAM="smoke-$(date +%s)"

ADMIN_TOKEN="${LLM_ADMIN_TOKEN:-$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.llm-admin-token}' | base64 -d)}"

echo "== admin healthz"
curl -fsS "$ADMIN/healthz" && echo

echo "== create ephemeral team"
# POST /keys 404s on an unknown team, so the ephemeral team must exist first.
curl -fsS -X POST "$ADMIN/teams" \
  -H "authorization: Bearer $ADMIN_TOKEN" \
  -H "content-type: application/json" \
  -d "{\"name\":\"$TEAM\"}" > /dev/null

echo "== create ephemeral key"
CREATED=$(curl -fsS -X POST "$ADMIN/keys" \
  -H "authorization: Bearer $ADMIN_TOKEN" \
  -H "content-type: application/json" \
  -d "{\"team\":\"$TEAM\",\"models\":[\"$MODEL\"],\"dailyBudgetCents\":100}")
KEY=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["key"])')
KEY_ID=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["keyId"])')
echo "key id: $KEY_ID (team $TEAM)"

echo "== gateway healthz + metrics"
curl -fsS "$BASE/healthz" && echo
curl -fsS "$BASE/metrics" | grep -q "^# TYPE gateway_requests_total counter$"

echo "== non-streaming /v1/messages"
BODY=$(curl -fsS "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "{\"model\":\"$MODEL\",\"max_tokens\":16,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}")
printf '%s' "$BODY" | python3 -c 'import json,sys; u=json.load(sys.stdin)["usage"]; assert u["input_tokens"]>0, u; print("non-stream OK:", u)'

echo "== streaming /v1/messages"
curl -fsSN "$BASE/v1/messages" \
  -H "authorization: Bearer $KEY" \
  -H "content-type: application/json" \
  -H "anthropic-version: 2023-06-01" \
  -d "{\"model\":\"$MODEL\",\"max_tokens\":16,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}" \
  | tee /tmp/llm-smoke-stream.txt > /dev/null
grep -q "event: message_start" /tmp/llm-smoke-stream.txt
grep -q "event: message_stop" /tmp/llm-smoke-stream.txt
echo "stream OK"

echo "== revoked key no longer authenticates"
curl -fsS -X DELETE "$ADMIN/keys/$KEY_ID" -H "authorization: Bearer $ADMIN_TOKEN" > /dev/null
# A gateway replica may still authenticate the key from its 60s policy cache
# (spec D4), so the 401 can lag the revoke by up to the TTL: poll for up to
# 70s (35 x 2s) and only then fail. The curl status is captured inside `if`
# because `set -e` would otherwise abort on a failed connection mid-loop.
STATUS="no-response"
for i in $(seq 1 35); do
  if STATUS=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/v1/messages" \
      -H "authorization: Bearer $KEY" -H "content-type: application/json" \
      -d "{\"model\":\"$MODEL\",\"max_tokens\":1,\"messages\":[]}"); then
    if [ "$STATUS" = "401" ]; then break; fi
  else
    STATUS="curl-error"
  fi
  sleep 2
done
if [ "$STATUS" != "401" ]; then
  echo "expected 401 after revoke (within the 70s cache-TTL window), got $STATUS"
  exit 1
fi

echo "smoke-lite green"
