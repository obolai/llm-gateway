# Cache control for agent builders

How to use `cache_control` so an agent's requests hit the provider's KV
cache — written from captured real traffic through this gateway
(2026-12-12, `GATEWAY_DEBUG_BODIES` full captures) plus the fleet's
provider dialect notes.

## The model to hold

A cache hit is a **byte-identical prefix match**. The provider caches the
token prefix of a request and re-reads it when a later request begins with
exactly those bytes; `cache_control` breakpoints mark where a cacheable
prefix ENDS. Everything else is consequence.

## What real traffic does (the pattern to copy)

Claude Code's requests carry `{"type": "ephemeral"}` on ~4 blocks, each at
the end of a stability boundary:

| Breakpoint | End of… | Why there |
|---|---|---|
| 1 | the tools definition tail | largest, most stable prefix |
| 2 | the system prompt's last block | second-largest stable prefix |
| 3 | a mid-conversation content block | the conversation-so-far prefix |
| 4 | the latest stable turn's tail | so each new turn extends the hit |

Nothing carries a breakpoint inside volatile content — always at the end
of a chunk that will never change again. A warm turn then reads back
thousands of tokens at cache-read price (observed: 8 832 tokens on a
warm GLM turn; $0.26/M cache-read vs $1.40/M input on the glm-5.x rows).

## Rules for an agent

1. **Append-only conversation.** Never edit, re-order, or re-serialize
   earlier messages. Tool results go back in call order — frameworks that
   sort results by tool name silently break the prefix every turn.
2. **Volatile data goes last.** Timestamps, request ids, current-time
   injections, changing file listings — none of it in `system` or early
   messages. Anything that changes belongs in the newest user turn.
3. **Breakpoints at boundaries only, few of them.** One at the end of
   tools/system (the big win), one at the conversation tail. Four is the
   protocol maximum; extra entries buy nothing.
4. **Trim history in big chunks at turn boundaries.** A smooth sliding
   window rewrites the prefix every turn — the anti-pattern. Infrequent
   cuts keep long stretches byte-stable.
5. **Deterministic serialization.** Same field order, same JSON encoding,
   every turn. The gateway forwards bytes faithfully (design D7), so what
   reaches the provider is exactly what the agent emits — prefix stability
   is entirely the client's responsibility.
6. **Measure, don't guess.** The ledger records `cache_read_input_tokens`
   per row, so hit rate and savings are queryable:

   ```sql
   SELECT logical_model, count(*),
          sum(cache_read_input_tokens) AS cache_read,
          sum(input_tokens) AS input
   FROM usage_events WHERE ts > now() - interval '1 day'
   GROUP BY 1;
   ```

   Hit rate = cache_read / (cache_read + input). Check it after any agent
   change.

## Provider notes (this fleet)

- **GLM**: caches by prefix AUTOMATICALLY, server-side — observed 52/74
  responses reading cache with zero `cache_control` sent
  (docs/notes/glm-usage-dialect.md). Explicit breakpoints are honored too
  and make hits deterministic. Rules 1–2 matter even without breakpoints:
  a mutating prefix forfeits the free hits.
- **MiniMax**: reports `cache_read_input_tokens` natively in its usage
  frames.
- **DeepSeek**: automatic server-side context caching; explicit
  breakpoints unnecessary but harmless.
- **Anthropic**: requires explicit `cache_control` — breakpoints are the
  only way to engage caching there.

Sending `cache_control` regardless of provider is the portable choice:
required where it matters, honored or harmless everywhere else.

## Evidence

- Full request/response captures 2026-12-12 via `GATEWAY_DEBUG_BODIES`
  with `GATEWAY_DEBUG_BODY_CAP_BYTES` raised (the 185 KB Claude Code
  request with 4 breakpoints; the 18-frame SSE response with usage in the
  final `message_delta`).
- Warm-turn cache reads observed 2026-12-11 through the deployed gateway.
- Prefix-automatic GLM caching: docs/notes/glm-usage-dialect.md (October
  evidence, confirmed through the gateway).
