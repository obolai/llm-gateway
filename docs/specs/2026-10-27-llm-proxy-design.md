# LLM Proxy — Design Spec

Date: 2026-10-27
Status: Approved in brainstorming (sections 1–3), pending user review

## Purpose

Build a production-shaped **LLM gateway** — one Anthropic-compatible choke point
that proxies Claude Code traffic to **DeepSeek** and **GLM (Z.ai)** — to learn how
the connector-gateway pattern is actually done in production: byte-faithful
pass-through, virtual keys and policy enforcement, provider routing with
failover, session affinity, and identity-joined usage metering into a ledger.

Adapted from `citadelle-learning/llm-connector-gateway-design.md` (Bedrock/Vertex
scenario). DeepSeek and GLM both expose Anthropic-compatible endpoints, so the
doc's hardest infra problems (SigV4 signing, PrivateLink/PSC, multi-cloud fleets)
drop out while every request-path concept remains and becomes the substance of
the project. Deployment mirrors genie-agent's kind-cluster pattern.

Success criterion: not "a proxy that forwards", but **the production properties
are real and inspectable** — byte-fidelity proven by the golden-bytes and
cache-hit tests, failover proven by a forced-provider-down smoke scenario,
budget enforcement returning Anthropic-shaped 429s, and per-key/per-day cost
readable from the ledger.

Client onboarding is two env vars, exactly like the source design:

```bash
export ANTHROPIC_BASE_URL=http://127.0.0.1:<nodeport>   # production: https://llm.corp.com
export ANTHROPIC_AUTH_TOKEN=<virtual key issued by `llm key create`>
export ANTHROPIC_MODEL=<logical model, e.g. glm-4.6 or alias>
```

## Decisions log

