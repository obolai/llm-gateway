---
name: sdd-retro
description: Load at merge — the harvest into the standard, calibration, escape analysis (SDD standard)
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


## 10. Verification-stack integrity, retro, and versioning

- **10.1 — Calibrate against seeded defects.** Periodically plant a known
  defect in a branch and verify the stack catches it. *Why:* a gate never
  tested against real failures is a rubber stamp with a motor.
- **10.2 — Record the reviewer-independence known-unknown.** One model
  family writing, testing, and reviewing shares one set of blind spots —
  and this repository's human seat is also the author. The process accepts
  that correlation as recorded; adopt cross-family review only after a
  seeded-defect calibration demonstrates a same-family miss. *Why:* a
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
  finding's tier matters less
  than whether the seat is the cross-cutting one. *Why:* the expensive
  misses were not oversights but rationalized trade-offs, and only a seat
  reading the whole branch can tell a trade-off from a blocker.
- **10.5 — The harvest is the only way this standard grows.** At every
  merge, feed the run's lessons in: a registry row, a scanner rule, a
  template field, or a hard rule — in that order of preference. The
  document versions itself through its amendments log. *Why:* a process
  that never changes to match what it learned is not a process, just a
  habit — and a habit rots.

