---
name: sdd-plan
description: Load before writing a plan — decision-complete tasks, pins, sequencing, and the defect-pattern checks (SDD standard)
---

**Front-matter:** `spec: <id>@<version>`, `criticality` inherited, `implementer-tier`
(the capability assumption the plan's shape rests on), `seats` (the model each seat runs
on — implementer, per-task reviewer, whole-branch reviewer). A seat that cannot run on
the model its plan names says so at dispatch rather than substituting silently.

**Plans are decision-complete, not code-complete.** Fully specified: interfaces (names,
signatures), exact values (constants, SQL, wire formats, strings), **pins** (each test's
intent + the assertions that matter), sequencing constraints (what must compile after
what), acceptance criteria. Code appears only where the code *is* the decision.

**Pattern-pointer ≠ placeholder.** "Match the repository's established idiom for X,
here is the delta" delegates mechanics — valid. "Add appropriate error handling" defers
a decision — a plan failure. The test: is a decision being postponed?

**Wire-level pins are probed, not assumed.** A plan that pins server-side script
behavior — Lua return shapes, wire edge replies — sends the implementer to the real
server before coding, and the execution log records the probe. Documentation and
memory both flatten edge replies (an empty pending list answers an empty array, not
nil; a trimmed pending entry returns null fields); the server is the only authority.

**The execution log outranks the plan after dispatch.** Plans freeze; every mid-flight
deviation lands as a logged ruling (what changed, why, cost-if-wrong). The plan's
front-matter says so.

Code-completeness scales inversely with implementer capability: capable implementers
with repository access need decision-completeness; constrained or mechanical implementers
need fuller code. State the assumption.



Each entry: the pattern and its check. New entries arrive only through the retro
harvest (§10). Seeding entries — the first four are generic; the next three are scars
this repository actually earned in phases 0–2:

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


