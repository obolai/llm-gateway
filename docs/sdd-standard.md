# The SDD Standard

```yaml
id: sdd-standard
version: 0.6
status: draft            # flips to approved at merge — the approver's
                         # merge is the stamp, as implemented-by is for specs
criticality: T2          # amending this document is permanently top-tier —
                         # it configures every gate the process has
supersedes: none
amendments:
  - >-
    0.6 — restructure for human readability and machine effectiveness
    (2026-12-12): lifecycle map added; rules given stable decimal IDs and
    one-line rationales; front-matter and PR-body shapes become literal
    template blocks; terms defined in the rule that uses them, behind a
    short shared opening for the terms every stage uses and the citation
    forms; section numbers, hard-rule numbering,
    and every normative statement from 0.5 preserved. Roles are named by
    function only — the approver, never a person. §2.1 now states the
    falsifier's runnable axis — a falsifier is a named, runnable check, and
    a spec whose falsifiers are all prose is a wish, not a spec. §2 opens
    with the spec-anchored positioning (spec as source of truth, code
    written against it and reviewed, not generated), and §2.3 adds the
    independence requirement — a falsifier must be able to fail
    independently of its author (§10.1–10.2). One citation grammar (`§5`
    is a section, `§5.3` a rule). §3.3 names the probe's sanctioned forms
    and the unprobed exit. §4.2, §10.2, and §11 are reworded
    configuration-neutral — approval is the governance event whoever the
    approver is; solo becomes the one-person case, and the standard binds
    team configurations too. §6's multi-item fields render one
    bullet per item, and it gains rule 6.3: multi-item fields are lists,
    never paragraphs. §8's table moved to a versioned registry document
    of its own (docs/defect-registry.md, rule 8.1) holding only earned
    rows — the four generic seeded rows dissolved into the rules, where
    three already lived (§7.3, §7.5, §5.5; the conflict-scan clause lands
    in §3.1); the standard is repo-portable process, and §10 follows suit:
    10.3 says mainline, 10.4 keeps the lesson and drops the phase
    narration, 10.5's preference order yields to "cheapest durable form
    a seat will load", and 8.1 recommends the registry rather than
    requiring it. Hard rules show their IDs: an older
    artifact's "hard rule 7" means §7.7. Final sweep: §2's example row
    generalized; stale spots swept (§5.6's why, §10.3's why, §9.1's
    "today"); the standard self-stamps draft until its merge, mirroring
    implemented-by for specs; §12 Adoption added as the on-ramp. Render-script wiring in this
    change: every projection opens with the shared terms and citation
    forms (§9.2), and the script renders rules-lean projections — rules
    with their one-line whys, short statements, templates, and tables; the
    long narratives stay in this source.
  - >-
    0.5 — retro harvest at the phase-5 merge (PR #12): one §8 row (retry
    starvation at the second boundary); findings-are-claims appended to the
    controller self-check; the unexercised-falsifier separation in §6; the
    probe-before-pin line in §3; phase-5 calibration append; §2 implemented
    stamping practiced (implemented-by carries the PR), landed specs stamped.
  - >-
    0.4 — retro harvest at the phase-4 merge (PR #5): three §8 rows (stateless
    double, TTY display format, pipe exit status), one check strengthening
    (rollout settle), two §10 calibration notes.
  - >-
    0.3 — workflow tailoring at the phase-4 merge (PR #5): intent comments
    become optional and lose their line count (§7.2); a fix round is a
    coherent change rather than a round per finding, and trivial findings are
    disposed inline (§5); the comment-identifier check moves from backlog to
    implemented (§9); each seat declares the model it runs on (§3, §5).
  - >-
    0.2 — retro harvest at the phase-3 merge (PR #2): five §8 registry rows
    from execution-log rulings 3, 6, 7, 11.
  - >-
    0.1 — ported from genie-agent sdd-standard v0.3 (adapted: solo-team
    provisions, llm-proxy defect-registry seeds, golden-bytes rule 7).
    Pre-phase-3 artifacts (2026-10-27 spec, 2026-10-28 plans) are
    grandfathered; this standard binds from the phase-3 spec forward.
```

This standard defines how spec-driven development runs, so that the
quality bar holds regardless of who — or what — executes it. It binds
every agent session (the pointer rides AGENTS.md, or its equivalent) and
every engineer by convention.