| # | Decision | Rationale | Rejected alternative |
|---|----------|-----------|---------------------|
| D1 | One Anthropic-compatible choke point; north edge speaks Anthropic Messages API; south edge forwards byte-faithfully to DeepSeek `api.deepseek.com/anthropic` and GLM `open.bigmodel.cn/api/anthropic` | Both providers speak Anthropic natively — no translation layer; byte-fidelity preserves provider-side prompt caching (the dominant cost lever) | OpenAI-compatible normalization layer (re-serializes every body; translation becomes the product) |
| D2 | Two services: `gateway` (data plane) and `control-plane` (admin API + metering consumer); the contract between them is Postgres + Redis schemas, never a synchronous API call | Production shape is the learning target; a control-plane outage can never affect serving; each service owns its writes | Single service (simpler but hides the boundary); gateway calling control-plane per request (extra hop + failure mode on the hot path) |
| D3 | Java 25 (JDK 26 toolchain), plain JDK — virtual threads, `com.sun.net.httpserver`, `java.net.http.HttpClient`, Jackson; Gradle Kotlin DSL multi-module | Matches genie-agent conventions and repo rules (no frameworks, records, immutability-first); blocking streaming code is readable with virtual threads | Go (the source doc's neutral pick — but conventions don't transfer); LiteLLM (the doc's production buy — hollows out the learning) |
| D4 | Gateway reads Postgres **read-only** for key policy, behind a 60s in-process cache; control-plane is the sole writer of keys/policies | Cache-miss path stays in-process + one DB read; matches the source doc's design | Gateway → control-plane lookup API on cache miss (latency + coupling on the hot path) |
| D5 | Redis is the hot-path seat: policy cache fill, sliding-window rate limits, budget counters, session affinity map, and the usage event queue (**Redis Streams**, consumer-group read) | The kind-scale stand-in for the doc's Kinesis/Pub/Sub pipeline; all Redis state is disposable and rebuilt from Postgres | In-process counters (wrong with >1 replica); Kafka/Redpanda (ops overkill for the PoC) |
| D6 | Fleet config (model registry, capability map, price book) ships as versioned YAML in `model-registry/`, rolled out via ConfigMap (genie policy pattern); entity state (keys, teams, budgets) lives in Postgres | Config is git-versioned and rolled with the fleet; entities mutate independently of deploys | Everything in Postgres (config changes shouldn't need DB writes); everything in ConfigMap (entity state doesn't belong in git) |
| D7 | The body is opaque bytes. The **one** sanctioned rewrite is the `model` field, in a deliberate, logged code path (route/failover). `anthropic-version`/`anthropic-beta` forwarded faithfully | Re-serialization silently kills prompt caching (cache is a prefix byte-match); unknown-field dropping silently kills features | Parse-normalize-reserialize ("semantically identical, different bytes" — cache miss every turn) |
| D8 | Session affinity lives in the gateway: affinity key = session part of `metadata.user_id`, fallback = virtual key; Redis map `session → home provider`, 60min sliding TTL; failover **moves the home** | Cache entries live inside the provider that served them; random per-request bouncing = caching disabled; TTL expiry aligns with the 1h cache TTL (cold anyway); stickiness is a preference, never a pin | LB stickiness (Claude Code carries no cookies); hard pinning (blocks availability) |
| D9 | Retry only before the first byte reaches the client: pre-stream connection errors / 429 / 5xx → jittered backoff honoring `Retry-After`, max 2 attempts, then failover. No retry once streaming began | A half-sent SSE stream cannot be replayed | Mid-stream retry (duplicated output, corrupted client state) |
| D10 | Metering: tee-parsed usage (never buffered) → Redis Streams → consumer-group in control-plane → Postgres ledger; price book version stamped per event; the ledger is record, not enforcement — the gateway stamps the cost and settles its own pre-flight estimate, and rebuild-from-ledger is deferred — when to rebuild is a separate decision the metering spec leaves open | Async keeps metering off the hot path; the stream buys durability + replay; versioned prices give correct historical cost | Write ledger synchronously per request (hot-path latency + coupling); meter from provider dashboards (no identity join) |
| D11 | Fail-closed on config: missing provider key ⇒ that provider is not routed to (a visible route decision, logged), never a silent fallback. Secrets only via K8s Secret/env; virtual keys stored SHA-256 hashed, shown once; every admin mutation writes an audit row; no payload logging (metadata only) — one sanctioned exception: `GATEWAY_DEBUG_BODIES=true` (default off, strict parse, one startup WARN) logs request and response bodies at DEBUG, capped per body at `GATEWAY_DEBUG_BODY_CAP_BYTES` (default 64 KiB, operator-raised for inspecting real traffic) with a truncation marker naming the full size; headers never logged; 32MB body cap enforced before buffering | Ports genie repo rules 13 (security) to this service | Fail-open routing (silent behavior change under misconfig) |
| D12 | kind cluster, full sim: 2 gateway replicas, StatefulSet Postgres, Redis, kustomize base/overlay, Makefile workflow (`up/down/deploy/smoke-lite/test/db-forward`), NodePort north edge | Mirrors genie's deployment pattern; 2 replicas force the shared-state correctness questions (affinity, rate limits, budgets) to have real answers | docker compose (single process hides exactly those questions) |
| D13 | v1 non-goals documented as plug-in points, not omissions: SSO/OIDC key issuance, TLS/WAF front door, Grafana dashboards, invoice reconciliation, multi-region | The PoC learns the request-path and metering substance; the edges are where production infra plugs in, and the spec marks the seams | Building them (scope); pretending they don't exist (unmarked seams) |

## Architecture

```
Claude Code / curl
  │  Anthropic Messages API, bearer virtual key (HTTP, kind NodePort;
  │  production: anycast LB + TLS 1.3 + WAF)
  ▼
gateway ×2 (Deployment, plain JDK, virtual threads)
  ├── Redis    policy:{key} · rl:{key} · budget:{key} · affinity:{session}
  │            usage:events stream (XADD)
  ├── Postgres read-only: key policy lookup on cache miss
  ├── api.deepseek.com/anthropic   ─┐  byte-faithful forward,
  └── open.bigmodel.cn/api/anthropic ─┘  provider key from K8s Secret

control-plane (Deployment)
  ├── admin API: keys, teams, budgets, audit      (writes Postgres)
  ├── metering consumer: Redis Streams consumer group → Postgres usage_events
  │                    (price book version stamped by the gateway; record only —
  │                     budget enforcement stays in the gateway)
  └── llm CLI (same module): llm key create · llm usage · llm keys

model-registry/  → ConfigMap → gateway + control-plane
                 (models + aliases + failover pairs, capability map, price book)
```

Repo layout:

```
llm-proxy/
├── settings.gradle.kts
├── common/          data contracts only: records + JSON codecs, no logic/I-O
├── gateway/         data plane — request path, routing, SSE tee, meter emit
├── control-plane/   admin API + metering consumer + llm CLI main
├── model-registry/  versioned YAML (models, capabilities, prices)
├── deploy/          kind.yaml, base/ (pg+redis), overlays/kind/, verify scripts
├── scripts/         smoke-lite.sh, smoke.sh
└── docs/            specs/, plans/
```

Stack: JDK 26 toolchain (bytecode 25), Gradle Kotlin DSL, Jackson, Postgres 16,
Redis 7, kind + kustomize. No Spring, no frameworks — genie module-purity rule.

## Request path (per call, in execution order)

1. **Authenticate.** Bearer token → SHA-256 → in-process policy cache (60s TTL)
   → Postgres lookup on miss. Unknown key → 401 in Anthropic error shape.
2. **Authorize.** Model allowlist per key → Redis sliding-window rate limit →
   Redis budget counter (INCRBY a pre-flight estimate; the metering consumer
   corrects it with real usage).
3. **Read body once, tee.** Enforce the 32MB cap, then forward the original
   bytes; a Jackson streaming parser reads the copy for exactly three fields:
   `model`, `metadata.user_id`, `stream`.
4. **Resolve + route.** `model` names a concrete model (`glm-4.6`) or an alias
   (`sonnet-class`) → registry gives `(provider, model_id, failover_pair)`.
   Then: affinity lookup (D8) → circuit-breaker state per provider → on
   degradation, fail over and move the home.
5. **Sanctioned rewrite.** Body `model` → target provider's model ID. Deliberate,
   logged code path — the only body transformation (D7).
6. **Forward.** Strip client token, attach provider key, add tracing header.
   Timeouts: connect 5s, 60s to first byte, no total stream timeout.
7. **Stream through.** SSE chunks flushed immediately, never buffered; tee parser
   reads `message_start` (input + cache tokens) and `message_delta` (cumulative
   output). LB/NodePort idle timeout ≥ 10 min.
8. **Retry only pre-first-byte** (D9). Provider errors pass through in Anthropic
   JSON; `request-id` preserved both directions.
9. **Emit usage event** async: identity + session, logical and provider model,
   provider, all four token counts, TTFT, total latency, status, route reason
   (home / failover). Redis Streams XADD via an in-process buffer with retry —
   never on the hot path.

## Routing details

**Model registry (YAML, versioned):**

```yaml
models:
  - id: glm-4.6            # concrete
    provider: glm
    model_id: glm-4.6
    failover: deepseek-chat
  - id: deepseek-chat
    provider: deepseek
    model_id: deepseek-chat
    failover: glm-4.6
  - id: sonnet-class       # alias
    provider: glm          # primary home
    model_id: glm-4.6
    failover: deepseek-chat
capabilities:              # consulted at route time so failover never sends a
  glm: [streaming, tools]  # request the target will 400 on
  deepseek: [streaming, tools]
```

**Session affinity:** affinity key = session part of `metadata.user_id`
(`user_…_session_…`), fallback = key id. Redis `affinity:{session}` → home
provider, 60min sliding TTL. Miss → home = registry primary. Single-shot traffic
(no `metadata.user_id`, non-streaming) may route per request — no prefix to
protect.

**Circuit breaker:** per provider, consecutive-failure + error-rate windows;
open ⇒ route to failover pair and **move the affinity home** ("failover is a
migration, not a detour"). Half-open probes re-admit.

## Metering pipeline

```
gateway ──XADD──► Redis Stream usage:events
                     │ consumer group `ledger-writer` (control-plane)
                     ▼
                Postgres usage_events  (raw tokens + price_book_version + cost)
                     │
                llm usage ── per-key / per-team / per-day report
```

- Event fields: key id, team, session, logical model, provider model, provider,
  `input_tokens`, `output_tokens`, `cache_creation_input_tokens`,
  `cache_read_input_tokens`, TTFT, latency, status, route_reason, timestamp.
- **Usage dialects:** providers may report cache fields differently from
  Anthropic (DeepSeek's native API uses `prompt_cache_hit_tokens`). The metering
  parser takes a per-provider field-mapping table in the registry. **Week-1
  spike: verify actual usage shapes of both Anthropic-compatible endpoints.**
- Price book: versioned YAML (per model: input/output/cache-write/cache-read
  unit cost), version stamped onto every ledger row at write time.
- Budget correction: the gateway replaces its own pre-flight estimate with the
  real usage cost after the response. The ledger never feeds enforcement back —
  rebuild-from-ledger is deferred, and when to rebuild is a separate decision
  the metering spec leaves open.
- Soft alert at 80% of a budget (log + metric), hard 429 at 100%.

## Control plane

- **Admin API** (bearer admin token from env): `POST /keys`, `DELETE /keys/:id`,
  `GET /keys`, teams + budgets CRUD. Every mutation appends to `admin_audit`.
  Errors in genie shape: `{"error", "detail", "hint"}`.
- **`llm` CLI** (second main of the same module): `llm key create --team x
  --models glm-4.6,deepseek-chat --daily-budget 5` (key shown once),
  `llm keys`, `llm usage [--team x] [--day d]`.
- Production seam: SSO/OIDC device flow replaces human key issuance by calling
  the same admin API; service keys stay as-is (D13).

## Data shapes

Postgres (source of truth):

- `keys(id, key_hash UNIQUE, team_id, model_allowlist, daily_budget_cents,
  rpm_limit, revoked_at, created_at)`
- `teams(id, name, monthly_budget_cents, created_at)`
- `usage_events(id, key_id, team_id, session_id, logical_model, provider_model,
  provider, input_tokens, output_tokens, cache_creation_input_tokens,
  cache_read_input_tokens, cost_micros, price_book_version, ttft_ms, latency_ms,
  status, route_reason, ts)`
- `admin_audit(id, actor, action, entity, detail_json, ts)`
- Schema migrations: plain SQL files applied at deploy (Flyway-style ordering,
  no framework).

Redis (disposable, rebuilt from Postgres):

- `policy:{key_hash}` — cached key policy (TTL 60s)
- `rl:{key}:{window}` — sliding-window rate counter
- `budget:{key}:{yyyymmdd}` — daily budget counter; `budget:team:{team}:{yyyymm}`
- `affinity:{session}` — home provider (TTL 3600s, sliding)
- Stream `usage:events` + consumer group `ledger-writer`

## Error handling

- Northbound errors always Anthropic-shaped:
  `{"type":"error","error":{"type":"overloaded_error","message":"…"}}` —
  including gateway-originated 401/413/429, so Claude Code's SDK renders them
  natively. Budget-exceeded messages carry the hint ("daily cap $X reached,
  resets 00:00 UTC").
- Provider errors pass through untouched; `request-id` both directions.
- Fail-closed config (D11): missing provider key ⇒ provider excluded from
  routing, logged loudly at startup.
- No stack traces or internal URLs in any client-facing error.

## Security

- Provider API keys: K8s Secret from env, never in manifests or git.
- Virtual keys: SHA-256 hashed at rest, `sk-llm-…` prefix, shown once at
  creation, revocable (`revoked_at`).
- Rate limits + budgets enforced pre-flight (Redis), not advisory.
- No payload logging — usage metadata only (privacy + volume). The one
  exception is `GATEWAY_DEBUG_BODIES=true` (default off, one startup WARN):
  request and response bodies at DEBUG, capped at 64 KiB each with a marker
  naming the full size; headers are never logged.
- Admin API: separate port, admin token from env, audit-logged.

## Testing (TDD, ≥80% coverage)

- **Unit (no network):** tee parser (extracts 3 fields; forwarded bytes
  untouched — asserted on byte arrays), SSE usage parser (message_start /
  message_delta accumulation), circuit-breaker state machine, retry policy
  (proves no retry after first byte), budget/rate-window arithmetic, model
  resolution + sanctioned rewrite, per-provider usage-dialect mapping.
- **Golden bytes (gating, every change):** replay a recorded Claude Code
  request; assert `sha256(body_out) == sha256(body_in)` modulo the `model`
  field.
- **Cache-hit e2e (gating):** same conversation twice through the deployed
  gateway; turn 2 must report cache reads > 0. Guards byte-fidelity + affinity
  + provider pinning in one test.
- **Fake provider:** local canned-SSE HTTP server — protocol tests never need
  live keys or spend tokens; also plays the "provider down" role for failover
  tests.
- **`make smoke-lite`:** through the kind NodePort with the real token chain —
  non-stream + stream per provider, one forced-failover scenario (provider
  marked down via test config). Skips a provider cleanly when its key is absent.
- **`make smoke`:** one scripted live scenario with shape assertions (genie
  pattern), requires keys in env.

## Deployment

genie's k8s way, verbatim pattern:

- `deploy/kind.yaml` — cluster config; namespace `llm`.
- `deploy/base/` — Postgres (StatefulSet) + Redis; `deploy/overlays/kind/` —
  gateway (2 replicas) + control-plane images, NodePort for gateway.
- Secrets: `kubectl -n llm create secret generic llm-secrets --from-literal=…`
  (provider keys, admin token, DB password).
- ConfigMap from `model-registry/` (genie's `make policy` re-roll pattern).
- Makefile: `up · down · deploy · smoke-lite · smoke · test · build ·
  db-forward · policy`.
- Verify scripts after `up` and `deploy` (genie's `verify-cluster.sh` /
  `verify-observability.sh` pattern).

## Build order (each step ends demo-able)

1. **Walking skeleton** — deploy/ + gateway pass-through to GLM only, static
   key from env, usage logged to stdout, Prometheus `/metrics` endpoint.
   Milestone: **Claude Code works through it.** Includes the usage-dialect
   spike.
2. **Control plane** — Postgres schema + admin API + `llm` CLI; gateway reads
   policy via 60s cache.
3. **DeepSeek + model registry + circuit breaker + failover.**
4. **Redis enforcement** — rate limits + budgets.
5. **Metering pipeline** — Redis Streams consumer → ledger, price book,
   `llm usage`.
6. **Session affinity.**

## Non-goals (marked seams, D13)

- SSO/OIDC issuance → admin API is the seam.
- TLS/WAF front door → NodePort is the seam; production fronts with anycast LB.
- Grafana dashboards → Prometheus scrape endpoints on both services from day 1;
  dashboards later.
- Invoice reconciliation → ledger schema keeps per-event provider + model, so a
  reconcile job can join later.
- Multi-region → single kind cluster.

## Open risks

- **Usage field shapes** of the two Anthropic-compatible endpoints (cache token
  reporting in particular) — week-1 spike; mitigation is the dialect map.
- **Cache-hit e2e portability:** if a provider reports no cache-read usage, the
  gating test runs against the provider that does; asserted per provider
  capability, not assumed.
- **GLM model IDs drift** (glm-4.6 → 4.7 → 5.x): registry is data, not code —
  bump the YAML.

## Amendments

- 2026-12-12 — D11's debug-bodies exception: the capture cap becomes
  `GATEWAY_DEBUG_BODY_CAP_BYTES` (default 64 KiB, positive-integer strict
  parse) — real Claude Code requests run 1–1.8 MB and the owner wants
  full-fidelity copies for review. Ruling: Jay, "I want the real one that
  has the cache control in it".

- 2026-12-08 — Build order: former phases 5 and 6 swapped; metering pipeline
  now precedes session affinity. Ruling (Jay, phase-4 spec walkthrough): cost
  visibility — the ledger and `llm usage` — feeds the planned admin-panel UI
  and is the near-term want; affinity re-assessed as rare-event insurance
  (failover cache migration, per-replica breaker divergence), not a daily
  saver. Decision content unchanged; execution order only.
- 2026-12-11 — D10 narrowed by the metering spec (`2026-12-10-metering`,
  M3 and the out-of-scope "Rebuild from ledger" bullet): the consumer never
  corrects the pre-flight budget estimate — the gateway stamps the cost it
  already computes, and its own correction settles the reservation. The
  ledger is record, not enforcement; rebuild-from-ledger stays deferred —
  when to rebuild is a separate decision the metering spec leaves open. The
  D10 Decision cell, the architecture note, and the metering-pipeline
  budget-correction bullet now say so; the pipeline shape itself is unchanged.
- 2026-12-11 — D11 amended: one sanctioned exception to "no payload
  logging". `GATEWAY_DEBUG_BODIES=true` (default off, strict true/false
  parse, one startup WARN naming the exposure while on) logs the request
  body and the response body of a served /v1/messages request at DEBUG —
  for a stream, the accumulated SSE frames — each capped at 64 KiB with a
  marker naming the truncation and the full size, both lines carrying the
  `requestId`; headers are never logged; every other D11 rule stands.
  Ruling (Jay, 2026-12-11): "inspect real traffic: cache_control and
  provider usage frames". The logging spec (`2026-12-06-logging`) carries
  the matching exception in its own amendments log, version 0.5 — L7's
  never-logged payload and L2's 1,000-character field cut each gain the one
  sanctioned carve-out; the D11 Decision cell and the Security section's
  payload bullet here say so as well.
