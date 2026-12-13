---
name: sdd-execute
description: Load for implementer, reviewer, and controller seats during execution — gates, dispositions, hard rules, and the defect-pattern registry (SDD standard)
---

## Terms and citation forms

- **Seat** — a role in the process, filled by an agent or a human:
  implementer, reviewer, controller, approver. Every other term is defined
  in the rule that uses it.
- **Citation forms:** `§5` is a section, `§5.3` a rule; spec decisions as
  `D7@0.2`, registry rows by pattern name. The artifacts that describe the
  work cite them.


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
- **5.6 — The controller verifies, then dispatches.** The controller is the
  seat running the loop: it dispatches briefs, verifies findings, and logs
  rulings — each deviation recorded as what changed, why, cost-if-wrong
  (§3.4). A reviewer's finding is a claim like any other: verify a blocker
  against the tree before
  fixing; a refuted finding is recorded as refuted, never silently dropped.
  The controller runs the §8 checks too. *Why:* the registry already
  existed when a signature change broke ten call sites and was found by
  compile error, not grep.
- **5.7 — Each seat runs on the model its plan declares, and the execution
  log — the working record of the run (§3.4) — records which model produced
  which artifact.** A seat that cannot run on the named
  model says so at dispatch rather than substituting silently. *Why:* a
  later reader must be able to see when one family wrote and reviewed the
  same diff.


## 7. Hard rules

Each rule states its rationale. Rationale is what teaches; history is what
ages. The numbers are a cited contract — do not renumber.

- **7.1 — Comments and test intentions are self-contained.** No spec, plan,
  or decision identifiers in shipped code — sources, tests, build and deploy
  scripts, everything a consumer of the repository runs; documentation and
  working state are not shipped code. *Why:* the code outlives the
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
  path; no attribution footers; secrets never in files, logs, or
  transcripts. *Why:* a boundary must not improvise: a re-serialized body,
  a logged secret, or an appended footer each changes what a provider, a
  log reader, or a client sees without anyone deciding to.
- **7.8 — Decision identifiers live in meta artifacts only.** A decision
  identifier is the stable ID a spec's decisions table assigns a row
  (`D<n>`). Identifiers appear in the meta artifacts — the spec, plan, task
  instructions (the per-task sheet an implementer receives), execution log,
  review findings, and PR bodies — and never in shipped code. *Why:* an ID
  is a pointer into a document that amends and moves; shipped code is the
  thing that stays.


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