Two principles organize everything:

1. **Machines prove the review happened; humans judge that it is right.**
   Agent-run seats hold artifact quality so the human seat can spend
   attention on judgment — intent, tier, trade-offs, direction.
2. **The standard is tool-independent.** It defines roles and artifacts
   abstractly. Any environment that can implement them satisfies it; no
   clause may depend on a specific harness, provider, or plugin.

## The loop in six lines

1. **Spec** — write down what we decided and what would prove us wrong (§2).
2. **Plan** — turn the spec into decision-complete tasks, pinned tests,
   and an execution order. The plan freezes when work starts (§3).
3. **Execute** — run the tasks. Each task gets a brief, a build, and a
   review; findings end fixed or declined-with-reason; deviations become
   logged rulings (§5).
4. **Pull request** — the route in: claim, risk cores, what machines
   verified, what is still unproven, and a reading order (§6).
5. **Merge** — the approver accepts accountability; on T2 they restate the
   claim in their own words first (§4.2, §6.1).
6. **Harvest** — feed what the run taught back into this standard (§10).

These six lines are orientation, not normative text: they may restate
what later sections specify. Normative text appears once, in its section,
and a summary may not drift from it.

## Terms every stage uses, and how artifacts cite

- **Seat** — a role in the process, filled by an agent or a human:
  implementer, reviewer, controller, approver. Every other term is defined
  in the rule that uses it.
- **Citation forms:** `§5` is a section, `§5.3` a rule; spec decisions as
  `D7@0.2`, registry rows by pattern name. The artifacts that describe the
  work cite them.

## 1. The artifacts and what each one owes

| Artifact | Nature | Owns |
|---|---|---|
| Spec (`docs/specs/YYYY-MM-DD-<topic>.md`) | Durable, versioned | Decisions + rationale + falsifiers |
| Plan (`docs/plans/<same-date>-<topic>.md`) | Durable, frozen at dispatch | The execution argument: tasks, pins, sequencing |
| Execution log | Working state during the run | Rulings, findings, dispositions |
| Pull request body | Durable | A route, not a report: tier, claim, risk cores + falsifiers, deficits |

The execution log is working state, not merged record. At completion its
findings are carried to dispositions in the PR, its durable lessons are
harvested into this standard (§10), and the log itself is archived or
discarded. What survives a merge is what the PR carried.

- **1.1 — Link, never duplicate.** The PR body links the spec and plan it
  contains; it does not paraphrase them. *Why:* two copies of one decision
  are two chances to drift.

## 2. Spec standard

This standard is **spec-anchored**: the spec is the source of truth and
persists alongside code, but code is written and reviewed against the spec —
never generated from it. It is neither spec-first (a spec that rots after the
first draft) nor spec-as-source (code emitted, never directly edited).

The spec's front-matter (the machine layer), exactly:

```yaml
id: YYYY-MM-DD-<topic>            # immutable birth ID
status: draft | approved | implemented | superseded
version: <semver-ish>
supersedes: <id or none>
implemented-by: "<PR #>"          # stamped when status flips to implemented
criticality: T0 | T1 | T2  # + a one-line rationale
```

The skeleton, in order: Context (prose, why this exists) → **Decisions
table** → Testing expectations → Out of scope (the wall) → Amendments log.

The decisions table is the machine layer:

```markdown
| ID | Decision | Rationale | Falsifier |
|----|----------|-----------|-----------|
| D1 | Time is stored in UTC; the one sanctioned conversion is at the API boundary | local-time storage silently corrupts ordering across DST | InvoiceWindowTest pins window ordering across a DST boundary |
```

- **2.1 — Every decision carries a falsifier.** A decision without one is
  an unowned claim; do not approve the spec. A falsifier is a named,
  runnable check — the test, gate, or probe that fails when the decision is
  wrong; a spec whose falsifiers are all prose is a wish, not a spec.
  *Why:* the falsifier is what makes a decision checkable after the authors
  are gone.
- **2.2 — Amend in place; supersede by link.** Fixing a shipped decision is
  an amendment line plus a version bump. Reworking a feature is a new spec
  with `supersedes:` pointing back. Never silently rewrite a decision
  another change shipped. *Why:* readers must be able to trust that a cited
  decision still means what it meant.
