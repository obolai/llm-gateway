# The Defect-Pattern Registry

```yaml
id: defect-registry
version: 0.1
growth: harvest-only      # entries arrive only through the merge-time
                          # retro harvest (sdd-standard §10.5) — never
                          # invented mid-plan or mid-review
```

Each entry: the defect pattern, and the check that catches it. This file is
the host repository's earned memory; the SDD standard carries only the rule
that governs it (§8) and stays portable.

| Pattern | Check |
|---|---|
| Fixture authoring (snippets that cannot run as written) | Fixture smoke in pre-flight: every plan snippet parses/compiles or names its pattern-pointer |
| Cross-task compile sequencing | Sequencing constraints section per task; a conflict-scan row for every shared signature |
| Ripple-site enumeration | Pre-flight grep over tests pinning any default the plan changes |
| Spec↔plan drift | Final review re-reads the spec's testing expectations against shipped tests, not the plan's paraphrase |
| Migration version ordering (`V2` sorts after `V10`) | Migrations listing test pins lexicographic discovery order from the jar classpath |
| Smoke asserts HTTP 200 but not observable end-state | `make smoke-lite` asserts real state (key usable stream + non-stream, then revoked), never bare status codes |
| Mutation and its audit row can disagree | Admin mutation tests assert the audit row inside the same transaction as the mutation |
| Two parses of one body read different occurrences of a duplicated field (auth walk vs. forward splice — authorize one model, serve another) | Boundary rejects duplicate depth-1 keys any two paths read independently; a test pins the duplicate body → 400, not first-wins |
| Plan silently inverts a spec decision and a shipped test pins the contrary behavior — the suite stays green and testifies for the drift | Plan approval walks every decision row against the plan's task text (deviation = logged ruling or spec amendment, pre-dispatch); final review treats a contrary pin as a defect even while green |
| Unit-heterogeneous magnitudes in one column (CNY + USD prices) silently corrupt downstream math | Every magnitude carries its unit in the schema; the codec rejects unitless values; aggregation is per-unit |
| Environment probe selects an instance mid-rollout (terminating pod) → false red on every deploy | Smoke selects instances by lifecycle phase (Running, not terminating) after the pod set settles — every pod Ready, none terminating. `rollout status` returns before the old containers finish terminating, so readiness alone is not settled |
| Strict end-state assertion placed where traffic sharing the environment can perturb it → chronic false reds that erode gate trust | Deterministic assertions live in the suite; the smoke version warn-and-continues and names its deterministic home |
| Stateful collaborator behind a stateless double → the invariant under test is inexpressible and review passes green | A double for a stateful collaborator (Redis, Postgres) models the state its assertions read, or the test names what it cannot observe. Scripted-reply fakes cannot express a transition like "reserve, then deny, then correct" |
| Assertion written against a CLI's interactive display format → the check can never pass | Assertions on CLI output run in the mode the pipeline uses (redis-cli captured output is non-TTY: use `--no-raw`, not the `(nil)` an interactive terminal prints) |
| A pipeline's exit status is its last command's → `cmd \| tail` reports a failure as success | Any gate running a pipeline captures the real status (`set -o pipefail`, or a variable) rather than the last command's |
| A retry loop's deterministic-failure enumeration stops at the first boundary it crossed (the codec) and misses the second (the database) — a value the store refuses retries identically forever at the queue head | For every defer/retry loop, enumerate deterministic refusals at both boundaries the data crosses — parse and store; both drop, never defer |

## Amendments

- 0.1 — seeded from sdd-standard 0.6 §8: the first four rows generic, the
  rest earned across phases 3–5 (growth history: phase-3 retro added five
  rows, phase-4 added three and strengthened one, phase-5 added one).
