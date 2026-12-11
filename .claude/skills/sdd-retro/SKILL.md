---
name: sdd-retro
description: Load at merge — the harvest into the standard, calibration, escape analysis (SDD standard)
---

- **Seeded-defect calibration**: periodically plant a known defect in a branch and
  verify the review stack catches it. A gate never tested against real failures is a
  rubber stamp with a motor.
- **Reviewer independence**: one model family writing, testing, and reviewing shares
  one set of blind spots — and this repository's human seat is also the author. The
  current process accepts that correlation as a recorded known-unknown; adopt
  cross-family review only after a seeded-defect calibration demonstrates a same-family
  miss. Evidence before architecture.
- **Escape analysis**: every defect that reaches `main` maps back to the gate that
  should have caught it; the mapping feeds the registry.
- **Weight the whole-branch seat on money paths.** Phase 4's per-task seats caught a
  test race and a logging breach but rationalized the three money blockers as
  trade-offs; the cross-cutting seat found all five. Phase 5, same direction: the
  per-task seats blessed both blockers (a smoke leg grepping a sink a decision had
  removed; a NUL session id starving the ledger behind it) and the cross-cutting seat
  found both. The finding's tier matters less than whether the seat is the
  cross-cutting one.
- **The controller self-checks the registry.** The ripple-enumeration row already
  existed when a signature change broke ten call sites and was found by compile error,
  not grep. The controller runs the §8 checks too; it does not trust that the
  implementer did. And a reviewer's finding is a claim like any other: the controller
  verifies a blocker against the tree before dispatching a fix, and a refuted finding
  is recorded as refuted, not silently dropped.
- **The retro harvest**: at every merge, feed the execution log's findings into this
  standard — a registry row, a scanner rule, a template field, or a hard rule, in that
  order of preference. This document versions itself through its amendments log; the
  harvest is the only way it grows.


