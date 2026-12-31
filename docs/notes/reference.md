# Reference — routing, limits, configuration, metrics

The detailed tables the README summarizes. Operational reference, not
narrative; amend in place when behavior changes.

## Model routing

| You request | Provider | Sent as | If that provider fails |
|---|---|---|---|
| `glm-5.4`, `glm-5.3` | GLM | same id | retried on MiniMax `minimax-m4` |
| `glm-5.3-flash` | GLM | same id | retried on MiniMax `minimax-m3.1-flash` |
| `minimax-m4` | MiniMax | `MiniMax-M4` | retried on GLM `glm-5.3` |
| `minimax-m3.1-flash` | MiniMax | `MiniMax-M3.1-Flash` | retried on GLM `glm-5.3-flash` |
| `claude-opus-4-7` | GLM | `glm-5.4` | retried on MiniMax `minimax-m4` |
| `claude-sonnet-4-6` | GLM | `glm-5.3` | retried on MiniMax `minimax-m4` |
| `deepseek-v4-pro` | DeepSeek | same id | nothing — manual selection only |
| `deepseek-flash` | DeepSeek | same id | nothing — manual selection only |

`glm-5.2`, `glm-4.7` and `glm-4.6` are retired: a request naming one is
unknown (404), not routed.

The GLM→MiniMax move carries an accepted hazard: MiniMax's models always
think and reject a request that disables thinking, and reject a history
containing GLM's `mcp_tool_use` blocks. Such a request answers 400 during a
GLM outage instead of being absorbed by the failover.

A request line records both names plus why it routed:

```json
{"time":"…","level":"INFO","service":"gateway","event":"request",
 "requestId":"req_3fb10bbb…","method":"POST","path":"/v1/messages","status":200,
 "model":"glm-5.3","provider":"glm","providerModel":"glm-5.3","routeReason":"home"}
```

`routeReason` is `home` or `failover`.

## Rate limits and budgets

Three dimensions are checked in order, and one whose limit is `0` is unlimited
and never consulted — a key with no limits makes zero enforcement calls (every
served request still publishes its one usage event).

| Dimension | Redis key | Limit source | Window |
|---|---|---|---|
| requests per minute | `rl:{keyId}` (sorted set) | `keys.rpm_limit` | rolling 60 s |
| daily spend | `budget:{keyId}:{yyyyMMdd}` | `keys.daily_budget_cents` | UTC day |
| team monthly spend | `budget:team:{teamId}:{yyyyMM}` | `teams.monthly_budget_cents` | UTC month |

Each request reserves a flat estimate (`BUDGET_ESTIMATE_MICROS`, default
`200000` = $0.20) and, once the response's token counts are known, corrects the
counters to the actual cost, priced from the registry in micro-USD. A refusal
consumes nothing.

| Case | Status | Body |
|---|---|---|
| rpm limit reached | 429 | `rpm limit reached for this key, retry after {n}s` + `Retry-After: {n}` |
| daily cap reached | 429 | `daily cap ${x} reached, resets 00:00 UTC` |
| team cap reached | 429 | `team monthly cap ${x} reached` |
| Redis unavailable on a budget check | 503 | `rate limit and budget enforcement are unavailable, retry shortly` |

Rate limiting fails **open** on a Redis error — a lost limiter degrades to
unlimited for a minute — while budgets fail **closed**, because spend that
cannot be checked must not be admitted. A soft alert is logged and counted at
80% of any cap.

## Ports

| Layer | Gateway | Admin | Set by |
|---|---|---|---|
| container | 8080 | 8081 | `GATEWAY_PORT` / `LLM_ADMIN_PORT` |
| Service | 80 | 80 | `deploy/overlays/kind/` |
| NodePort (host) | 30080 | 31081 | same overlay, mapped by `deploy/kind.yaml` |

Kubernetes confines NodePorts to 30000–32767, the band immediately below
Linux's ephemeral port range, so a service port cannot collide with the source
port of an outgoing connection. The host↔node mapping is fixed when the
cluster is created: change it and the cluster has to be recreated, which
discards Postgres.

## Configuration

Gateway (env):

