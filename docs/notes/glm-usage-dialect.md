# GLM Anthropic endpoint — usage dialect (spike 2026-10-28)

Status: filled from live probe 2026-10-28 (`scripts/probe-usage.sh`, glm-4.6,
default `GLM_BASE_URL` = https://api.z.ai/api/anthropic) plus gateway live logs.

## Fields observed in `usage` (non-streaming)

- input_tokens:            present, Anthropic field name (turn 1: 24)
- output_tokens:           present (turn 1: 21; turn 2: 32)
- cache_creation_input_tokens: ABSENT — GLM never sends this field
- cache_read_input_tokens: present, 0 in both turns
- non-Anthropic fields:    `server_tool_use.web_search_requests`,
                           `service_tier` — ignored by the tee parser

## Streaming (`message_start` / `message_delta`) usage fields

- `message_start.message.usage`: `{"input_tokens": 0, "output_tokens": 0}` —
  **zeros on GLM**
- `message_delta.usage`: the **real, complete usage block** — `input_tokens` 24,
  `output_tokens` 32, `cache_read_input_tokens` 0, plus `server_tool_use` and
  `service_tier`. Unlike Anthropic (input in message_start, cumulative output
  in message_delta), GLM delivers everything in message_delta.
- Other frames — `ping`, `thinking_delta` / `signature_delta` content blocks —
  carry no usage.

## Turn 2 cache behavior

- Probe turns (~24-token prefix): `cache_read_input_tokens` 0 — expected, the
  prefix is below the cache threshold (see below). NOT evidence of absent
  caching.
- **GLM prompt caching is real, automatic, and frequent — confirmed from
  genie-agent transcripts** (74 real multi-turn exchanges against
  `open.bigmodel.cn/api/anthropic`, 2026-10-25..27): 52/74 responses carried
  `cache_read_input_tokens > 0`, max 6,720, typical 1,536–1,728 (all
  multiples of 64 — block-granular). **Zero requests carried `cache_control`
  breakpoints** — caching is server-side and automatic by prefix, no explicit
  breakpoints required. `cache_creation_input_tokens` never appears.
- Usage semantics match Anthropic: `input_tokens` counts only the uncached
  portion (observed input 23 + cache_read 1600 in one exchange).
- Implication for D7/byte-fidelity: with automatic prefix caching, ANY body
  re-serialization silently kills cache hits on every request — breakpoints
  or not. The golden-bytes gate protects exactly this.
- Conclusion for the cache-hit e2e gating test: it CAN run against GLM using
  a realistic-size prefix (>=1K tokens, e.g. a filler system block, two turns)
  — no cache_control needed. The default Claude Code traffic through the
  gateway should show `cacheReadTokens > 0` from turn 2 onward.
- **Confirmed 2026-10-28**: after deploying the 1ec6a1e parser fix
  (image 3ecc912), gateway-routed Claude Code traffic shows
  `cache_read_input_tokens > 0` in the gateway usage lines — live proof of
  both the GLM dialect fix and D7 byte-fidelity end-to-end.

## `metadata.user_id` shape (observed via gateway live logs)

- Claude Code currently sends `metadata.user_id` as a JSON string shaped
  `{"session_id":"<uuid>"}` — not the `user_…_session_…` flat string the
  phase-1 extractor assumes (gateway logs show mangled values). The phase-5
  affinity extractor must parse this shape (JSON object → `session_id`).

## Consequence for the metering dialect map (spec phase 6)

- GLM mapping: read **all four counters from `message_delta.usage`**
  (message_start is zeros); `cache_creation` is never reported (stays 0);
  input/cache field names are Anthropic-native — no renaming needed for GLM.
  DeepSeek's shape is still unprobed — the phase-3 plan should run the same
  probe against DeepSeek before relying on one code path.
- Phase-1 action taken: `SseTeeParser` updated to read input/cache/output from
  both message_start and message_delta (latest-wins), fixing the
  `inputTokens: 0` under-metering observed in live logs 2026-10-28.
