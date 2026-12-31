# LLM Gateway — Failover Stickiness Spec

```yaml
id: 2026-12-11-failover-stickiness
status: implemented
version: 0.4
supersedes: none
implemented-by: "#17"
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
| P6-2 | Every 429 enters an **escalating backoff** keyed to consecutive 429s — 30 s → 2 m → 10 m → 30 m cap, then steady 30 m probing, the schedule fixed in code; the streak survives non-429 failures (they keep their own open-window accounting) and resets on any success. At expiry the ordinary half-open probe applies; a 429 at the probe escalates to the next slot. Status only — no body read, no marker table, no per-provider knowledge (0.2 ruling, replacing the marker design) | A rate limit heals in seconds and costs one short park; a plan exhaustion flaps ~4–5 times (each hop absorbed by the failover pair) and then probes on a short steady cadence — both without classifying provider bodies whose code taxonomy rots silently. Manual resume is P6-7's endpoint | state-machine tests: each schedule slot, streak survival across a non-429 failure, reset on success, the 30 m cap, re-escalation on a 429 at the expiry probe |
| P6-3 | **Session stickiness: on the wall.** Recovery flips every session home at once; the accepted cost is one cold-cache first turn per session that warmed on the failover provider. No per-session route state ships in this phase | The 2026-12-08 build-order amendment already ruled affinity rare-event insurance, not a daily saver. Per-session homes re-import D8's Redis map — a hot-path read/write every request, a sliding TTL, and one more interaction with two-replica breaker divergence — to soften a once-per-outage cost. The ledger already records `route_reason` and `ttft_ms` per row, so this cost is measurable before it is paid for | the revival signal is observable without building anything: post-recovery ledger rows for sessions that served on failover showing a material TTFT regression. If that appears, D8's map is the plug-in point and earns its own spec |
| P6-4 | Every breaker transition is **one log line + one counter increment**: `gateway_breaker_transitions_total{provider,state}` on the existing minimal Prometheus registry, state ∈ `open`, `half-open`, `closed`, `backoff`; one INFO line per probe result carrying the streak (n of 3). The current split of seats stays: the forwarder logs, the breaker stays log-free | The owner must be able to SEE stickiness working in `kubectl logs` — today `circuit_close` can mean "one lucky probe," and nothing counts transitions at all. One line and one counter per transition keeps the observable equal to the state machine, no more | metrics-exposure test: each transition increments exactly its labeled counter; a log-assertion test pins one line per transition and the probe-result lines |
| P6-5 | Stances. **D9 unchanged**: failover stays pre-first-byte, at most one move per request, the move stays immediate (the shipped reading — the design's jittered backoff/Retry-After honoring was not shipped and this phase does not reopen it); probes are ordinary admitted user requests, never synthetic health calls — no spend without a user behind it. **Per-replica divergence stays**: two replicas, two in-process breakers; backoff adds no shared state and does not drag D5's Redis onto the route path. A restart forgets a backoff and pays at most one probe | Synthetic probes spend money on no one's request, and recovery evidence drawn from real traffic is the honest kind. Shared breaker state would make routing depend on Redis health — the breaker is a preference and must never become an outage. Divergence is bounded: both replicas see the same 429 stream and enter backoff within one backoff of each other | RoutePlanner tests: a provider in backoff plans failover-only exactly as an open circuit does; no-failover still routes home; a fresh breaker (post-restart state) plans home; a call-count test with the fake Redis client pins zero Redis round-trips on the route path |
| P6-6 | **Failover pairs are GLM ↔ MiniMax within a tier** (Jay, 2026-12-31): both GLM pro rows (`glm-5.3`, `glm-5.4`) and both pro aliases fail over to `minimax-m4`; `glm-5.3-flash` fails over to `minimax-m3.1-flash`; `minimax-m4 → glm-5.3` and `minimax-m3.1-flash → glm-5.3-flash`. **DeepSeek is manual selection only**: nothing fails over to a DeepSeek row and the DeepSeek rows fail over to nothing | The two subscription homes cover each other; DeepSeek is the owner's explicit pick, not an automatic one. The accepted cost is the hazard this spec's 0.1–0.3 walled off: a GLM hop that answers 429 or 5xx is replayed on MiniMax with its body unchanged, and MiniMax answers 400 to a body carrying `thinking.type="disabled"` and to a history containing GLM's `mcp_tool_use` / `mcp_tool_result` blocks (probed 2026-12-14). A 400 is non-retryable, so a request of either shape fails visibly while GLM is parked — where the DeepSeek pair absorbed it. P6-2's every-429 backoff covers both directions | `ModelRegistryTest` pins every pair above and both DeepSeek rows resolving with no failover; smoke-lite's forced GLM failure leg is served 200 by MiniMax with a `failover` usage event |
| P6-7 | **Admin breaker endpoints on the gateway** (0.3 ruling): `GET /admin/breakers` returns each provider's live state on this pod (closed/open/half-open/backoff, backoff-until when parked; a recovering breaker renders `open` with its current streak); `POST /admin/breakers/{provider}/reset` clears that provider's breaker state — streaks, failures, and backoff — so the next request probes immediately. Both answer only to the existing admin bearer token (the shared secret wired into the gateway deployment as an env var; virtual-key auth never reaches them; 401 shape as elsewhere). Per-pod by construction — in-process state — so the runbook loops the gateway pods; at a fleet of two that is two curls | The owner pays for the subscription while failover spends at the margin, so "I know it is back" must not wait out a cap, and a restart is too blunt a lever (owner ruling). The GET halves the guesswork: see the state before and after resetting it | admin-auth tests: both endpoints 401 without/with a wrong token, answer with it; reset clears each state a test parks a breaker in; the GET renders every state shape; a breakerless provider name 404s |

## Testing expectations

- Breaker state machine (unit, `MutableClock`): open at 5; the P6-1 streak
  (flap never closes, 3-in-window closes, lapsed window resets); quota
  backoff entry, elapse, and re-arm; lost-probe re-arm preserved.
- Escalation (unit): consecutive-429 schedule slots, streak survival across
  a non-429 failure, reset on any success, the 30 m cap, and re-escalation on
  a 429 at the expiry probe.
- Route planning (unit): backoff state plans like open; preference-never-pin
  preserved; zero Redis calls on the route path.
- Observability: counter exposure per transition; one log line per
  transition and per probe result.
- Registry pairs (P6-6): the fleet-file test pins every GLM and MiniMax
  pair and both DeepSeek rows resolving with no failover; smoke-lite's
  forced GLM failure leg is served by MiniMax.
- Admin endpoints (unit): the P6-7 falsifiers above.
- Unchanged gates stay green: golden bytes, NoRawPrint, coverage ≥ 80%.

## Out of scope (the wall)

- Multi-home routing: one home per model stays; the registry's single
  failover target per model is P6-6's GLM↔MiniMax pairing — DeepSeek is
  reached by naming it, never by a hop.
- Per-key or per-team provider preference.
- Session affinity beyond P6-3's wall: no Redis affinity map, no D8
  implementation.
- Synthetic probes or scheduled health checks against providers.
- Reopening D9's retry shape (jittered backoff, Retry-After honoring on the
  failover move).
- Shared cross-replica breaker state.

## Amendments log

- 0.4 — (2026-12-31, Jay) P6-6 replaced in full: the pairs become GLM ↔
  MiniMax within a tier (pro to `minimax-m4`, flash to
  `minimax-m3.1-flash`, and both MiniMax rows back to GLM), and DeepSeek
  leaves the automatic path — manual selection only, no pair in either
  direction. The wall's "GLM→MiniMax stays manual-only" line goes with it:
  the direction's two 400 hazards (thinking-disabled body, replayed
  `mcp_tool_use` history) are accepted as the cost, recorded in P6-6 and in
  the registry comment block. The same ruling retires `glm-5.2`, `glm-4.7`
  and `glm-4.6` from the registry — the fleet's GLM rows are `glm-5.3`,
  `glm-5.4` and `glm-5.3-flash`. No other decision changes; P6-1 through
  P6-5 and P6-7 stand as shipped.

- 0.3 — (2026-12-11, Jay) Two rulings after walking the subscription's real
  quota shape (weekly reset; 5-hour cap inside the week): the escalation cap
  drops 6 h → 30 m with steady 30 m probing (probes are near-free absorbed
  hops, while overshoot burns failover spend against a prepaid subscription);
  and P6-7 adds admin breaker endpoints — the wall's "admin overrides" item
  reopened by the owner, restart ruled too blunt a resume lever. The
  P6-2 schedule and its falsifier retuned accordingly.

- 0.2 — (2026-12-11, Jay) P6-2 replaced in full: body-marker classification
  dies (the T0 probe's 14 mostly-unobserved codes overfit z.ai's current
  taxonomy; substrings false-positive; the observed bodies carry no reset
  time, so the 6 h default was doing all the work regardless) in favor of a
  status-only escalating 429 backoff. T1's machinery reverted (commit
  a47f572); the 1113/1302 wire shapes stay recorded in the plan's T0
  transcript as fleet knowledge. Manual-resume stance recorded: the in-process
  breaker means a gateway rollout restart is the operator's override; a
  dedicated admin reset endpoint stays on the wall as deferred.

- 2026-12-11 — born at 0.1 from the phase-6 re-scope ruling: sticky failover
  with honest recovery replaces session affinity as the phase's deliverable;
  D8 itself is untouched.
- 2026-12-11 — Jay ruled on the draft's open points before any version bump:
  the P6-1/P6-2 numbers accepted as written (3 consecutive probes, 10-minute
  recovery window, 6-h default backoff, 24-h clamp); P6-3 stays walled; P6-6
  added — MiniMax gains DeepSeek failover pairs, live-probe gated. Version
  stays 0.1; the decision content is stabilized.
