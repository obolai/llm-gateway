# GLM Anthropic endpoint — usage dialect (spike 2026-10-28)

Status: template recorded 2026-10-28 — pending live probe

Run: `scripts/probe-usage.sh` against `$GLM_BASE_URL` default.

Every observation line below is a placeholder until the probe runs with a
real key: `GLM_API_KEY=... ./scripts/probe-usage.sh | tee /tmp/glm-probe.out`.
Fill each line from the observed output only, never from assumption.

## Fields observed in `usage` (non-streaming)
- input_tokens:            <pending live probe — run scripts/probe-usage.sh with a real key>
- output_tokens:           <pending live probe — run scripts/probe-usage.sh with a real key>
- cache_creation_input_tokens: <pending live probe — run scripts/probe-usage.sh with a real key>
- cache_read_input_tokens: <pending live probe — run scripts/probe-usage.sh with a real key>
- any non-Anthropic fields:   <pending live probe — run scripts/probe-usage.sh with a real key>

## Streaming (`message_start` / `message_delta`) usage fields
- message_start.usage: <pending live probe — run scripts/probe-usage.sh with a real key>
- message_delta.usage: <pending live probe — run scripts/probe-usage.sh with a real key>

## Turn 2 cache behavior
- Did any cache field change between turns? <pending live probe — run scripts/probe-usage.sh with a real key>
- Conclusion for the cache-hit e2e test: <pending live probe — run scripts/probe-usage.sh with a real key>

## Consequence for the metering dialect map (spec phase 6)
TODO (user, after the live probe):
- GLM mapping: <provider field -> UsageEvent field> — <pending live probe — run scripts/probe-usage.sh with a real key>
