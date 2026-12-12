---
name: sdd-execute
description: Load for implementer, reviewer, and controller seats during execution — gates, dispositions, hard rules (SDD standard)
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


## 5. Execution standard

- **5.1 — Every task runs the gate: brief → build → review.** The brief is
  the task text, the interfaces it touches, and its constraints lens.
  *Why:* a reviewer judges against a brief; no brief, no gate.
- **5.2 — Every finding ends disposed: fixed, or declined with a recorded
  reason.** An undispositioned finding blocks the task. *Why:* "we saw it
  and moved on" is not a state; it is a hole.
- **5.3 — Fix in rounds, not per finding.** Small findings ride the next
  round; each round is one commit, so a reviewer reads the delta, not the
  whole tree. A trivial fix — a wording slip, a one-line correction — is
  just done, by whoever is in the tree, and recorded as fixed. *Why:*
  reviewers read deltas, and a wording slip should never spawn a ceremony.
- **5.4 — Hand each reviewer a constraints lens, not the standard.** The
  lens is a generated excerpt: the decision rows in scope plus the hard
  rules matching the diff's paths. *Why:* attention spent re-reading
  out-of-scope rules is attention not spent on the diff.
- **5.5 — The whole-branch review is cross-cutting, capable, and skeptical.**
  It runs at the most capable tier available, re-runs the suite itself, and
  checks spec↔plan drift: does the shipped behavior match the spec's testing
  expectations as written, not as the plan paraphrased them? *Why:* per-task
  seats bless their tree; only a cross-cutting seat sees the forest (§10.4).
- **5.6 — The controller verifies, then dispatches.** A reviewer's finding
  is a claim like any other: verify a blocker against the tree before
  fixing; a refuted finding is recorded as refuted, never silently dropped.
  The controller runs the §8 checks too. *Why:* the registry already
  existed when a signature change broke ten call sites and was found by
  compile error, not grep.
- **5.7 — Each seat runs on the model its plan declares, and the log records
  which model produced which artifact.** A seat that cannot run on the named
  model says so at dispatch rather than substituting silently. *Why:* a
  later reader must be able to see when one family wrote and reviewed the
  same diff.


## 7. Hard rules

Each rule states its rationale. Rationale is what teaches; history is what
ages. The numbers are a cited contract — do not renumber.

- **7.1 — Comments and test intentions are self-contained.** No spec, plan,
  or decision identifiers in shipped code. *Why:* the code outlives the
  documents; a comment that points at a moving document forces the reader
  on a hunt it should not need.
- **7.2 — Intent is optional; when present it must earn its place.** A test
  whose name and assertions already say what is pinned needs no comment.
  One that pins a subtle invariant states why the values are what they are
  and what would break. A wordy intent is tightened or cut on whether it
  helps, never on a line count. *Why:* the comments most worth keeping
  explain why a wrong implementation would be expensive.
- **7.3 — Plan fixtures must run as written.** *Why:* a snippet that cannot
  execute as printed is a deferred decision wearing a costume — and
  transcribes defects into the implementation.
- **7.4 — Every task ends green.** A task that changes a signature sweeps
  every caller before it commits, or the plan sequences the sweep into the
  same task. *Why:* a branch that cannot build at every task boundary has
  no reviewable units.
- **7.5 — Enumerate ripple sites before changing a default.** Find every
  test pinning the value being changed. *Why:* unenumerated ripples surface
  as mid-execution surprises that read as implementer error but are
  authoring error.
- **7.6 — Evidence before state changes.** Events land before the swap;
  audit rides the transaction. *Why:* a failure must never leave the record
  and the state disagreeing.
- **7.7 — Fail closed at boundaries with a structured `{error, detail, hint}`
  envelope.** Golden-bytes fixtures pin the forwarded wire format
  byte-for-byte — any body transformation is a deliberate, logged code
  path (D7); no attribution footers; secrets never in files, logs, or
  transcripts. *Why:* a boundary must not improvise: a re-serialized body,
  a logged secret, or an appended footer each changes what a provider, a
  log reader, or a client sees without anyone deciding to.
- **7.8 — Decision identifiers live in meta artifacts only.** Those are the
  spec, plan, task instructions (the per-task sheet an implementer
  receives), execution log, review findings, and PR bodies; never in
  shipped code. *Why:* an ID is a pointer into a document
  that amends and moves; shipped code is the thing that stays.

