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

- Identical prefix with `cache_control: {"type": "ephemeral"}` on the system
  block: turn 2 `input_tokens` unchanged (24), `cache_read_input_tokens` 0.
- **The probe could not have shown a cache hit**: its prefix (~24 tokens) is
  far below any provider's minimum cacheable prefix (Anthropic requires
  >=1024 tokens before a breakpoint can hit; z.ai's caching follows the same
  shape). The 0 is expected at this size, NOT evidence that GLM lacks prompt
  caching — the `cache_read_input_tokens` field being present at all says the
  reporting path exists.
- Verification path: after the 1ec6a1e parser fix is deployed, real Claude
  Code traffic through the gateway (multi-K-token prefixes resent every turn)
  is the proper experiment — `cacheReadTokens > 0` in the gateway usage lines
  on turn 2+ of a session proves caching end-to-end. A controlled variant is
  the same probe with a >=1024-token filler system block.
- Conclusion for the cache-hit e2e gating test: unchanged — assert
  golden-bytes byte-fidelity (provider-agnostic); a cache-read assertion
  belongs only where/when the provider reports it at realistic prefix sizes.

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
