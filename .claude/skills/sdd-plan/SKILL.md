---
name: sdd-plan
description: Load before writing a plan — decision-complete tasks, pins, sequencing, and the defect-pattern checks (SDD standard)
---

## Terms and citation forms

- **Seat** — a role in the process, filled by an agent or a human:
  implementer, reviewer, controller, approver. Every other term is defined
  in the rule that uses it.
- **Citation forms:** `§5` is a section, `§5.3` a rule; spec decisions as
  `D7@0.2`, registry rows by pattern name. The artifacts that describe the
  work cite them.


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
  specified: interfaces (names, signatures), exact values (constants, SQL,
  wire formats, strings), **pins** (each test's intent plus the assertions
  that matter), sequencing constraints (what must compile after what),
  acceptance criteria. Code appears only where the code *is* the decision.
  *Why:* a postponed decision
  surfaces mid-execution, where it costs a stop instead of a thought.
- **3.2 — Pattern-pointer, never placeholder.** "Match the repository's
  idiom for X, here is the delta" delegates mechanics — valid. "Add
  appropriate error handling" defers a decision — a plan failure. The test:
  is a decision being postponed? *Why:* distinguishing these two is the
  difference between a plan and a wish.
- **3.3 — Wire-level pins are probed, not assumed.** A pin on software
  the plan does not own cites its observation: a throwaway instance the
  implementer stands up itself (a local container), or replies a real
  instance already gave. Never production or staging; never documentation
  or memory alone. When nothing can be observed, the pin is marked
  unprobed and rides the PR deficits until first live contact proves it.
  *Why:* documentation and memory flatten edge replies (an empty pending
  list answers an empty array, not nil); the running software is the
  only authority.
- **3.4 — Plans freeze at dispatch; the execution log outranks them
  after.** The execution log is the working record of the run — progress,
  rulings, findings, dispositions; tool-provided, so this standard norms
  its guarantees, never its format or location. Every mid-flight deviation
  lands as a logged ruling: what changed, why, cost-if-wrong. *Why:* a deviation that dies with the working state was a
  decision made in secret.
- **3.5 — State the implementer-tier assumption.** Capable implementers
  with repository access get decision-completeness; constrained or
  mechanical implementers get fuller code. *Why:* the plan's shape is only
  right relative to who executes it.


## 8. Defect-pattern registry

- **8.1 — The registry is a versioned document of its own.** Each entry:
  the defect pattern, and the check that catches it. Entries arrive only
  through the merge-time retro harvest (§10.5) — never invented mid-plan
  or mid-review. The host repository keeps the file and seeds its first
  rows; the standard never carries them. *Why:* the standard is process,
  portable to any repository or team; the registry is that repository's
  earned memory — mixing the two makes every adopter inherit scars it
  never earned.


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
