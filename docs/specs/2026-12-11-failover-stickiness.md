# LLM Gateway — Failover Stickiness Spec

```yaml
id: 2026-12-11-failover-stickiness
status: approved
version: 0.1
supersedes: none
implemented-by: none  # stamped at merge
criticality: T2  # routing is the availability path and the money path — which
                 # provider serves a request decides both its latency and its
                 # spend, and this phase changes when that choice flips
parent: 2026-10-27-llm-proxy-design@D8,D9
```

## Context

Phase 6 of the design's build order is re-scoped by ruling (Jay, 2026-12-11)
from "session affinity" to **sticky failover with honest recovery**. The
owner's words: "keep trying glm does not pay off even tho with the circuit
breaker, when glm is back, we can auto switch" — stay on the failover target
while the home is sick; return only on honest evidence of recovery. This spec
narrows what phase 6 delivers; D8 and the 2026-12-08 build-order amendment in
the design spec stay untouched — nothing shipped is superseded, so
`supersedes: none` with this note is the honest expression of the
relationship.

Two real events in this fleet motivate it:

1. **GLM is dead** (extended outage). The breaker opens, probes every window,
   and each probe that turns out wrong re-exposes one real request to the
   failed home before the in-request failover rescues it — latency plus a
   wasted round trip, repeating every cycle for the whole outage. With z.ai's
   observed intermittent 60s+ stalls, a wrong probe can wait out most of the
   60s first-byte budget.
2. **GLM's plan quota is exhausted** (z.ai 429 at the plan level). This does
   not heal in 30 seconds — it heals at the billing boundary. The registry's
   own comments record the shape ("not on the plan (429)",
   `model-registry/registry.yaml`), and GLM 429s are why DeepSeek entered the
   fleet. z.ai documents distinct 429 bodies — code 1113 "Insufficient balance
   or no resource package" (plan/balance) vs 1302 "Rate limit reached"
   (per-minute rate) — so the two cases are distinguishable on the wire;
   exact body shapes on the deployed endpoint are pinned by probe before
   coding, not assumed from docs.

What the code does today (read, not remembered —
`gateway/src/main/java/llm/gateway/route/CircuitBreaker.java`,
`route/Breakers.java`, `route/RoutePlanner.java`,
`llm/gateway/ProviderForwarder.java`):

- One breaker per provider, per replica, in-process. **5 consecutive
  retryable failures open it; the open window is 30 s**; after the window
  exactly one caller is admitted as probe (CAS); **one successful probe
  closes**; a failed probe re-opens for another 30 s; a lost probe re-arms
  after another window.
- Retryable classification lives in `ProviderForwarder.retryable(int)`:
  **429 and all 5xx count as failures** and move the request to the next hop;
  every other status (including other 4xx) records success. The 429 body is
  closed and discarded on that path — never read.
- An open breaker plans the failover pair as the only attempt; with no
  failover pair the home is still routed ("a preference, never a pin").
- Transitions already log (`circuit_open` WARN, `circuit_close` INFO) but no
  counter exists.

The gap in one sentence each: recovery evidence is one probe (weak — a flap
re-exposes the fleet), and a month-long quota exhaustion pays the probe tax
every 30 s because the breaker treats all 429s as thirty-second problems.

## Decisions

