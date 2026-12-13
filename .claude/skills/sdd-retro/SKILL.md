---
name: sdd-retro
description: Load at merge — the harvest into the standard and its registry, calibration, escape analysis (SDD standard)
---

## Terms and citation forms

- **Seat** — a role in the process, filled by an agent or a human:
  implementer, reviewer, controller, approver. Every other term is defined
  in the rule that uses it.
- **Citation forms:** `§5` is a section, `§5.3` a rule; spec decisions as
  `D7@0.2`, registry rows by pattern name. The artifacts that describe the
  work cite them.


## 10. Verification-stack integrity, retro, and versioning

- **10.1 — Calibrate against seeded defects.** Periodically plant a known
  defect in a branch and verify the stack catches it. *Why:* a gate never
  tested against real failures is a rubber stamp with a motor.
- **10.2 — Record the reviewer-independence known-unknown.** One model
  family writing, testing, and reviewing shares one set of blind spots —
  compounded when the approving human is also the author, always true
  solo; a team approver who did not author the diff breaks the human side
  of the correlation. Accept the remaining correlation as recorded; adopt
  cross-family review only after a seeded-defect calibration demonstrates
  a same-family miss. *Why:* a
  shared family of blind spots is invisible from inside it, and the
  unproven fix is not free — evidence before architecture.
- **10.3 — Run escape analysis on every defect that reaches main.** Map it
  back to the gate that should have caught it; the mapping feeds the
  registry. *Why:* a defect that reaches main is the process's own test
  result; not reading it throws away the cheapest calibration there is.
- **10.4 — Weight the whole-branch seat on money paths.** Phase 4's
  per-task seats caught a test race and a logging breach but rationalized
  the three money blockers as trade-offs; the cross-cutting seat found all
  five. Phase 5, same direction: the per-task seats blessed both blockers (a
  smoke leg grepping a sink a decision had removed; a NUL session id
  starving the ledger behind it) and the cross-cutting seat found both. The
  finding's criticality
  tier matters less than whether the seat is the cross-cutting one. *Why:* the expensive
  misses were not oversights but rationalized trade-offs, and only a seat
  reading the whole branch can tell a trade-off from a blocker.
- **10.5 — The harvest is the only way this standard grows.** At every
  merge, feed the run's lessons in: a registry row, a scanner rule, a
  template field, or a hard rule — in that order of preference. The
  document versions itself through its amendments log. *Why:* a process
  that never changes to match what it learned is not a process, just a
  habit — and a habit rots.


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
