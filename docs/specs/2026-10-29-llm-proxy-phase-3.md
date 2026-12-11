# LLM Proxy — Phase 3 Spec: DeepSeek + Model Registry + Failover

```yaml
id: 2026-10-29-llm-proxy-phase-3
status: implemented
version: 0.4
supersedes: none
implemented-by: "#2"
criticality: T2  # first sanctioned body rewrite on the hot path (D7) + a second
                 # provider secret boundary (D11); money data (price book) ships
                 # with no money path yet, but the routing decisions are contract.
parent: 2026-10-27-llm-proxy-design@D1–D13
approved-by: Jay  # restated claim in amendments log, 2026-10-29; 0.2 amendment
                  # flagged for sign-off at the phase-3 PR
```

## Context

Build-order step 3 of the design spec: **DeepSeek + model registry + circuit
breaker + failover.** Today the gateway is single-provider: `ProviderConfig`
hardcodes GLM (`Main.java`), the requested model string is forwarded verbatim,
`route_reason` is hardcoded `"home"` in every usage event, and a model the
provider doesn't know is forwarded anyway to fail on its time.

Two live observations (2026-10-29, gateway usage events, 24h window) make this
phase concrete rather than abstract:

- **21% of glm-5.3 requests (43/203) stalled past the 60s first-byte timeout**
  and surfaced as 502s; many with nothing else in flight. A failover target
  converts each stall from "60s hang, then error, then client retry" into
  "60s, then a second provider attempt".
- **Claude-family model names** (`claude-opus-4-7`, `claude-sonnet-4-6`) are
  forwarded raw and fail intermittently upstream. A registry alias gives them
  a real home instead of a hopeful forward.

