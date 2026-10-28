#!/usr/bin/env bash
# Fail-closed cluster verification after `make up` / `make deploy`.
set -euo pipefail
# --for=create first: `kubectl wait` errors (instead of waiting) while zero
# pods match, and a fresh cluster's controllers need a beat after apply.
kubectl -n llm wait --for=create --for=condition=ready pod -l app=postgres --timeout=120s
kubectl -n llm wait --for=create --for=condition=ready pod -l app=redis --timeout=60s
echo "infra ready"
