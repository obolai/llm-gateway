# llm-proxy

An Anthropic-compatible LLM gateway in plain Java. Point any Claude-protocol
client at it — Claude Code included — and it routes to GLM or DeepSeek with
virtual keys, per-key model allowlists, failover, and per-request metering,
while forwarding the request body byte-for-byte.

No Spring, no frameworks: JDK 25, virtual threads, Jackson, Gradle. State
lives in Postgres; the two services never call each other on the request path.

## What it does

- **Speaks the Messages API** — streaming and non-streaming — and answers with
  Anthropic-shaped errors. The one sanctioned body rewrite is the `model`
  field: your requested id is mapped to the provider's model id, everything
  else is forwarded untouched (guarded by a golden-bytes test, because body
  re-serialization silently kills provider prompt-cache hits).
- **Virtual keys** — a Postgres control plane issues `sk-llm-…` keys, stored
  SHA-256-hash-only, with per-key model allowlists (enforced at the gateway)
  and daily-budget / rpm fields. Every admin mutation writes an audit row.
- **Model registry** — `model-registry/registry.yaml` maps logical model ids
  to providers, wire model ids, failover pairs, and prices. Claude-family
  aliases (`claude-opus-4-7` → `glm-5.3`) keep Claude-protocol clients working
  unmodified.
- **Resilience** — if the home provider fails, the request retries on its
  failover pair with the model re-spliced; a circuit breaker opens after five
  consecutive failures and probes to close after ~30 s. Provider calls have a
  60 s first-byte timeout; an established stream never times out.
- **Metering and logs** — one usage event per request on stdout, one JSON
  request line per request on stderr, joined by a gateway-generated request
  id. Provider outages are told apart from bad keys; token counts never touch
  the log stream.

## Quickstart (kind)

Prerequisites: JDK 25, Docker, kind, kubectl. Tests also need Docker
(Testcontainers Postgres).

```bash
GLM_API_KEY=your-key make up      # kind cluster + Postgres + Redis + secrets
make deploy                       # build, load, roll out, end with a live smoke
```

`make deploy` ends with `smoke-lite green`: it mints an ephemeral team and
key, makes real non-stream + stream calls, forces a GLM→DeepSeek failover
(when a DeepSeek key exists), and revokes the key. The gateway answers on
NodePort 30080, the admin API on 31081.

## Point a client at it

```bash
LLM=control-plane/build/install/llm-admin/bin/llm
ADMIN_TOKEN=$(kubectl -n llm get secret llm-secrets \
  -o jsonpath='{.data.llm-admin-token}' | base64 -d)

LLM_ADMIN_TOKEN=$ADMIN_TOKEN $LLM --url http://127.0.0.1:31081 team create --name personal
LLM_ADMIN_TOKEN=$ADMIN_TOKEN $LLM --url http://127.0.0.1:31081 key create --team personal --models '*'
```

The key is printed once. Then, for Claude Code:

```json
"env": {
  "ANTHROPIC_BASE_URL": "http://127.0.0.1:30080",
  "ANTHROPIC_AUTH_TOKEN": "sk-llm-…"
}
```

Any other Anthropic client works the same way. The full runbook, including
the static-key bootstrap mode and revocation behavior, is in
`docs/notes/phase-2-bootstrap.md`.

## Layout

| Path | What it is |
|---|---|
| `gateway/` | the proxy: auth, registry routing, failover, metering, logging |
| `control-plane/` | admin API + `llm` CLI; sole writer to Postgres |
| `logging/` | `llm.log` — the leveled JSON-lines logger both services share |
| `common/` | data contracts (records + JSON codecs), no logic |
| `model-registry/registry.yaml` | models, providers, failover pairs, prices |
| `deploy/` | kind + kustomize manifests |
| `docs/` | specs, plans, and the SDD standard this repo is built with |

## Model routing

| You request | Provider | Sent as | If that provider fails |
|---|---|---|---|
| `glm-5.3` | GLM | `glm-5.3` | retried on DeepSeek `deepseek-v4-pro` |
| `claude-opus-4-7` | GLM | `glm-5.3` | retried on DeepSeek `deepseek-v4-pro` |
| `deepseek-v4-pro` | DeepSeek | `deepseek-v4-pro` | retried on GLM `glm-5.3` |

A request line records both names plus why it routed:

```json
{"time":"…","level":"INFO","service":"gateway","event":"request",
 "requestId":"req_3fb10bbb…","method":"POST","path":"/v1/messages","status":200,
 "model":"glm-5.3","provider":"glm","providerModel":"glm-5.3","routeReason":"home"}
```

`routeReason` is `home` (primary) or `failover`. Edit the registry, then
`make policy` to re-roll its ConfigMap; the gateway fail-closes at startup if
the file does not parse.

## Configuration

Gateway (env):

| Variable | Default | Notes |
|---|---|---|
| `GATEWAY_PORT` | `8080` | |
| `LLM_AUTH_MODE` | `postgres` | `static` = bootstrap with `GATEWAY_STATIC_KEY` |
| `LLM_PG_URL` / `LLM_PG_USER` / `LLM_PG_PASSWORD` | `jdbc:postgresql://postgres:5432/llm` / `postgres` / — | password required in postgres mode |
| `REGISTRY_PATH` | `/etc/llm/registry/registry.yaml` | |
| `GLM_API_KEY` / `GLM_BASE_URL` | — / `https://open.bigmodel.cn/api/anthropic` | keyless provider is excluded from routing with a WARN |
| `DEEPSEEK_API_KEY` / `DEEPSEEK_BASE_URL` | — / `https://api.deepseek.com/anthropic` | optional |
| `LOG_LEVEL` | `INFO` | `DEBUG`, `WARN`, `ERROR`; read once at startup |

Admin (env): `LLM_ADMIN_PORT` (8081), `LLM_ADMIN_TOKEN` (required),
`LLM_PG_URL` / `LLM_PG_USER` / `LLM_PG_PASSWORD` (required).

Every startup failure is one ERROR line on stderr, then exit code 2 — a
badly configured pod crashes instead of serving rejects.

## Observability

- **stderr** — one JSON object per line: lifecycle (`starting`,
  `registry_loaded`, `listening`), one `request` line per request whatever
  happened, and explanatory lines (`attempt_failed`, `circuit_open`,
  `usage_unparseable`) carrying the same `requestId`.
- **stdout** — data only: one usage event per request (tokens, latencies,
  model, provider, `requestId`). Grep a request id across both streams to see
  a request's line and its metered usage.
- Secrets never reach a log line: keys, headers, and payload bytes are
  excluded by design, and a build-time gate fails the build on any raw print.

## Development

```bash
./gradlew check     # all module tests + coverage gates (>= 80%)
make test           # same, via Gradle
make smoke-lite     # end-to-end through the kind NodePort
```

Engineering rules live in `AGENTS.md`. This repo is built spec-first:
`docs/sdd-standard.md` defines the process, and `docs/specs/` holds the
decision log every behavioral change amends. Status and roadmap notes live
in the specs; the usage-ledger (Redis-backed spend aggregation per key and
team) is the next major piece, as is session-affinity routing.

## License

Apache-2.0 — see [LICENSE](LICENSE).
