---
name: sdd-retro
description: Load at merge — the harvest into the standard, calibration, escape analysis (SDD standard)
---

## Terms and citation forms

- **Seat** — a role in the process, filled by an agent or a human:
  implementer, reviewer, controller, approver. Every other term is defined
  in the rule that uses it.
- **Citation forms:** `§5` is a section, `§5.3` a rule; spec decisions as
  `D7@0.2`, registry rows by pattern name. Artifacts that describe the work
  cite; shipped code never carries identifiers (§7.1, §7.8).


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