- **2.3 — A falsifier must be able to fail independently of its author.**
  A check that can only pass because it shares the author's blind spot is a
  same-source error — spec, code, and test wrong together, the suite green
  throughout. §10.1–10.2 own the defense: seeded-defect calibration and
  cross-family review. *Why:* a passing test is not evidence the behavior is
  covered; a test that can fail independently is.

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
  that matter), sequencing constraints (what must compile after what,
  with a conflict-scan row for every signature shared across tasks),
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

## 4. Criticality tiers

Three dimensions classify every diff — **by what it touches, never who
wrote it**: blast radius, reversibility, contract surface.

| Tier | Means | Agent seats (always on) | Human seat |
|---|---|---|---|
| **T0** | No behavior at risk: docs, comments, test polish | One review seat over the whole diff | Sampled, not read |
| **T1** | Product code, no contract change | Per-task reviews + final whole-branch | Read the risk cores |
| **T2** | Money, auth/tenancy, schema, public contracts, security surface | Full stack + security seat when applicable + live gates | Deep read; **restated claim** required |

- **4.1 — The floor rule.** Effective tier = `max(claimed, path-triggered
  floor)`; the floor is the minimum tier the diff's paths force. Migrations,
  security boundaries, and money paths are T2 whatever the label says.
  Escalation is automatic; de-escalation requires the approver's recorded
  sign-off. Amending this standard is permanently T2.
  *Why:* the common misjudgment is not malice, just an author who did not
  realize which tree they were standing in.
- **4.2 — Approval is a human governance event.** Agent seats produce
  the review evidence; the approver accepts accountability over it — in
  the solo configuration, one person fills every human seat; on a team,
  whoever the team names, ideally not the author. On T2 the approver
  restates the PR's claim in their own words before approving (§6.1).
  *Why:* evidence is not accountability — a review stack can produce the
  first; only a human can accept the second.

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
  The controller runs the learned-check table too (§8). *Why:* a learned
  check that no seat re-runs is history, not a gate — verification is
  not delegated.
- **5.7 — Each seat runs on the model its plan declares, and the execution
  log — the working record of the run (§3.4) — records which model produced
  which artifact.** A seat that cannot run on the named
  model says so at dispatch rather than substituting silently. *Why:* a
  later reader must be able to see when one family wrote and reviewed the
  same diff.

## 6. Pull request standard — the route

The PR body's shape, exactly:

```markdown
Tier:        <tier> — <why it lands there>
Claim:       one sentence in plain words
Risk cores:  2-3 cores, one bullet each — everything else is mechanical:
               <file> — <why it is the blast radius> — <the falsifying test>
Already      one bullet per gate or seat: what ran, and what it proved;
verified:     never-yet-run falsifiers named on their own bullets
Route:       numbered list, one stop per line — where to read and what to
             look for; test intents first (they encode the design)
Decisions:   one bullet each → spec@version (link)
Deficits:    one bullet each — the finding or known-unknown, and its disposition
```

- **6.1 — The claim is the floor.** On T2 the approver restates it in
  their own words before approving. If you cannot say what the change does,
  you have not reviewed it — you have stamped it. *Why:* the restatement is
  the cheapest test that understanding, not momentum, produced the approval.
- **6.2 — Name every unexercised falsifier.** A falsifier is the check that
  fails when a decision is wrong (§2.1); a pinned check that has never
  run (a smoke leg awaiting its first cluster run) is a claim, not a gate;
  the PR says so. *Why:* the approval must know exactly what the live gate
  still owes.
- **6.3 — Multi-item fields are lists, never paragraphs.** Risk cores,
  verified gates, route stops, decisions, and deficits render one bullet
  per item; the claim stays one sentence. Prose inside a multi-item field
  is a defect in the route. *Why:* the approver scans the body against a
  clock — a paragraph hides its items the same way prose hides decisions
  a table would show.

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

- **8.1 — Learned defects land as durable checks; the registry is the
  recommended home.** Each entry: the defect pattern, and the check that
  catches it. The recommended form is a standalone versioned registry,
  growing only through the merge-time retro harvest (§10.5) — a row is
  cheaper than a rule, and rows render into the stage views. A repository
  may land lessons directly as hard rules or scanner checks instead; the
  standard requires that every lesson lands somewhere a future seat will
  load, never in working state. *Why:* the practice is the point — a
  lesson left in working state dies with the run; the registry is just
  where lessons are cheapest to land.

