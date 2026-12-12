---
name: sdd-plan
description: Load before writing a plan — decision-complete tasks, pins, sequencing, and the defect-pattern checks (SDD standard)
---

## Glossary

| Term | Plain meaning | Where |
|---|---|---|
| meta artifacts | The documents that describe the work: spec, plan, task instructions, execution log, review findings, PR bodies | §7.8 |
| shipped code | Everything in the product tree a consumer runs: sources, tests, build and deploy scripts — not documentation or working state | §7.1, §7.8 |
| execution log | The working-state record of one plan's run: progress, rulings, findings, dispositions. Tool-provided; this standard norms its guarantees, never its format or location | §1, §3.4 |
| seat | A role in the process, filled by an agent or a human: implementer, reviewer, controller, approver | §3, §5.7 |
| controller | The seat running the loop: dispatches briefs, verifies findings, logs rulings | §5.6 |
| falsifier | The test, check, or gate that fails if a decision is wrong | §2.1 |
| decision identifier | The stable ID a spec's decisions table assigns to a row (`D7`), citable across meta artifacts | §2, §7.8 |
| pin | A test's intent plus the assertions that matter, written in the plan | §3.1 |
| pattern-pointer | Delegating mechanics to a repo idiom ("match X, here is the delta") — legal; deferring a decision ("add error handling") — not | §3.2 |
| the wall | A spec's out-of-scope list: what is deliberately not built | §2 |
| tier | Criticality class T0/T1/T2 routing how much review a diff owes | §4 |
| floor | The minimum tier a diff's paths force, regardless of its label | §4.1 |
| claim | The PR's one-sentence plain-words statement of what the change does | §6.1 |
| route | The PR body's reading order for a reviewer who missed the design | §6 |
| disposition | How a finding ends: fixed, or declined with a recorded reason | §5.2 |
| ruling | A logged mid-flight deviation from the plan: what changed, why, cost-if-wrong | §3.4, §5 |
| constraints lens | The excerpt handed to a reviewer: the decision rows in scope plus the hard rules matching the diff's paths | §5.4 |
| harvest | The retro step where a run's lessons become registry rows, scanner rules, template fields, or hard rules | §10.5 |
| calibration | Planting a known defect to test that the review stack catches it | §10.1 |
| escape analysis | Mapping a defect that reached main back to the gate that should have caught it | §10.3 |

**Citation forms:** `§5` is a section, `§5.3` a rule; spec decisions as
`D7@0.2`, registry rows by pattern name. Meta artifacts cite; shipped code
never carries identifiers (§7.1, §7.8).


## 3. Plan standard

The plan's front-matter, exactly:

```yaml
spec: <id>@<version>
criticality: <inherited from spec>
implementer-tier: capable | constrained | mechanical
seats:
  implementer: <model>
  per-task reviewer: <model>
  whole-branch reviewer: <model>
# Frozen at dispatch. From that moment the execution log outranks this plan.
```

- **3.1 — Plans are decision-complete, not code-complete.** Fully
  specified: interfaces, exact values (constants, SQL, wire formats,
  strings), pins, sequencing constraints, acceptance criteria. Code appears
  only where the code *is* the decision. *Why:* a postponed decision
  surfaces mid-execution, where it costs a stop instead of a thought.
- **3.2 — Pattern-pointer, never placeholder.** "Match the repository's
  idiom for X, here is the delta" delegates mechanics — valid. "Add
  appropriate error handling" defers a decision — a plan failure. The test:
  is a decision being postponed? *Why:* distinguishing these two is the
  difference between a plan and a wish.
- **3.3 — Wire-level pins are probed, not assumed.** A plan that pins
  server-side behavior sends the implementer to the real server before
  coding, and the log records the probe. *Why:* documentation and memory
  both flatten edge replies (an empty pending list answers an empty array,
  not nil; a trimmed pending entry returns null fields); the server is the
  only authority.
- **3.4 — Plans freeze at dispatch; the log outranks them after.** Every
  mid-flight deviation lands as a logged ruling: what changed, why,
  cost-if-wrong. *Why:* a deviation that dies with the working state was a
  decision made in secret.
- **3.5 — State the implementer-tier assumption.** Capable implementers
  with repository access get decision-completeness; constrained or
  mechanical implementers get fuller code. *Why:* the plan's shape is only
  right relative to who executes it.


## 8. Defect-pattern registry

Each entry: the pattern and its check. New entries arrive only through the
harvest (§10). The first four rows are generic; the rest are scars this
repository earned.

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

