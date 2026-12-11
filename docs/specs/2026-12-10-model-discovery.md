# LLM Gateway — Model Discovery Spec

```yaml
id: 2026-12-10-model-discovery
status: implemented
version: 0.1
supersedes: none
implemented-by: "#9"
criticality: T1  # de-escalated from T2 by Jay on 2026-12-10, recorded per the
                 # floor rule: the diff is an additive read-only handler over an
                 # in-memory registry — no money, no schema, no new auth
                 # mechanism — and the allowlist scoping reuses the routing
                 # predicate rather than introducing an authorization wall
parent: 2026-10-27-llm-proxy-design@D1–D13
approved-by: ""
```

## Context

Today a client can only use a model id it was told out of band. Claude Code
with a custom gateway can call `GET /v1/models` and merge the result into its
`/model` picker, but the gateway answers 404, so the picker falls back to a
built-in list reached only through the two `claude-*` aliases. Every provider
added since — DeepSeek, MiniMax — is invisible without hand-editing settings.

The endpoint also has to answer an authorization question the gateway has never
faced: the northbound surface has been one path (`POST /v1/messages`), where
authorization is "this key may use this model". A list endpoint hands a key a
view of the fleet, and the view must not exceed what the key may route to.

## Decisions

| # | Decision | Rationale | Falsifier |
|---|---|---|---|
| M1 | `GET /v1/models` returns Anthropic's list shape: `data[]` of `{id, type: "model", display_name, created_at}`, plus `first_id`, `last_id`, `has_more` | Claude Code and the Anthropic SDKs parse this shape; anything else is a client-side special case | a test asserting the exact JSON keys, and a live Claude Code picker showing the ids |
| M2 | The listing is **scoped by the key's allowlist under the routing rule**, not a second one: an id is listed when the allowlist holds `*` or holds that id's **authorized model** — which for an alias is its target's id, so `claude-opus-4-7` is listed only for a key allowed `glm-5.4`, and a key allowed only `claude-opus-4-7` may use nothing at all | A key must not learn of models it cannot use, and the list must never name an id the very next request would refuse; aliases already inherit their target's permission and cannot widen it | a key allowed `glm-5.4` sees `glm-5.4` **and** `claude-opus-4-7`; a key allowed `claude-opus-4-7` sees neither and is refused that alias |
| M3 | The listing is the **registry's ids, including aliases** — not provider ids, and not a curated subset | The ids a client can post are the ids worth listing; aliases are the compatibility surface | every id returned resolves through `RoutePlanner.resolve`; every registry id appears |
| M4 | Ordering is **sorted by id**, and the response sets `first_id`/`last_id` to the first and last entry, `has_more: false` | A stable order makes the list diffable and the pagination fields honest; the registry is a config file of ~12 rows, so paging earns nothing | a test pinning the order and the boundary fields with a known registry |
| M5 | Authentication is the same bearer virtual key; a missing or unknown key answers the same Anthropic-shaped 401 as `POST /v1/messages` | One auth answer for one credential; a second shape would be a new contract for no gain | the 401 body is byte-identical to the messages-path 401 |
| M6 | Discovery is **not metered and not enforced**: no usage event, no rate-limit slot, no budget reservation | It costs one in-process map copy against a registry already in memory; charging for it would make a read-only call fail on an exhausted budget, which is the moment a client most wants to know its options | a test asserting zero Redis calls, zero usage events, and 200 on a key whose daily cap is exhausted |
| M7 | `created_at` is the **registry file's version date**, formatted RFC 3339, identical for every row | The registry carries no per-model creation time and inventing one would be false precision | the field equals the registry version date for every entry |
| M8 | Only `GET` is served; any other method answers 405 with an Anthropic-shaped error | A list endpoint that silently accepts POST invites clients to poll it as a proxy | a test pinning 405 for POST/PUT/DELETE |

## Open question — the client's own filter

Claude Code's gateway discovery is reported to keep only ids containing `claude`
or `anthropic`, which would surface the two aliases and hide `glm-*`,
`deepseek-*` and `minimax-*`. That report is third-party and unverified against
the version in use, so this spec does **not** design around it: the endpoint
returns the honest list (M3). If the filter is real, the answer is more
`claude-*` aliases in the registry — a registry decision, not a contract change
— and it gets its own spec once observed.

## Out of scope

- Pagination (`limit`/`after_id`): the fleet is a config file; `has_more` is
  always false.
- Model metadata beyond the four fields above: context window, pricing and
  capabilities are operator data, not client contract.
- `GET /v1/models/{id}`: one row of the same data, no client needs it.

## Testing

- Exact-shape test: keys, ordering, boundary fields.
- Allowlist tests: unrestricted, single-model, empty-allowlist key.
- Auth test: 401 shape identical to the messages path.
- Isolation test: zero Redis calls, zero usage events, 200 under an exhausted cap.
- Method test: 405 for anything but GET.

## Amendments log

- 2026-12-11 — status advanced draft → implemented (implemented-by #9): shipped via PR #9 under Jay's recorded T1 de-escalation; the status field had not been advanced at the time. Decision content unchanged.