| ID | Decision | Rationale | Falsifier |
|---|---|---|---|
| P6-1 | Closing requires **3 consecutive successful probes, all within a 10-minute recovery window** anchored at the first success. Probe cadence is unchanged: one admitted probe per 30 s open window. A failed probe, or a recovery window that lapses before the third success, resets the streak to zero and re-opens; probing continues. (Today: one probe after 30 s closes.) | One success is weak evidence — a flapping or briefly-relieved upstream re-exposes every request to a dead-home attempt first. Three spaced successes inside 10 minutes is recovery evidence that stays recent. The cost of the extra wait is ~90 s of continued failover serving (near zero — the failover is working); the cost of a wrong close is every request paying the sick home's latency first | state-machine unit tests: a flapping upstream (success, fail, success…) never closes; 3 straight successes within the window close; successes spaced past the window reset the streak and stay open |
| P6-2 | A 429 whose body matches the provider's **quota-exhaustion markers** (per-provider table in the registry YAML, D6's config-is-data home; z.ai 1113 family expected, exact shapes probed before coding) moves that provider's breaker straight to **backoff-until-reset on the first occurrence** — not after 5. Until = a body-carried reset time clamped into [0, 24 h], else now + 6 h. When the backoff elapses the ordinary half-open probe applies (quota-429 on the probe re-arms the backoff; 3 successes close per P6-1). Unmarked or rate-shaped 429s (1302 family) keep today's accounting. The body is read only on the discard path (the hop being moved past, bounded prefix); a terminal pass-through 429 is never buffered for classification | Plan exhaustion is deterministic — it does not need 5 samples, and it heals at the billing boundary, not in 30 s: cycling probes all month never pays. The clamp bounds a misread reset to a day, never a month. Response bytes on the discard path were already thrown away — reading them violates no body-opacity rule (D7 governs the request body) and adds no latency to a request that was failing over anyway. The motivating case always has a failover pair, so it always discards — and with P6-6 every registry model has one, so no configured route leaves a quota-429 to pass through unclassified | pinned classification tests with fake 429 bodies (quota shape, rate shape, unmarked); backoff computation tests (honored reset, 24 h clamp, 6 h default, past-dated reset probes immediately); probe-after-backoff re-arm test |
| P6-3 | **Session stickiness: on the wall.** Recovery flips every session home at once; the accepted cost is one cold-cache first turn per session that warmed on the failover provider. No per-session route state ships in this phase | The 2026-12-08 build-order amendment already ruled affinity rare-event insurance, not a daily saver. Per-session homes re-import D8's Redis map — a hot-path read/write every request, a sliding TTL, and one more interaction with two-replica breaker divergence — to soften a once-per-outage cost. The ledger already records `route_reason` and `ttft_ms` per row, so this cost is measurable before it is paid for | the revival signal is observable without building anything: post-recovery ledger rows for sessions that served on failover showing a material TTFT regression. If that appears, D8's map is the plug-in point and earns its own spec |
| P6-4 | Every breaker transition is **one log line + one counter increment**: `gateway_breaker_transitions_total{provider,state}` on the existing minimal Prometheus registry, state ∈ `open`, `half-open`, `closed`, `quota-backoff`; one INFO line per probe result carrying the streak (n of 3). The current split of seats stays: the forwarder logs, the breaker stays log-free | The owner must be able to SEE stickiness working in `kubectl logs` — today `circuit_close` can mean "one lucky probe," and nothing counts transitions at all. One line and one counter per transition keeps the observable equal to the state machine, no more | metrics-exposure test: each transition increments exactly its labeled counter; a log-assertion test pins one line per transition and the probe-result lines |
| P6-5 | Stances. **D9 unchanged**: failover stays pre-first-byte, at most one move per request, the move stays immediate (the shipped reading — the design's jittered backoff/Retry-After honoring was not shipped and this phase does not reopen it); probes are ordinary admitted user requests, never synthetic health calls — no spend without a user behind it. **Per-replica divergence stays**: two replicas, two in-process breakers; quota backoff adds no shared state and does not drag D5's Redis onto the route path. A restart forgets a backoff and pays at most one probe | Synthetic probes spend money on no one's request, and recovery evidence drawn from real traffic is the honest kind. Shared breaker state would make routing depend on Redis health — the breaker is a preference and must never become an outage. Divergence is bounded: both replicas see the same 429 stream and enter backoff within one backoff of each other | RoutePlanner tests: a provider in backoff plans failover-only exactly as an open circuit does; no-failover still routes home; a fresh breaker (post-restart state) plans home; a call-count test with the fake Redis client pins zero Redis round-trips on the route path |
| P6-6 | The registry's MiniMax rows gain failover pairs — `minimax-m4 → deepseek-v4-pro`, `minimax-m3.1-flash → deepseek-flash` (Jay, 2026-12-11) — gated on a **live probe before the registry edit**: DeepSeek must accept a thinking-enabled Anthropic body end-to-end, the same live-probe discipline the MiniMax rows themselves were verified with (2026-12-10). The registry comment block ("MiniMax is manual selection only — no failover pair, in either direction") is rewritten when the edit lands | The manual-only stance exists because a GLM→MiniMax failover could deliver a thinking-disabled body that MiniMax 400s — a working request turned into a client-visible error. The MiniMax→DeepSeek direction has no such hazard: a thinking-disabled body is refused by MiniMax itself before any failover (its 400 is non-retryable and passes through verbatim, never reaching DeepSeek). With a pair, P6-2's quota-429 classification covers MiniMax's failover path too, closing the terminal-pass-through asymmetry | the probe transcript pinned as the plan-time gate: DeepSeek answers 200 to a thinking-enabled Anthropic body through the deployed path, or the edit does not land; a registry test pins both new pairs resolving to configured providers |

## Testing expectations

- Breaker state machine (unit, `MutableClock`): open at 5; the P6-1 streak
  (flap never closes, 3-in-window closes, lapsed window resets); quota
  backoff entry, elapse, and re-arm; lost-probe re-arm preserved.
- Classification (unit): fake 429 bodies through the classifier — quota
  shape, rate shape, unmarked, oversized body (bounded read does not hang or
  buffer unboundedly); markers load from the registry.
- Route planning (unit): backoff state plans like open; preference-never-pin
  preserved; zero Redis calls on the route path.
- Observability: counter exposure per transition; one log line per
  transition and per probe result.
- Wire probe (plan-gated, before coding): capture real 429 bodies from the
  deployed GLM endpoint (`open.bigmodel.cn/api/anthropic`) for both families
  — the z.ai docs describe the codes but the deployed endpoint is the only
  authority; the execution log records the probe. Fixtures transcribe what
  the probe saw.
- P6-6 live probe (plan-time gate, T0 by Jay's directive — a registry-data
  edit, no product code): DeepSeek accepts a thinking-enabled Anthropic body
  end-to-end through the deployed path, or the MiniMax pairs do not land.
- Unchanged gates stay green: golden bytes, NoRawPrint, coverage ≥ 80%.

## Out of scope (the wall)

- Multi-home routing: one home per model stays; the one registry failover
  change is P6-6's MiniMax→DeepSeek pairs — GLM→MiniMax stays manual-only
  (the thinking-disabled 400 hazard is that direction's).
- Per-key or per-team provider preference; admin overrides of breaker or
  backoff state.
- Session affinity beyond P6-3's wall: no Redis affinity map, no D8
  implementation.
- Synthetic probes or scheduled health checks against providers.
- Reopening D9's retry shape (jittered backoff, Retry-After honoring on the
  failover move).
- Shared cross-replica breaker state.

## Amendments log

- 2026-12-11 — born at 0.1 from the phase-6 re-scope ruling: sticky failover
  with honest recovery replaces session affinity as the phase's deliverable;
  D8 itself is untouched.
- 2026-12-11 — Jay ruled on the draft's open points before any version bump:
  the P6-1/P6-2 numbers accepted as written (3 consecutive probes, 10-minute
  recovery window, 6-h default backoff, 24-h clamp); P6-3 stays walled; P6-6
  added — MiniMax gains DeepSeek failover pairs, live-probe gated. Version
  stays 0.1; the decision content is stabilized.
