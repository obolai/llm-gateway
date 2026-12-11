# LLM Proxy — Phase 4 Spec: Redis Enforcement (Rate Limits + Budgets)

```yaml
id: 2026-12-08-llm-proxy-phase-4
status: implemented
version: 0.6
supersedes: none
implemented-by: "#5"
criticality: T2  # budgets are a money path, limits are a tenancy boundary, and the
                 # phase adds a new wire client on the hot path
parent: 2026-10-27-llm-proxy-design@D2,D5,D10,D11,D12
approved-by: Jay  # restated claim 2026-12-09: "adding rate limit and budget
                 # control capabilities to the llm-proxy through redis"
```

## Context

Phase 4 of the design's build order: **rate limits and budgets become enforced, not
advisory.** Everything this phase consumes already exists — `keys.rpm_limit`,
`keys.daily_budget_cents`, `teams.monthly_budget_cents` since the V1 migration; a
running Redis in `deploy/base/` since phase 0; the tee parser's usage snapshot since
phase 1; the registry's `prices:` section since 2026-12-03. What is missing is the
enforcement seat itself: the two-replica fleet (D12) is why the counters cannot live
in process (D5), and the design's success criterion names this phase directly —
"budget enforcement returning Anthropic-shaped 429s".

Position in the request path: enforcement slots into the authorize step, after the
allowlist check — by that point the shipped admission flow has already parsed the
body for the `model` field and resolved the registry entry. (The 0.2 claim that no
body bytes are read before enforcement was incorrect against the shipped order;
withdrawn.)

**The price book is single-currency USD at international list prices** (0.4 ruling):
the llm-proxy is a budget-management gateway, not a charging system — budgets are
caps against versioned reference prices, not invoices. GLM rows restamp from CNY
domestic prices to z.ai international USD list prices; DeepSeek rows are already
USD. No FX constant, no per-currency machinery, no schema migration. Accepted
conservatism: international list ≈ 2× domestic CNY spend, so caps bind at roughly
half the domestic-equivalent spend — accepted for management purposes; invoice-true
reporting is deferred — out of scope for the metering phase per its spec; the
USD price book is reference data, not an invoice.

## Decisions