| Variable | Default | Notes |
|---|---|---|
| `GATEWAY_PORT` | `8080` | |
| `LLM_AUTH_MODE` | `postgres` | `static` = bootstrap with `GATEWAY_STATIC_KEY` |
| `LLM_PG_URL` / `LLM_PG_USER` / `LLM_PG_PASSWORD` | `jdbc:postgresql://postgres:5432/llm` / `postgres` / — | password required in postgres mode |
| `REGISTRY_PATH` | `/etc/llm/registry/registry.yaml` | |
| `GLM_API_KEY` / `GLM_BASE_URL` | — / `https://open.bigmodel.cn/api/anthropic` | |
| `DEEPSEEK_API_KEY` / `DEEPSEEK_BASE_URL` | — / `https://api.deepseek.com/anthropic` | optional |
| `MINIMAX_API_KEY` / `MINIMAX_BASE_URL` | — / `https://api.minimax.cn/anthropic` | optional |
| `REDIS_HOST` / `REDIS_PORT` | `redis` / `6379` | |
| `REDIS_POOL_SIZE` / `REDIS_READ_TIMEOUT_MS` | `8` / `2000` | |
| `USAGE_PUBLISH_ACQUIRE_TIMEOUT_MS` | `100` | how long a usage-event publish waits for a pooled Redis connection before dropping the event; `0` = one immediate attempt |
| `BUDGET_ESTIMATE_MICROS` | `200000` | per-request reservation; must be at least 1 |
| `LLM_ADMIN_TOKEN` | — | bearer token for `/admin/breakers` (same token as the admin API); unset ⇒ those routes always answer 401 |
| `LOG_LEVEL` | `INFO` | `DEBUG`, `WARN`, `ERROR`; read once at startup |
| `GATEWAY_DEBUG_BODIES` | `false` | strict `true`/`false`; when on, one startup WARN and per-request `debug_request_body` / `debug_response_body` lines (visible only when `LOG_LEVEL` admits DEBUG), each capped at 64 KiB; headers never logged |
| `GATEWAY_DEBUG_BODY_CAP_BYTES` | `65536` | per-body capture cap when `GATEWAY_DEBUG_BODIES` is on; raise it to inspect real (multi-MB) traffic |

Admin (env): `LLM_ADMIN_PORT` (8081), `LLM_ADMIN_TOKEN` (required),
`LLM_PG_URL` / `LLM_PG_USER` / `LLM_PG_PASSWORD` (required).

Every startup failure is one ERROR line on stderr, then exit code 2 — a badly
configured pod crashes instead of serving rejects.

## Metrics

`GET /metrics` on the gateway exposes:

| Metric | Type | Meaning |
|---|---|---|
| `gateway_requests_total` | counter | forwarded requests, by status |
| `gateway_streams_active` | gauge | streams in flight |
| `gateway_usage_events_total` | counter | usage events emitted (published or dropped) |
| `gateway_usage_events_dropped_total` | counter | publishes that failed; the metered request still succeeded |
| `gateway_enforcement_degraded_total` | counter | rate checks that failed open |
| `gateway_budget_soft_alerts_total` | counter | requests at or above 80% of a cap |
| `gateway_budget_adjust_failures_total` | counter | corrections that could not be applied |
| `gateway_breaker_transitions_total` | counter | circuit-breaker state changes, by `provider` and `state` (`open`, `half-open`, `closed`, `backoff`) |

- **stderr** — one JSON object per line: lifecycle (`starting`,
  `registry_loaded`, `listening`), one `request` line per request whatever
  happened, and explanatory lines (`attempt_failed`, `backoff`,
  `circuit_close`, `circuit_open`, `probe_result`, `usage_unparseable`)
  carrying the same `requestId`.
- Opt-in body debugging: `GATEWAY_DEBUG_BODIES=true` (with `LOG_LEVEL=DEBUG`)
  logs each served request's request and response body — the accumulated SSE
  frames for a stream — capped at 64 KiB per body with a marker naming the
  full size; headers are never logged.
- Usage lives in the ledger, not the logs: a request id joins its `request`
  line to its ledger row via `GET /usage`.
- Secrets never reach a log line: keys and headers are excluded by design,
  payload bytes only behind `GATEWAY_DEBUG_BODIES` (capped at 64 KiB), and a
  build-time gate fails the build on any raw print.