## 9. The scanner

- **9.1 — Triage every candidate rule: script it, then template it, prose
  only as last resort.** A script's rules cost zero agent context.
  *Why:* every rule a machine enforces is a rule no reviewer has to carry.
  Implemented: the projection-regeneration guard (`make check-sdd`)
  and the comment-identifier gate (§7.1, §7.8). Backlog, in priority
  order: front-matter completeness on spec/plan/PR; decision→task coverage;
  tier floor vs. diff paths; fixture smoke; findings-disposition
  completeness.
- **9.2 — Projections are wiring, not standard.** This document is
  projected into stage-scoped views (spec / plan / execute / pr / retro)
  by a repo-local render script; each view is what a seat loads for its
  stage, and every projection opens with the terms every stage uses, so a
  seat never meets a term it has no definition for — every other term is
  defined in the rule that uses it. Another environment renders its own or
  reads this file. Never hand-edit a projection — edit here, re-render.
  *Why:* what a seat never loads, it cannot follow.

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
- **10.3 — Run escape analysis on every defect that reaches the mainline.**
  Map it back to the gate that should have caught it; the mapping feeds
  the learned checks (§8). *Why:* a defect that reaches the mainline is the process's own test
  result; not reading it throws away the cheapest calibration there is.
- **10.4 — Weight the whole-branch seat on money paths.** Per-task seats
  judge their own tree and can rationalize a blocker as a trade-off; the
  cross-cutting seat reads the whole branch and is the one that can tell
  a trade-off from a blocker. The finding's criticality tier matters
  less than whether the seat is the cross-cutting one. *Why:* the
  expensive misses are rationalized trade-offs, not oversights — in this
  repository, every money-path blocker the per-task seats blessed was
  caught by the cross-cutting seat — and only a seat reading the whole
  branch can tell the difference.
- **10.5 — The harvest is the only way this standard grows.** At every
  merge, feed the run's lessons into the cheapest durable form a future
  seat will load: a registry row, a scanner rule, a template field, or a
  hard rule. The document versions itself through its amendments log. *Why:* a process
  that never changes to match what it learned is not a process, just a
  habit — and a habit rots.

## 11. Provisions for the human seat

- **11.1 — Deep reading is a budget, not a spray.** Blast radius first,
  teaching value second (a diff that introduces a subsystem or encodes an
  unfamiliar domain rule deserves a deep read at any tier), and the
  restated claim as the floor on every T2 approval. *Why:* attention is
  the one non-renewable resource in review; spending it uniformly
  guarantees the high-blast-radius diff gets the least of it.
- **11.2 — One-way doors get three lines and human design review, forever.**
  Decisions expensive to reverse — the data model, public contracts,
  authorization walls — record the constraint that forced the decision, the
  price accepted, and what would make it worth revisiting, and get human
  design review regardless of code quality. *Why:* a decision that is cheap
  to make and ruinous to reverse must be owned by a human — the only party
  who can be held to its price.
- **11.3 — Bus-factor is a recorded known-unknown.** Count the humans
  who can reconstruct each subsystem's intent — one everywhere in the
  solo configuration; a team may still find subsystems at one. The
  mitigation is the artifact trail — specs, plans, and PR routes written
  so a future reader (human or agent) can reconstruct intent without the
  author — and agent review seats on every diff. *Why:* intent lives in
  heads, not the tree; the artifact trail is what survives them, so the
  trail must be enough to reconstruct the decision without the author.

## 12. Adoption

- **12.1 — Adopting the standard is four steps.** (1) Place the pointer —
  a line in the file every session loads, naming this document as
  binding. (2) Serve the stages — render the stage views, or serve this
  file whole; what a seat never loads, it cannot follow (§9.2). (3) Seed
  the learned checks — start the registry with the first earned row, or
  land lessons directly as rules and scanner checks (§8.1). (4) Bind from
  your first spec forward — earlier artifacts are grandfathered, not
  rewritten. *Why:* an on-ramp is part of a portable standard; without
  one, adoption is archaeology.
