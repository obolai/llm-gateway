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
- **The retro harvest**: at every merge, feed the execution log's findings into this
  standard — a registry row, a scanner rule, a template field, or a hard rule, in that
  order of preference. This document versions itself through its amendments log; the
  harvest is the only way it grows.