Phase 3 deliberately contains **no Redis** (rate limits/budgets are phase 4,
the affinity map phase 5, the metering consumer phase 6). The circuit breaker
is in-process per gateway replica; the affinity migration ("failover is a
migration, not a detour", D8) gets its persisted form in phase 5.

## Decisions

| ID | Decision | Rationale | Falsifier |
|----|----------|-----------|-----------|
| P3-1 | Model registry ships as versioned YAML in `model-registry/` (models + aliases + failover pairs + provider capabilities + price book), rolled out via kustomize `configMapGenerator`, mounted into the gateway pod, parsed once at startup. Registry changes re-roll via a new `make policy` target (`kubectl apply -k`, ConfigMap hash triggers rollout); no hot reload. | D6: fleet config is git-versioned data; parsing once at startup keeps the hot path allocation-free; the hash-suffixed ConfigMap makes "registry changed but pods didn't" impossible | `ModelRegistryTest` parses the repo's actual `model-registry/*.yaml` and asserts invariants: unique ids, failover targets exist and are not self-referential, provider known, price entry + version present per model. Schema drift fails `make test` |
| P3-2 | Resolution: requested `model` → registry lookup, ASCII-case-insensitive → `(provider, model_id, failover)`. Unregistered model → gateway-originated 404 `invalid_request_error` ("unknown model") **before** any provider call. Registry includes aliases for the Claude family (`claude-opus-4-7`, `claude-sonnet-4-6`, …) targeting GLM models, plus every id observed in live traffic (`glm-5.2`, `glm-5.3`, `glm-5.3-flash`, `glm-5v-turbo`, `glm-4.6`, `deepseek-chat`, `deepseek-reasoner`). | Forwarding unknown models wastes a provider round-trip and fails on the provider's clock; live traffic proved both case-variants and Claude-name requests arrive; the registry is data — model drift is a YAML bump (design "Open risks") | Gateway test: unknown model → 404, `FakeProvider.capturedRequests()` empty; resolution unit test: `GLM-5.3-Flash` and `glm-5.3-flash` resolve identically; alias resolves to its target |
| P3-3 | Model allowlist is checked against the **canonical registry id after resolution**, not the raw requested string; `*` unchanged. Aliases inherit their target's permission and can never widen access. | Allowlist semantics are about which models a key may use, not which spelling; checking raw strings would let an alias bypass an allowlist entry | Gateway test: key allowlists `glm-5.2` only — request via alias→`glm-5.2` passes (200 through FakeProvider), alias→`deepseek-chat` 403s before any provider call |
| P3-4 | The sanctioned rewrite (D7) is a **byte-level splice of the `model` value only**, and fires **iff** requested and `model_id` differ other than by ASCII case. Case-only variants forward the original bytes untouched. | Re-serialization kills the provider prefix cache (D7); gratuitous case-normalization rewrites the body on every request from a case-variant client and busts the cache prefix; live logs show both case variants get 200 from the provider | `GatewayGoldenBytesTest` stays green (case-variant request forwards byte-identical); new golden-variant test: aliased request's forwarded body equals the original **modulo the `model` string value** (asserted on parsed JSON equality + byte diff confined to that value) |
| P3-5 | Two provider configs: `glm` (env `GLM_API_KEY`/`GLM_BASE_URL`) and `deepseek` (env `DEEPSEEK_API_KEY`, default base `https://api.deepseek.com/anthropic`). Missing/blank provider key ⇒ that provider is not routed to: loud startup log + registry models pointing at it return 502 with a fixed-string `api_error("no provider is available to serve this model")` naming no provider — which provider is missing is operator knowledge and goes to the server log only (D11 fail-closed, never a silent fallback). `smoke-lite` skips an unconfigured provider cleanly. | D11; the deployment must run GLM-only until a DeepSeek key exists, visibly; the client-facing body must not disclose the model→provider topology to arbitrary valid keys | Gateway test booted without `DEEPSEEK_API_KEY`: deepseek-routed model → 502 with the fixed string and a body containing no provider name, and the startup log line is asserted; smoke-lite output shows the skip |
| P3-6 | Retry/failover (D9, made precise): **at most 2 provider attempts per request**. Attempt 1 = home provider (registry primary; if the home's breaker is open, attempt 1 *is* the failover target — no stall waiting for a provider we believe is down). On a retryable failure of attempt 1 — connection error, 429, any 5xx (529 included), or first-byte timeout — attempt 2 goes **immediately to the failover target**. A model with no resolvable failover target gets a single attempt whose outcome passes through verbatim (no same-provider retry: every registry model ships a pair, and honoring `Retry-After` would park request threads on provider timing — see amendment 0.2). Never any retry after the first byte reached the client. | "max 2 attempts, then failover" read as: the failover pair is the retry; a same-provider retry against a provider that just timed out doubles the stall; a half-sent SSE stream cannot be replayed (D9) | Retry-policy unit tests: exactly the attempt sequences above, zero attempts added after first byte; failover e2e on FakeProvider: primary returns 500 → the request lands on the failover provider with the spliced `model`, response 200, usage event carries `route_reason=failover` |
| P3-7 | Circuit breaker: per provider, **in-process** (ConcurrentHashMap; no Redis in this phase), consecutive-retryable-failure threshold **5**, open for **30s**, then half-open admits a single probe request; probe success closes, probe failure re-opens. Open ⇒ P3-6's home skip. Only retryable failures (429/5xx/conn/first-byte-timeout) count; 4xx never trips it. Constants live in code. | Cheap, testable degradation memory; per-replica divergence (2 replicas, independent views) is acceptable and documented — the breaker is a preference, not a pin (D8 language) | State-machine unit tests with a mutable `Clock`: closed→open at 5, open→half-open at +30s, half-open→closed on success, half-open→open on failure; gateway test: after 5 failures, one request routes to failover with the primary FakeProvider receiving **zero** calls |
| P3-8 | Usage events become truthful: `provider` = provider that served, `providerModel` = the spliced `model_id` (post-rewrite), `routeReason` ∈ {`home`, `failover`} (breaker-forced reroute counts as `failover`; vocabulary frozen — the phase-6 ledger reads it). Since amendment 0.4 it also carries `requestId`, the gateway-generated id of the request that produced the event — additive; no existing field or vocabulary value changes. | The ledger's per-provider/per-model join (D10, invoice seam D13) is only as good as these fields; today all three are wrong for anything but the GLM happy path | Failover e2e (P3-6) and normal-path tests assert the triple (`provider`, `providerModel`, `routeReason`) on emitted events, and the event's `requestId` equals its request's log line |
| P3-9 | The price book ships **now as registry data** — per model: input / output / cache-write / cache-read unit price (CNY per Mtok, list prices from bigmodel.cn and deepseek published pricing) + a `version` string — parsed and version-stamped by the loader, consumed by nothing until phase 6. | One config-review moment for prices; phase 6 then builds only the consumer. Costs on a subscription plan are internal accounting, clearly labeled as such in the YAML comment | `ModelRegistryTest` asserts every model carries all four price fields and the file carries a version; a missing field fails the build |
| P3-10 | Registry code lives in `common/` as records + a Jackson-YAML codec (adds `jackson-dataformat-yaml`); file reading and wiring stay in `gateway/`. Module purity unchanged. | Records + codecs, no I/O (repo rule 3); both services will read the same contract in phase 6 | `./gradlew check` module-dependency shape: gateway depends on common, never the reverse; codec unit tests feed YAML strings, never files |

## Testing expectations

- **TDD, ≥80% coverage**, `./gradlew check` green, wiring classes excluded as
  before.
- **Golden bytes stay gating** (repo rule 11): the existing test must remain
  green untouched semantics (case-variant forward is byte-identical), plus the
  modulo-`model` variant test (P3-4).
- Unit (no network): registry parse + invariants (P3-1), resolution
  case-insensitivity + alias + unknown-model (P3-2), allowlist-after-resolution
  (P3-3), splice correctness incl. escaped/unicode model strings (P3-4),
  retry-policy attempt sequences (P3-6), breaker state machine with injected
  clock (P3-7).
- Gateway-level on `FakeProvider` (local canned SSE, "provider down" roles):
  failover happy path, breaker-open home skip, fail-closed deepseek-absent,
  404-before-forward, truthful usage events (P3-8).
- `make smoke-lite` grows: per-provider non-stream + stream (skipping cleanly
  any provider whose key is absent), one forced-failover scenario (primary
  pointed at a dead port via test config), and the **streams_active assertion
  restored** (phase-2 carry-forward).
- **DeepSeek dialect spike** (task, not test): one live scripted call to
  `api.deepseek.com/anthropic` verifying the usage-field shape (cache fields in
  particular); findings into `docs/notes/` beside the GLM note. The registry's
  per-provider dialect map stays empty unless the spike shows a divergence.
- Cache-hit e2e must stay green through the deployed gateway — it now also
  guards the no-rewrite prefix stability on the GLM path.

## Out of scope (the wall)

- **Redis, entirely**: rate limits + budgets (phase 4), the persisted affinity
  map (phase 5), usage-event stream (phase 6). The breaker being in-process is
  the accepted phase-3 shape, not a debt item.
- **Metering consumer, `llm usage` real data, cost arithmetic** (phase 6 — the
  price book here is inert data).
- **Hot registry reload** — startup parse + `make policy` re-roll only.
- **Tools-capability enforcement at route time** — the capability list ships as
  data; failover eligibility consults `streaming` only (from the tee's
  `stream` fact). Tool-presence detection would extend the sanctioned parse
  beyond its three fields; deferred until a provider actually lacks tools.
- **Changing the 60s first-byte timeout** — binding at the parent spec
  (step 6); revisiting it is a parent amendment, not a phase-3 rider.
- Mid-stream failover (never — D9), >2 providers, per-key routing overrides,
  DeepSeek's native OpenAI dialect, schema migrations (none needed:
  `route_reason`/`provider` columns already exist).

## Amendments log

| Version | Date | Change |
|---------|------|--------|
| 0.1 | 2026-10-29 | Draft for review. |
| 0.1 | 2026-10-29 | **Approved (T2 restated claim, verbatim):** "phase 3 enables dual model support by adding model registry and resillence fail over so that if one model provider is down, we still can safely auto switch to the 2nd provider, and resillence circuitbreaker is added so that we can back off instead of blocking on failed provider with resources locked. I accept that once model has to be switched from the client side, but at least it is not a service outage." One correction recorded at approval: the model switch is server-side (sanctioned rewrite, P3-4/P3-6) — no client-side switch is ever required; the accepted cost is a changed serving model mid-session and a cold prefix cache on the failover provider. |
| 0.2 | 2026-10-29 | P3-6 amended on final-review disposition: the "same-provider retry honoring Retry-After when no failover target is resolvable" clause is dropped — every registry model ships a failover pair so the clause is unreachable as shipped, and parking request threads on provider-supplied timing buys nothing. A pair-less model added later reopens the clause deliberately. Owner sign-off required at the phase-3 PR merge (T2). |
| 0.3 | 2026-12-04 | P3-5 amended on review disposition: the route-refused 502 body becomes a fixed string naming no provider (was `api_error("provider not configured: deepseek")`) — any valid key could probe the model→provider topology otherwise. The specific refusal reason moves to the server log. Owner sign-off required at the phase-3 PR merge (T2). |
| 0.4 | 2026-12-06 | P3-8 amended by the logging spec (`2026-12-06-logging` L8): the usage event gains an additive `requestId` — the gateway-generated id of the request that produced it — so a request's log line and its usage record can be joined without merging the streams. No existing field or vocabulary value changes. Owner sign-off at the logging PR merge: Jay, 2026-12-08 — "review approved, u may merge the pr". |
