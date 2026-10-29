# DeepSeek usage dialect — deferred (no key issued)

Status: **spike deferred 2026-10-29 — no `DEEPSEEK_API_KEY` issued yet.**
The registry's deepseek model ids carry the risk until this note is replaced
by real observations; when a key exists, run:

```bash
export DEEPSEEK_API_KEY=…
GLM_BASE_URL=https://api.deepseek.com/anthropic GLM_API_KEY=$DEEPSEEK_API_KEY \
  GLM_MODEL=deepseek-v4-pro ./scripts/probe-usage.sh
```

and record below which SSE events carry usage, the cache-field names, the
non-streaming usage shape, and whether the registry's ids resolve.

## What the official pricing page already establishes (fetched 2026-10-29)

From https://api-docs.deepseek.com/quick_start/pricing:

- Current models are **deepseek-flash** (V4.1-Flash) and **deepseek-v4-pro**
  (V4-Pro); `deepseek-chat` / `deepseek-reasoner` are **not listed**.
- Legacy names are still accepted with server-side routing at the target
  model's pricing ("deepseek-v4-flash … accepted as legacy names but are
  retired; requests route to the Flash model") — but this is only documented
  for *other* legacy names, so `deepseek-chat` acceptance is unverified.
- Prices are USD per Mtok with three rates (cache-hit input, cache-miss
  input, output), off-peak half of peak; peak = Mon–Fri 01:00–04:00 and
  06:00–10:00 UTC, excluding Chinese public holidays.

## Registry consequence

The fleet registry ships `deepseek-v4-pro` and `deepseek-flash` (current
names, verified against the pricing page) rather than the retired
`deepseek-chat` / `deepseek-reasoner`. If the anthropic-compatible endpoint
rejects them (unverifiable without a key), the fix is a YAML bump plus an
execution-log ruling — routing is data, not code.
