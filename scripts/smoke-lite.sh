#!/usr/bin/env bash
# End-to-end smoke through the kind NodePort with a REAL virtual key:
# create ephemeral key via admin api -> per-provider non-stream + stream ->
# forced glm->deepseek failover -> revoke.
set -euo pipefail

BASE="${LLM_PROXY_URL:-http://127.0.0.1:30080}"
ADMIN="${LLM_ADMIN_URL:-http://127.0.0.1:31081}"
GLM_MODEL="${GLM_MODEL:-glm-5.3}"
DEEPSEEK_MODEL="${DEEPSEEK_MODEL:-deepseek-v4-pro}"
GLM_BASE_URL_LIVE="https://open.bigmodel.cn/api/anthropic"
TEAM="smoke-$(date +%s)"

ADMIN_TOKEN="${LLM_ADMIN_TOKEN:-$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.llm-admin-token}' | base64 -d)}"

# A provider participates only when its key exists and is non-empty; absent
# providers are skipped cleanly (the gateway itself routes the same way).
provider_key_len() {
  kubectl -n llm get secret llm-secrets -o jsonpath="{.data.$1}" 2>/dev/null \
    | base64 -d 2>/dev/null | wc -c | tr -d ' '
}
GLM_PRESENT=$(provider_key_len glm-api-key)
DEEPSEEK_PRESENT=$(provider_key_len deepseek-api-key)

MODELS="[\"$GLM_MODEL\"]"
if [ "$DEEPSEEK_PRESENT" -gt 0 ]; then MODELS="[\"$GLM_MODEL\",\"$DEEPSEEK_MODEL\"]"; fi

# One non-streaming exchange; asserts observable usage, never a bare 200.
nonstream() { # model
  curl -fsS "$BASE/v1/messages" \
    -H "authorization: Bearer $KEY" \
    -H "content-type: application/json" \
    -H "anthropic-version: 2023-06-01" \
    -d "{\"model\":\"$1\",\"max_tokens\":16,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}" \
    | python3 -c 'import json,sys; u=json.load(sys.stdin)["usage"]; assert u.get("output_tokens",0)>0, u; print("non-stream OK:", u)'
}

# One streaming exchange; asserts the full SSE envelope arrived.
stream() { # model
  curl -fsSN "$BASE/v1/messages" \
    -H "authorization: Bearer $KEY" \
    -H "content-type: application/json" \
    -H "anthropic-version: 2023-06-01" \
    -d "{\"model\":\"$1\",\"max_tokens\":16,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}" \
    > /tmp/llm-smoke-stream.txt
  grep -q "event: message_start" /tmp/llm-smoke-stream.txt
  grep -q "event: message_stop" /tmp/llm-smoke-stream.txt
  echo "stream OK"
}

# The gauge must return to 0 once streams complete — a leaked gauge under-
# reports concurrency forever. On a quiet cluster this asserts exactly that;
# live user traffic sharing the cluster can legitimately hold it above 0, in
# which case note-and-continue (leak-proofing is asserted deterministically
# per gateway instance in GatewayStreamingTest).
await_streams_drained() {
  for _ in $(seq 1 20); do
    if curl -fsS "$BASE/metrics" | grep -q '^gateway_streams_active 0'; then
      echo "streams_active 0"
      return 0
    fi
    sleep 0.5
  done
  echo "note: streams_active not 0 within 10s — live traffic may be streaming; leak-proofing is pinned in GatewayStreamingTest"
}

echo "== admin healthz"
curl -fsS "$ADMIN/healthz" && echo

echo "== gateway pods loaded the registry"
# Per-pod (the -l multi-pod stream proved unreliable); every serving pod
# parsed the registry at startup or would have exited before going ready.
# Terminating pods from a just-finished rollout are excluded: they can
# vanish between this listing and the logs read, and the swallowed error
# would read as a missing startup line (a false red on every deploy).
FIRST_POD=$(kubectl -n llm get pods -l app=gateway -o json | python3 -c '
import json, sys
ready = [p for p in json.load(sys.stdin)["items"]
         if p["metadata"].get("deletionTimestamp") is None
         and any(c.get("type") == "Ready" and c.get("status") == "True"
                 for c in p["status"].get("conditions", []))]
print(ready[0]["metadata"]["name"])')
LOADED=$(kubectl -n llm logs "$FIRST_POD" 2>/dev/null | grep '"event":"registry_loaded"' || true)
if [ -z "$LOADED" ]; then
  echo "no registry_loaded line in $FIRST_POD logs"
  exit 1
fi
echo "$LOADED"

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
  -d "{\"team\":\"$TEAM\",\"models\":$MODELS,\"dailyBudgetCents\":100}")
KEY=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["key"])')
KEY_ID=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["keyId"])')
echo "key id: $KEY_ID (team $TEAM)"

# The admin request line is the control-plane logger's live evidence.
ADMIN_LINE=""
for _ in $(seq 1 5); do
  ADMIN_LINE=$(kubectl -n llm logs deployment/control-plane --since=2m 2>/dev/null | grep '"event":"request"' | grep '"path":"/keys"' | grep '"status":201' | tail -1 || true)
  if [ -n "$ADMIN_LINE" ]; then
    break
  fi
  sleep 1
done
if [ -z "$ADMIN_LINE" ]; then
  echo "expected a request line for POST /keys (201) in control-plane logs"
  exit 1
fi
echo "admin request logged: $(printf '%s' "$ADMIN_LINE" | cut -c1-120)"

