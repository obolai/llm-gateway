# DeepSeek usage dialect — observed live

Status: **filled from live probe 2026-12-04** (`api.deepseek.com/anthropic`,
key issued 2026-12-04; the 2026-10-29 deferral below is closed). Registry ids
verified live: `deepseek-v4-pro` and `deepseek-flash` both resolve (HTTP 200,
model echoed verbatim) — the pricing-page names are the API names.

## Fields observed in `usage` (non-streaming)

- input_tokens:                    present, Anthropic field name
- output_tokens:                   present
- cache_creation_input_tokens:     **PRESENT (0 on probe)** — unlike GLM,
                                   which never sends this field
- cache_read_input_tokens:         present, 0 on probe
- non-Anthropic fields:            `service_tier`,
                                   `output_tokens_details.thinking_tokens`
                                   (v4-pro emits thinking deltas even on a
                                   "say OK" prompt) — ignored by the tee parser

## Streaming (`message_start` / `message_delta` usage fields)

- `message_start.message.usage`: `{"input_tokens": 95, "output_tokens": 0,
  cache fields…}` — **REAL input tokens in message_start**, unlike GLM's
  zeros-on-message_start dialect.
- `message_delta.usage`: the complete final block (input + cache + output).
- Consequence for the metering dialect map: the SseTeeParser's phase-1
  latest-wins-across-both-frames strategy covers both dialects unchanged —
  no DeepSeek-specific code path. `cache_creation` now flows for DeepSeek
  (GLM stays 0); thinking tokens land inside `output_tokens`.

## Caching

- Probe prefix (~95 tokens): `cache_read_input_tokens` 0 on both turns —
  below threshold, same small-prefix shape GLM showed on 2026-10-28; NOT
  evidence of absent caching. `cache_control` breakpoints were accepted
  without error. Re-check on a realistic (>=1K token) prefix if the ledger
  ever needs DeepSeek cache accounting.

## Gateway-level confirmation (2026-12-04 smoke, registry 2026-12-03.1)

- Direct deepseek route through the gateway: non-stream + stream green,
  usage parsed with `cache_creation_input_tokens` present.
- Forced failover (glm pointed at a dead port): glm-5.4 request served by
  the deepseek pair, spliced to `deepseek-v4-pro`, usage event metered
  `provider=deepseek, providerModel=deepseek-v4-pro, routeReason=failover`.

## Historical: the 2026-10-29 deferral (closed)

No key was issued at phase-3 time; the note then recorded the exact re-run
command and what the official pricing page established (current names
deepseek-flash / deepseek-v4-pro; chat/reasoner retired; USD off-peak
prices). All now superseded by the live observations above.
