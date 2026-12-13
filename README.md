<p align="center">
  <img src="docs/assets/logo.svg" width="104" alt="">
</p>

<h1 align="center">llm-gateway</h1>

<p align="center">
  An Anthropic-compatible gateway that puts virtual keys, model routing, failover,
  rate limits and budgets in front of several LLM providers — in plain Java.
</p>

<p align="center">
  <a href="https://github.com/obolai/llm-gateway/actions/workflows/ci.yml"><img
    src="https://github.com/obolai/llm-gateway/actions/workflows/ci.yml/badge.svg"
    alt="CI"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache--2.0-blue.svg" alt="Apache-2.0"></a>
  <img src="https://img.shields.io/badge/java-25-orange.svg" alt="Java 25">
</p>

---

Point any client that speaks the Anthropic Messages API at this gateway — Claude
Code included — and it authenticates the request against a virtual key, decides
which provider serves it, enforces that key's rate limit and budget, forwards the
body byte-for-byte, and records what the request cost.

No Spring, no framework: JDK 25, virtual threads, Jackson, Gradle. State lives in
Postgres, hot-path counters in Redis, and the two services never call each other
on the request path.

## What it does

- **Anthropic-shaped, byte-faithful.** Streaming and non-streaming Messages API;
  the request body is forwarded untouched — re-serializing silently destroys
  provider prompt-cache hits — with the `model` field as the one sanctioned
  rewrite, pinned by a golden-bytes test.
- **Virtual keys.** `sk-llm-…` keys, stored as SHA-256 hashes and shown once,
  each carrying a model allowlist, a daily budget, and a requests-per-minute
  limit. Every admin mutation writes an audit row.
- **Routing with failover.** A registry maps the model a client asks for to a
  provider, its wire model id, and a failover pair — Claude-family aliases keep
  Claude-protocol clients working unmodified. A circuit breaker opens after five
  consecutive failures and recovers through deliberately admitted probes; 429s
  park a provider in an escalating backoff instead.
- **Rate limits and budgets.** Per-key rpm, per-key daily spend, per-team
  monthly spend — enforced atomically in Redis before anything is forwarded;
  spend that cannot be checked is refused, not admitted.
- **Metering.** Every served request publishes one usage event — tokens,
  latencies, and its priced cost, or an honest null when unpriceable — into a
  ledger queryable via `GET /usage`, `llm usage`, or the admin panel.

## Architecture

```
                    ┌──────────────────────────────┐
  Anthropic client  │  gateway                     │      ┌──────────┐
  (Claude Code,     │                              │─────▶│  GLM     │
   SDKs, curl)      │  key ─▶ allowlist ─▶ route ─▶│      ├──────────┤
        │           │              │        │      │─────▶│ DeepSeek │
        │  :30080   │              ▼        ▼      │      ├──────────┤
        └──────────▶│           Redis    Postgres  │─────▶│ MiniMax  │
                    └──────────────────────────────┘      └──────────┘
                                   ▲
                    ┌──────────────┴───────────────┐
                    │  control-plane  (admin API)  │
                    │  keys · teams · audit · usage│
                    └──────────────────────────────┘
```

The gateway reads Postgres through a sixty-second cache and writes nothing to
it. Redis holds the hot-path counters and the usage stream, so an unreachable
Redis degrades rate limiting, refuses budget-checked requests, and may drop
usage events (counted, never thrown).

## Quickstart

Prerequisites: JDK 26 toolchain (targeting release 25), Docker, kind, kubectl.
Everything runs on your machine in a local kind cluster (Kubernetes-in-Docker)
— no cloud needed. Tests also need Docker, for a Testcontainers Postgres.

```bash
GLM_API_KEY=your-key make up      # kind cluster + Postgres + Redis + secrets
make deploy                       # build, load, roll out, end with a live smoke
```

Each provider key is optional — a provider without one is simply excluded from
routing, with one WARN at startup:

```bash
GLM_API_KEY=… DEEPSEEK_API_KEY=… MINIMAX_API_KEY=… make up
```

`make deploy` ends with `smoke-lite green`: it mints an ephemeral team and key,
makes real streaming and non-streaming calls, forces a GLM→DeepSeek failover
when a DeepSeek key exists, exercises rate limiting and budgets, watches the
usage ledger record the traffic, and revokes the key. The gateway answers on
NodePort 30080, the admin API on 31081.

## Point a client at it

```bash
LLM=control-plane/build/install/llm-admin/bin/llm
ADMIN_TOKEN=$(kubectl -n llm get secret llm-secrets \
  -o jsonpath='{.data.llm-admin-token}' | base64 -d)

LLM_ADMIN_TOKEN=$ADMIN_TOKEN $LLM --url http://127.0.0.1:31081 team create --name personal
LLM_ADMIN_TOKEN=$ADMIN_TOKEN $LLM --url http://127.0.0.1:31081 key create --team personal --models '*'
```

The key is printed once. Then, for Claude Code:

```json
"env": {
  "ANTHROPIC_BASE_URL": "http://127.0.0.1:30080",
  "ANTHROPIC_AUTH_TOKEN": "sk-llm-…"
}
```

Any other Anthropic client works the same way. The bootstrap runbook is in
`docs/notes/phase-2-bootstrap.md`.

## Admin panel

`http://127.0.0.1:31081/` serves a read-only usage view in the browser: paste
`LLM_ADMIN_TOKEN`, see the window-filtered totals, spend by model and by day,
and the recent ledger rows. The shell carries no data and mutates nothing;
refresh is manual.

## Limits, routing, configuration — details

Everything beyond the summary above lives in [`docs/notes/reference.md`](docs/notes/reference.md):
the full routing table and failover pairs, the Redis keys and refusal bodies
behind the three limit dimensions, every environment variable with its default,
and the metrics exposed at `GET /metrics`. Logs are one JSON object per line on
stderr, joined by `requestId`; secrets never reach a log line.

## Development

```bash
./gradlew check     # all module tests + coverage gates (>= 80%)
make smoke-lite     # end-to-end through the kind NodePort
make check-sdd      # the process projections are a clean render
```

CI runs `./gradlew build` and `make check-sdd` on every push and pull request.
Engineering rules live in `AGENTS.md`. The repo is built spec-first:
`docs/sdd-standard.md` defines the process, and `docs/specs/` holds the decision
log every behavioural change amends.

## Roadmap

- **Session affinity** — holding a session on the provider that served its
  previous turn, so a session that warmed on a failover provider keeps its
  prompt cache instead of flipping home on recovery.
- **Broader provider set** — Kimi and others, each behind the same registry,
  price book and budget path.

## License

Apache-2.0 — see [LICENSE](LICENSE).
