# Phase 2 bootstrap — migrate your Claude Code to a virtual key

Phase 2 replaced the phase-1 static gateway key with virtual keys issued by the
control-plane admin API; the gateway now reads key policy from Postgres through
a 60s cache (spec D4). This note is the runbook for moving your own Claude Code
onto a personal virtual key. Run everything from the repo root; the shell
snippets assume sequential pasting.

## 0. Prereq — cluster up with your real provider key

The kind cluster maps two localhost NodePorts: 30080 (gateway) and 31081
(control-plane admin). Each is the node-level port of a Service on port 80,
which targets the container's own port — so the same traffic has three names
depending on where you stand:

| From | Gateway | Admin |
|---|---|---|
| the host | `127.0.0.1:30080` | `127.0.0.1:31081` |
| inside the cluster | `gateway.llm.svc:80` | `control-plane.llm.svc:80` |
| inside the pod | `:8080` | `:8081` |

NodePorts live in 30000–32767, the band just below Linux's ephemeral port range,
so a service port cannot collide with an outgoing connection's source port. The
host↔node mapping is fixed at cluster creation: a cluster made before the 31081
mapping existed needs one `make down` first, and changing the mapping means
recreating the cluster and losing Postgres. On a cluster that already has it,
`make up` simply refreshes the `llm-secrets` values.

```
GLM_API_KEY=<real key> make up && make deploy
```

`make deploy` finishes with `smoke-lite`, which mints an ephemeral team+key and
makes a real provider call — with a live GLM key it should end in
`smoke-lite green`. Caveat: a re-up with an unchanged image tag does not
restart running pods, so they keep the old secret values; bounce them once:

```
kubectl -n llm rollout restart deployment/gateway deployment/control-plane
```

Export two shell variables used by every snippet below:

```
ADMIN_TOKEN=$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.llm-admin-token}' | base64 -d)
LLM=control-plane/build/install/llm-admin/bin/llm
```

## 1. Create your personal key

The admin API rides the localhost NodePort; `--url` is required because the CLI
defaults to `http://127.0.0.1:8081`. The team must exist first — creating a key
for an unknown team returns 404 `team_not_found`:

```
LLM_ADMIN_TOKEN=$ADMIN_TOKEN $LLM --url http://127.0.0.1:31081 team create --name personal
LLM_ADMIN_TOKEN=$ADMIN_TOKEN $LLM --url http://127.0.0.1:31081 key create --team personal --models '*'
```

Re-run note: `team create` exits 1 with `error 409 conflict` if the team
already exists — skip it and continue with `key create`.

Copy the printed key — `key: sk-llm-…  (store it now — shown once)` — it is
stored only as a SHA-256 hash afterwards (D11). `--models '*'` allows every
model; add `--daily-budget <dollars>` or `--rpm <n>` for caps. `llm keys` lists
the key ids with team, models, budget, and revoked state.

## 2. Point Claude Code at the new key

In `~/.claude/settings.json` replace only the token; base URL and model stay
as they were in phase 1:

```json
"env": {
  "ANTHROPIC_BASE_URL": "http://127.0.0.1:30080",
  "ANTHROPIC_AUTH_TOKEN": "sk-llm-…your new key…"
}
```

## 3. Verify through live traffic

Start a fresh claude session, make a couple of turns, then:

```
kubectl -n llm logs deployment/gateway | grep keyId | tail -3
```

Each request logs one usage JSON line. `"keyId"` is now your numeric virtual
key id (phase-1 static mode logged `"keyId":"0"`), and `cacheReadTokens` grows
above 0 from turn 2 — GLM caches by prefix automatically (see
`docs/notes/glm-usage-dialect.md`). The gateway runs two replicas and
`logs deployment/gateway` picks one; rerun if you hit the idle replica.

## 4. Revoke test (optional)

```
LLM_ADMIN_TOKEN=$ADMIN_TOKEN $LLM --url http://127.0.0.1:31081 key revoke <id>
```

(`<id>` from `llm keys`.) Within 60s — the gateway's policy cache TTL, spec D4
— claude starts receiving 401 `invalid or missing API key`. Reissue per step 1
to continue working.

## Cleanup after failed smoke runs

Every `smoke-lite` run — including failed ones; the script has no cleanup trap
— leaves an orphaned `smoke-<timestamp>` team plus its key row in the dev
database. Dummy-key deploy/smoke runs accumulate the same litter. Harmless
(keys are hash-only), but `llm keys` lists them all and `llm key revoke <id>`
retires them. There is no hard delete: a revoked key stops authenticating
within the 60s cache TTL, and a team without live keys is an inert row.

## Fallback — restore phase-1 static-key auth

If virtual-key auth misbehaves, flip the gateway back to the static key, which
is still wired from the `gateway-static-key` secret value:

```
kubectl -n llm set env deployment/gateway LLM_AUTH_MODE=static
kubectl -n llm rollout status deployment/gateway --timeout=120s
```

Set `ANTHROPIC_AUTH_TOKEN` to the static key (`kubectl -n llm get secret
llm-secrets -o jsonpath='{.data.gateway-static-key}' | base64 -d`) and claude
works as in phase 1. A later `make deploy` reverts the flip from the manifest;
to go back sooner, `kubectl -n llm set env deployment/gateway
LLM_AUTH_MODE=postgres` and wait for the rollout again.