| ID | Decision | Rationale | Falsifier |
|----|----------|-----------|-----------|
| P4-1 | Rate/budget state lives in Redis (D5); a key whose `rpm_limit = 0`, whose daily budget is `0`, and whose team-monthly budget is `0` takes **zero** Redis round-trips — unlimited means no new dependency | enforcement must not become a hard serving dependency for unrestricted keys; a Redis outage then degrades only limited keys | unit test with a fake Redis client: call count = 0 for an unlimited policy, ≥ 1 for a limited one |
| P4-2 | Rate limit = exact 60s sliding window per key: one ZSET `rl:{key}` (member = request UUID, score = epoch ms), mutated by a single Lua script (trim → count → conditional add → `PEXPIRE 70`) so check-and-record is atomic across both replicas | two replicas share the counters (D12); the check-and-record race is the correctness core — Lua makes it one server-side operation | window-arithmetic unit tests at window edges; kind smoke: a burst past `rpm_limit` yields 429 while spaced requests pass |
| P4-3 | Budget counters, single currency: `budget:{keyId}:{yyyymmdd}` (key daily) and `budget:team:{teamId}:{yyyymm}` (team monthly), values **micro-USD**; limits convert cents→micros (×10,000) once at policy load; no schema change — the V1 columns are exactly the budget surface | a single-currency price book makes a single-currency counter exact against it (0.4 ruling); the V1 columns were already USD-denominated; the 0.3 per-currency split existed only because GLM rows were CNY — fixing the data at the source removes the code | unit tests on the cents→micros conversion and the ≥ comparison boundary; the Redis key schema doc records the unit beside each pattern |
| P4-4 | Pre-flight, one Lua script does the atomic check-and-increment of a **flat conservative estimate** (default 200,000 micros = $0.20, config `budget.estimate_micros`); post-response the gateway adjusts with `INCRBY(actual − estimate)`, where actual = tee-parsed token counts × registry `prices:` (USD throughout — no conversion anywhere); this in-gateway adjustment is the standing mechanism, not an interim one — ledger truth is record, not enforcement, and rebuild-from-ledger is deferred — when to rebuild is a separate decision the metering spec leaves open (D10 amended 2026-12-11) | estimate-then-correct is D10's shape; with a USD price book the arithmetic is single-currency and exact against the reference prices; concurrent in-flight requests cannot blow the budget inside the gap | arithmetic unit tests including negative adjustment; a test pinning the default estimate and its config override |
| P4-5 | rpm breach → 429 `rate_limit_error` + `Retry-After` (seconds to window end); budget hard stop at 100% → 429 `rate_limit_error` with hint "daily cap $X reached, resets 00:00 UTC" (X = cents/100), team variant "team monthly cap $X reached"; soft alert at 80% → one log line + Prometheus counter; both refusals are new `Refused` cases and are never metered | northbound errors are always Anthropic-shaped (design §Error handling); the 80/100 split and the hint text are the design's own; refused-never-metered is the standing `Admission` contract | golden test pinning the 429 bodies and `Retry-After` header; metric-exposure test at the 80% boundary |
| P4-6 | On a Redis error: the rpm check **fails open** (request allowed, `enforcement_degraded_total` incremented); the budget check **fails closed** (Anthropic-shaped `overloaded_error` 503, never a silent un-enforced forward) | rate limits are availability-shaped; budgets are money-shaped — hard rule 7's fail-closed applies where money can leak; D11 rejects silent behavior change under fault | tests with an erroring fake client: unlimited path unaffected; rpm path forwards with the metric; budget path refuses with the pinned shape |
| P4-7 | The Redis client is a minimal hand-rolled RESP2 client in `gateway` — the wired command set is `EVAL` and `PING` only (all window/counter logic lives server-side in Lua), blocking semantics on virtual threads, one small fixed connection pool | D3's plain-JDK rule exists to avoid exactly this kind of dependency; Lua server-side keeps the client a two-command dumb pipe; the command set is pinned by this table, so the client cannot silently grow | unit tests against an in-JVM fake RESP server asserting exact wire bytes and error-reply handling; kind smoke exercises the real server |
| P4-8 | UTC everywhere: day key `yyyymmdd`, "resets 00:00 UTC", 60,000ms window; TTLs — `rl:{key}` 70s, daily budget counter 40h, team counter 40d; a mid-window Redis flush resets budget counters, and rebuild-from-ledger remains deferred, when to rebuild is a separate decision the metering spec leaves open — the ledger is record, not enforcement — recorded as a known deficit, not a silent gap | disposability is D5's stance; TTLs bound the garbage; the flush deficit is inherited from "no ledger yet" and must be explicit | boundary unit tests at minute/day edges (UTC); TTL constants pinned by test; smoke asserts counters exist with TTL > 0 (real state, never bare status codes) |

