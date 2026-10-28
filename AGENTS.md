# LLM Proxy — Engineering Rules

Any coding agent working in this repo is bound by these rules.

## Ground rules
1. Read `docs/specs/` before changing structure. Decision IDs (D1–D13) in
   `2026-10-27-llm-proxy-design.md` are binding; changing a decision requires
   amending the spec in the same commit.
2. The request body is opaque bytes (D7): the gateway never re-serializes what
   it forwards. Any body transformation is a deliberate, logged code path.

## Module purity
3. `common/` = data contracts only (records + JSON codecs). No logic, no I/O.
4. `gateway/` and `control-plane/` = plain JDK + Jackson. No Spring, no
   frameworks. Virtual threads for concurrency.
5. The two services never call each other on the request path — the contract
   is the Postgres schema + Redis keys (D2).

## Code style
6. Immutability-first: new objects over mutation; records for data.
7. Files 200–400 lines typical, 800 hard max; functions <50 lines.
8. Northbound (client-facing) errors are always Anthropic-shaped; the
   control-plane admin API uses `{"error", "detail", "hint"}`.
9. Comments describe what the code does and why when non-obvious — never a
   task log, and self-contained without opening `docs/specs/`.

## Verification
10. TDD: failing test first; `./gradlew check` green with coverage >= 80%
    (wiring classes excluded).
11. The golden-bytes test (`GatewayGoldenBytesTest`) must stay green on every
    change — it guards prompt-cache byte-fidelity (D7).
12. `make smoke-lite` green through the kind NodePort before claiming "works".

## Security
13. Secrets via env/K8s Secret only; fail-closed on missing config (D11);
    virtual keys hashed at rest; no payload logging; admin mutations audited.

## Hygiene
14. Commits: `type: description` (feat/fix/refactor/docs/test/chore/perf/ci).

## Commands
- `make up` / `make down` — kind cluster + Postgres + Redis
- `make deploy` — image build → kind load → apply → rollout → smoke-lite
- `make test` — all module tests · `make build` — full build
- `./gradlew :gateway:test --tests "llm.gateway.body.*"` — one package
