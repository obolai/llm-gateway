---
name: sdd-execute
description: Load for implementer, reviewer, and controller seats during execution — gates, dispositions, hard rules (SDD standard)
---

- Per-task gates: brief (task text + interfaces + constraints lens) → implementer →
  review against the brief → fix rounds. Findings carry dispositions: **fixed, or
  declined with a recorded reason** — an undispositioned finding blocks completion.
- **A fix round is a coherent change, not a round per finding.** Findings below a size
  floor accumulate into the next round; each round commits, so a review reads the delta
  rather than the whole uncommitted tree. A trivial finding — a wording fix, a one-line
  correction — is disposed inline by whoever is in the tree and never spawns a seat or
  blocks completion. The cost this removes is real: a rule that fires often and cheaply
  was paying for a full implementer seat every time it fired.
- The **constraints lens** handed to each reviewer is a generated excerpt — the decision
  rows in scope plus the hard rules matching the diff's paths — never the whole standard.
  Progressive disclosure applies to the standard itself.
- The final whole-branch review runs at the most capable tier available, re-runs the
  suite itself, and checks **spec↔plan drift**: does the shipped behavior match the
  spec's testing expectations as written, not as the plan paraphrased them?
- Controller rulings are logged with cost-if-wrong. A ruling that dies with the working
  state was a decision made in secret.
- **Each seat runs on the model its plan declares**, and the execution log records which
  model produced which artifact. Naming the model per phase is what makes the
  reviewer-independence known-unknown (§10) checkable rather than assumed: the log shows
  when one family wrote and reviewed the same diff, and a plan can route a phase to a
  different family when it has evidence that doing so catches something.



Each rule states its rationale. Rationale is what teaches; history is what ages.

1. **Comments and test intentions are self-contained** — no spec, plan, or decision
   identifiers in shipped code. The code outlives the documents; a comment that points
   at a moving document forces the reader on a hunt it should not need.
2. **Intent is optional; when present it must earn its place.** A test whose name and
   assertions already say what is pinned needs no comment. One that pins a subtle
   invariant states why the values are what they are and what would break — in as many
   lines as that takes. A wordy intent is tightened or cut on whether it helps, never on
   a line count: the comments most worth keeping are the ones explaining why a wrong
   implementation would be expensive.
3. **Plan fixtures must run as written.** A snippet that cannot execute as printed is a
   deferred decision wearing a costume — and transcribes defects into the implementation.
4. **Every task ends green.** A task that changes a signature sweeps every caller before
   it commits, or the plan sequences the sweep into the same task. A branch that cannot
   build at every task boundary has no reviewable units.
5. **Enumerate ripple sites before changing a default** — find every test pinning the
   value being changed. Unenumerated ripples surface as mid-execution surprises that
   read as implementer error but are authoring error.
6. **Evidence before state changes** — events land before the swap; audit rides the
   transaction. A failure must never leave the record and the state disagreeing.
7. **Fail closed at boundaries** with a structured `{error, detail, hint}` envelope;
   golden-bytes fixtures pin the forwarded wire format byte-for-byte — any body
   transformation is a deliberate, logged code path (D7); no attribution footers;
   secrets never in files, logs, or transcripts.
8. **Decision identifiers live in meta artifacts only** — the spec, plan, task
   instructions, execution log, review findings, and PR bodies; never in shipped code.
   An ID is a pointer into a document that amends and moves; shipped code is the thing
   that stays.