**Registry restamp (landed pre-dispatch, 2026-12-09 — registry `2026-12-09.1`):**
`prices:` is USD throughout at z.ai international list prices — glm-5.4/5.3/5.2
at $1.40 input / $4.40 output / $0.26 cache-read, cache-write priced as input
(no separate write fee; storage limited-time free per the official page);
glm-5.3-flash $0.15/$0.50/$0.03; glm-4.7 $0.60/$2.20/$0.11 (added, live-verified
HTTP 200 against the domestic endpoint with a glm-5.3 control); glm-4.6
$0.60/$2.20/$0.11; the claude-* alias rows mirror their GLM twins (opus →
glm-5.4, sonnet → glm-5.3, aligned with the owner's dispatch env); glm-5v-turbo
removed (429 on the plan, absent from the international price book, superseded
by glm-5.4's native vision). DeepSeek rows unchanged. The verification history
in the registry header records all of this; T5 rolls the file to the cluster.

## Testing expectations

- **Unit (no network):** window arithmetic; cents→micros conversion;
  estimate/correction arithmetic (including negative adjustment); 80%/100%
  boundaries; UTC minute/day edges; RESP wire bytes against an in-JVM fake
  server (both reply kinds); the unlimited-bypass call count; failure-direction
  behavior against an erroring fake.
- **Golden (gating):** the 429 bodies (rpm, daily, team) and the `Retry-After`
  header, pinned.
- **Kind smoke (`smoke-lite` extension, real state per the registry row):** burst
  past `rpm_limit` → 429 observed; a capped key crosses its budget → 429 with the
  hint; `redis-cli` asserts counter keys exist with TTL > 0 and that a denied
  request consumed nothing.
- Coverage ≥ 80% (design §Testing).

## Out of scope (the wall)

- Session affinity (phase 6 after the build-order swap, D8).
- The metering consumer, ledger writes, and `llm usage` (phase 5, landed); the
  consumer-side budget rewrite was ruled out by the phase-5 metering spec — the
  ledger is record, not enforcement, and rebuild-from-ledger stays deferred,
  when to rebuild is a separate decision the metering spec leaves open. P4-4's
  in-gateway adjustment is the standing mechanism.
- **Invoice-true CNY reporting and any FX conversion** — deferred, out of scope
  for the metering phase per its spec; the USD price book is reference data,
  not an invoice.
- `policy:{key}` Redis cache — D4's in-process 60s cache already fills that role at
  a fleet of two; revisit if replica count grows.
- TPM (tokens-per-minute) limits and per-model quotas — the schema fields this phase
  consumes are `rpm_limit` and the two budget columns; nothing new is invented.
- Redis HA, persistence tuning, or eviction policy.
- The broad duplicate-key policy (still open; its own spec).
- Admin API changes — the V1 columns are already the full budget surface; no
  migration, no new flags.

## Amendments log

- 0.6 — (2026-12-11, Jay) the two remaining invoice-true promises (Context and
  Out of scope) are rewritten to the registry header's wording: deferred, out
  of scope for the metering phase per its spec — phase 5 landed without it and
  its spec ruled it out; the USD price book is reference data, not an invoice.
  The same round softens every live "deferred with no owner phase" paraphrase
  (P4-4, P4-8, Out of scope; design D10 likewise) to the metering spec's own
  openness: when to rebuild is a separate decision, left open.
- 0.5 — (2026-12-11) the rebuild-from-ledger promises in P4-4, P4-8, and Out
  of scope are restated to the phase-5 metering spec's ruling: the ledger is
  record, not enforcement; the gateway's in-gateway adjustment is the standing
  mechanism, and rebuild-from-ledger stays deferred with no owner phase
  (design D10 amended the same day).
- 0.4 — (2026-12-09, Jay's ruling: "以 GLM 和 DeepSeek 的国际计价来算就可以了")
  price book unified to international USD list prices; GLM rows restamped CNY→USD;
  single-currency micro-USD counters; V2 migration, `daily_budget_fen`, per-currency
  estimates, and two-leg failover adjustment all withdrawn (never dispatched);
  accepted conservatism recorded (international list ≈ 2× domestic spend → caps bind
  at roughly half the domestic-equivalent spend). Supersedes 0.3's per-currency
  design, which existed only to serve a CNY-denominated price book. Same day, Jay
  approved the model-list refresh executed with the restamp: glm-4.7 added
  (live-verified), glm-5v-turbo removed, claude-* aliases aligned to the dispatch
  env — registry `2026-12-09.1`.
- 0.3 — (2026-12-09, approved but superseded same day) budgets denominated in the
  payable currency: per-currency counters, `daily_budget_fen` via V2 migration,
  per-currency estimates, two-leg failover adjustment; FX exiled to phase-5
  read-time reporting; the incorrect 0.2 "enforcement before body read" claim
  withdrawn (that withdrawal stands). *(Superseded by 0.4.)*
- 0.2 — pre-dispatch amendment (2026-12-09): static registry FX constant
  `fx.cny_per_usd`. Rejected by Jay as "not quite right, and too static".
  *(Superseded by 0.3.)*
- 0.1 — initial draft (2026-12-08): enforcement seat, sliding-window Lua, micros
  counters, estimate-then-correct, 429 shapes, failure split, RESP client,
  UTC/TTL/deficit. Approved 2026-12-09 on Jay's restated claim ("adding rate limit
  and budget control capabilities to the llm-proxy through redis") after the
  walkthrough: P4-6 split fail direction, P4-7 hand-rolled client, P4-4 estimate
  default all accepted as drafted.