echo "== gateway healthz + metrics"
curl -fsS "$BASE/healthz" && echo
curl -fsS "$BASE/metrics" | grep -q "^# TYPE gateway_requests_total counter$"

echo "== glm pass (non-stream + stream)"
nonstream "$GLM_MODEL"
stream "$GLM_MODEL"
await_streams_drained

# Every gateway pod's recent logs; a terminating pod from a rollout simply
# contributes nothing, because its read fails and the failure is swallowed.
gateway_logs() {
  kubectl -n llm get pods -l app=gateway -o name \
    | while read -r POD; do kubectl -n llm logs "${POD#pod/}" --since=5m 2>/dev/null; done
}

# Filtered by the ephemeral key's id: only this run's requests carry it, so
# live traffic sharing the cluster can neither satisfy nor break the check.
REQUEST_LINE=""
for _ in $(seq 1 10); do
  REQUEST_LINE=$(gateway_logs | grep '"event":"request"' | grep "\"keyId\":\"$KEY_ID\"" | grep '"status":200' | tail -1 || true)
  if [ -n "$REQUEST_LINE" ]; then
    break
  fi
  sleep 1
done
if [ -z "$REQUEST_LINE" ]; then
  echo "expected a request line with status 200 for key id $KEY_ID in gateway logs"
  exit 1
fi
RID=$(printf '%s' "$REQUEST_LINE" | python3 -c 'import json,sys; print(json.loads(sys.stdin.read())["requestId"])')
# A pod that vanished since the listing fails its own log read; its failure
# must not fail the join, which only needs the usage line that was found.
if ! { gateway_logs || true; } | grep "$RID" | grep -q '"inputTokens"'; then
  echo "request $RID has a request line but no usage event carrying its id"
  exit 1
fi
echo "request $RID: log line and usage event joined"

if [ "$DEEPSEEK_PRESENT" -gt 0 ]; then
  echo "== deepseek pass (non-stream + stream)"
  nonstream "$DEEPSEEK_MODEL"
  stream "$DEEPSEEK_MODEL"
  await_streams_drained
else
  echo "skip: deepseek key absent"
  # Fail-closed must be visible, not just tolerated: the startup line is the
  # operator-facing evidence that the provider is excluded from routing.
  NOT_CONFIGURED=$(kubectl -n llm logs "$FIRST_POD" 2>/dev/null | grep '"event":"provider_not_configured","provider":"deepseek"' || true)
  if [ -z "$NOT_CONFIGURED" ]; then
    echo "expected a provider_not_configured line naming deepseek in $FIRST_POD logs"
    exit 1
  fi
  echo "$NOT_CONFIGURED"
fi

if [ "$DEEPSEEK_PRESENT" -gt 0 ]; then
  echo "== forced failover (glm -> deepseek)"
  restore_glm_url() {
    kubectl -n llm set env deployment/gateway GLM_BASE_URL="$GLM_BASE_URL_LIVE" > /dev/null
    kubectl -n llm rollout status deployment/gateway --timeout=120s > /dev/null
  }
  trap restore_glm_url EXIT
  kubectl -n llm set env deployment/gateway GLM_BASE_URL="http://127.0.0.1:1" > /dev/null
  kubectl -n llm rollout status deployment/gateway --timeout=120s > /dev/null

  # glm is now unreachable for every replica; a glm-5.3 request must still
  # succeed — served by the failover pair — and the usage event must say so.
  SERVED=$(curl -fsS "$BASE/v1/messages" \
    -H "authorization: Bearer $KEY" \
    -H "content-type: application/json" \
    -H "anthropic-version: 2023-06-01" \
    -d "{\"model\":\"$GLM_MODEL\",\"max_tokens\":16,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}" \
    | python3 -c 'import json,sys; u=json.load(sys.stdin)["usage"]; assert u.get("output_tokens",0)>0, u; print("served")')
  echo "failover response: $SERVED"
  kubectl -n llm get pods -l app=gateway -o name \
    | while read -r POD; do kubectl -n llm logs "${POD#pod/}" --since=2m 2>/dev/null; done \
    | grep '"routeReason":"failover"' | grep '"inputTokens"' | tail -1 \
    | python3 -c 'import json,sys; e=json.loads(sys.stdin.read()); print("failover metered:", e["provider"], e["providerModel"], e["routeReason"])'
  gateway_logs | grep '"event":"attempt_failed"' | grep '"provider":"glm"' | tail -1 \
    | python3 -c 'import json,sys; e=json.loads(sys.stdin.read()); print("glm attempt failed:", e.get("upstreamStatus") or e.get("error"))'

  restore_glm_url
  trap - EXIT
else
  echo "skip: forced failover (deepseek key absent)"
fi

echo "== revoked key no longer authenticates"
curl -fsS -X DELETE "$ADMIN/keys/$KEY_ID" -H "authorization: Bearer $ADMIN_TOKEN" > /dev/null
# A gateway replica may still authenticate the key from its 60s policy cache,
# so the 401 can lag the revoke by up to the TTL: poll for up to 70s (35 x 2s)
# and only then fail. The curl status is captured inside `if` because `set -e`
# would otherwise abort on a failed connection mid-loop.
STATUS="no-response"
for i in $(seq 1 35); do
  if STATUS=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/v1/messages" \
      -H "authorization: Bearer $KEY" -H "content-type: application/json" \
      -d "{\"model\":\"$GLM_MODEL\",\"max_tokens\":1,\"messages\":[]}"); then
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
