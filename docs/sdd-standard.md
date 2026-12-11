# The SDD Standard

```yaml
id: sdd-standard
version: 0.5
status: approved
criticality: t2          # gate configuration is permanently top-tier — amending this
                         # document requires the deepest review the process knows
supersedes: none
amendments:
  - 0.5 — retro harvest at the phase-5 merge (PR #12): one §8 row (retry
    starvation at the second boundary); findings-are-claims appended to the
    controller self-check; the unexercised-falsifier separation in §6; the
    probe-before-pin line in §3; phase-5 calibration append; §2 implemented
    stamping practiced (implemented-by carries the PR), landed specs stamped.
  - 0.4 — retro harvest at the phase-4 merge (PR #5): three §8 rows (stateless double,
    TTY display format, pipe exit status), one check strengthening (rollout settle),
    two §10 calibration notes.
  - 0.3 — workflow tailoring at the phase-4 merge (PR #5): intent comments become
    optional and lose their line count (§7.2); a fix round is a coherent change
    rather than a round per finding, and trivial findings are disposed inline (§5);
    the comment-identifier check moves from backlog to implemented (§9); each seat
    declares the model it runs on (§3, §5).
  - 0.2 — retro harvest at the phase-3 merge (PR #2): five §8 registry rows
    from execution-log rulings 3, 6, 7, 11.
  - 0.1 — ported from genie-agent sdd-standard v0.3 (adapted: solo-team
    provisions, llm-proxy defect-registry seeds, golden-bytes rule 7).
    Pre-phase-3 artifacts (2026-10-27 spec, 2026-10-28 plans) are grandfathered;
    this standard binds from the phase-3 spec forward.
```

This standard defines how spec-driven development runs in this repository, so that the
quality bar holds regardless of who — or what — executes it. It binds every agent session
(the pointer rides AGENTS.md, which every session loads) and every engineer by convention.

Two principles organize everything:

1. **Machines prove the review happened; humans judge that it is right.** Agent-run
   seats hold artifact quality so the human seat can spend attention on judgment —
   intent, tier, trade-offs, direction.
2. **The standard is tool-independent.** It defines roles and artifacts abstractly
   (implementer, reviewer, controller; spec, plan, execution log, pull request). Any
   environment that can implement these roles satisfies it; no clause may depend on a
   specific harness, provider, or plugin.

### Definitions

- **Decision identifier** — the stable ID a spec's decisions table assigns to a row
  (e.g. `D7`), citable across artifacts.
- **Meta artifacts** — the documents that describe the work: the spec, the plan, task
  instructions (the per-task sheet an implementer receives), the execution log, review
  findings, and PR bodies.
- **Shipped code** — everything in the product tree: sources, tests, build and deploy
  scripts — anything a consumer of the repository runs. Documentation and working state
  are not shipped code.
- **Execution log** — the working-state record of one plan's run: progress, rulings,
  findings, dispositions. Tool-provided; this standard norms its guarantees (rulings are
  recorded, findings carry dispositions, lessons are harvested at merge), never its
  format or location.

## 1. The artifacts and what each one owes

| Artifact | Nature | Owns |
|---|---|---|
| Spec (`docs/specs/YYYY-MM-DD-<topic>.md`) | Durable, versioned | Decisions + rationale + falsifiers |
| Plan (`docs/plans/<same-date>-<topic>.md`) | Durable, frozen at dispatch | The execution argument: tasks, pins, sequencing |
| Execution log | Working state during the run | Rulings, findings, dispositions |
| Pull request body | Durable | A route, not a report: tier, claim, risk cores + falsifiers, deficits |

The execution log is tool-provided working state — a progress tracker and decision record
while work is in flight. It is not part of the merged record: at completion its findings
are carried to dispositions in the PR, its durable lessons are harvested into this
standard (§10), and the log itself is archived or discarded. What survives a merge is
what the PR carried — the spec, the plan, the code — plus its description as the route
into them.

Spec and plan ride the PR as committed files. Never duplicate across artifacts what a
link can carry: the PR *body* links the spec and plan it contains; it does not
paraphrase them.

## 2. Spec standard

**Front-matter** (machine-checked): `id` (the date-name is the immutable birth ID),
`status` (draft → approved → implemented → superseded), `version`, `supersedes`,
`implemented-by` (the PR that shipped the spec — stamped `implemented` at merge),
`criticality` + one-line rationale.

**Skeleton:** Context (prose, why this exists) → **Decisions table** → Testing
expectations → Out of scope (the wall) → Amendments log.

**The decisions table is the machine layer:**

```markdown
| ID   | Decision | Rationale | Falsifier |
|------|----------|-----------|-----------|
| D7 | The body is opaque bytes; the one sanctioned rewrite is the `model` field | re-serialization silently kills provider prefix caching | GatewayGoldenBytesTest pins byte-fidelity of the forwarded body |
```

Every decision carries its **falsifier** — the test, check, or gate that fails if the
decision is wrong. A decision without a falsifier is an unowned claim; do not approve it.

**Amend vs. supersede.** Fixing a shipped decision = an amendment line + version bump,
in place. Reworking a feature = a new spec with `supersedes:` pointing back. Never
silently rewrite a decision another change shipped.

## 3. Plan standard

**Front-matter:** `spec: <id>@<version>`, `criticality` inherited, `implementer-tier`
(the capability assumption the plan's shape rests on), `seats` (the model each seat runs
on — implementer, per-task reviewer, whole-branch reviewer). A seat that cannot run on
the model its plan names says so at dispatch rather than substituting silently.

**Plans are decision-complete, not code-complete.** Fully specified: interfaces (names,
signatures), exact values (constants, SQL, wire formats, strings), **pins** (each test's
intent + the assertions that matter), sequencing constraints (what must compile after
what), acceptance criteria. Code appears only where the code *is* the decision.

**Pattern-pointer ≠ placeholder.** "Match the repository's established idiom for X,
here is the delta" delegates mechanics — valid. "Add appropriate error handling" defers
a decision — a plan failure. The test: is a decision being postponed?

**Wire-level pins are probed, not assumed.** A plan that pins server-side script
behavior — Lua return shapes, wire edge replies — sends the implementer to the real
server before coding, and the execution log records the probe. Documentation and
memory both flatten edge replies (an empty pending list answers an empty array, not
nil; a trimmed pending entry returns null fields); the server is the only authority.

**The execution log outranks the plan after dispatch.** Plans freeze; every mid-flight
deviation lands as a logged ruling (what changed, why, cost-if-wrong). The plan's
front-matter says so.

Code-completeness scales inversely with implementer capability: capable implementers
with repository access need decision-completeness; constrained or mechanical implementers
need fuller code. State the assumption.

## 4. Criticality tiers

Rubric — three dimensions, classified by **what the diff touches, never who wrote it**:
blast radius, reversibility, contract surface.

| Tier | Means | Agent seats (always on) | Human seat (what the tier routes) |
|---|---|---|---|
| **T0** | No behavior at risk: docs, comments, test polish | One review seat over the whole diff | Sampled, not read |
| **T1** | Product code, no contract change | Per-task reviews + final whole-branch | Read the risk cores |
| **T2** | Money, auth/tenancy, schema, public contracts, security surface | Full stack + security seat when applicable + live gates | Deep read; **restated claim** required |

**Solo configuration.** Every human seat is Jay. Review is an evidence-producing
process — agent seats perform it; approval is the governance event, and here it is
always Jay accepting accountability over the evidence. The restated-claim floor on T2
stays exactly as written: if you cannot say what the change does in your own words,
you have not reviewed it.

**The floor rule (machine-checked):** effective tier = `max(claimed, path-triggered
floor)`. A diff touching migrations, security boundaries, or money paths is T2 regardless
of its label — the most common misjudgment is not malice, just an author who did not
realize which tree they were standing in. Escalation is automatic; **de-escalation
requires Jay's recorded sign-off.** Amending this standard is permanently T2.

## 5. Execution standard

- Per-task gates: brief (task text + interfaces + constraints lens) → implementer →
  review against the brief → fix rounds. Findings carry dispositions: **fixed, or
  declined with a recorded reason** — an undispositioned finding blocks completion.
- **A fix round is a coherent change, not a round per finding.** Findings below a size
  floor accumulate into the next round; each round commits, so a review reads the delta
  rather than the whole uncommitted tree. A trivial finding — a wording fix, a one-line
  correction — is fixed inline by whoever is in the tree and recorded as fixed, so it
  never spawns its own round.
- The **constraints lens** handed to each reviewer is a generated excerpt — the decision
  rows in scope plus the hard rules matching the diff's paths — never the whole standard.
  Progressive disclosure applies to the standard itself.
- The final whole-branch review runs at the most capable tier available, re-runs the
  suite itself, and checks **spec↔plan drift**: does the shipped behavior match the
  spec's testing expectations as written, not as the plan paraphrased them?
- Controller rulings are logged with cost-if-wrong. A ruling that dies with the working
  state was a decision made in secret.
- **Each seat runs on the model its plan declares**, and the execution log records which
  model produced which artifact, so a later reader can see when one family wrote and
  reviewed the same diff.

## 6. Pull request standard — the route

```markdown
Tier:        T2 — money + tenancy; deep read owed
Claim:       one sentence in plain words
Risk cores:  file → why it is the blast radius → the falsifying test (2-3 entries;
             everything else is mechanical)
Already      which review seats ran, at what discipline, with what suite evidence —
verified:     machines verified behavior; the approver judges and spot-checks.
             Executed gates and never-yet-run falsifiers are named separately.
Route:       a timed reading order for a reviewer who did not attend the design
             (test intents first — they encode the design)
Decisions:   one line each → spec@version (link)
Deficits:    declined findings + known-unknowns, volunteered with their dispositions
```

The **claim**, restated in the approver's own words on T2, is the floor of understanding:
if you cannot say what the change does, you have not reviewed it — you have stamped it.

An **unexercised falsifier is a claim, not a gate**: the PR names any pinned check that
has never executed (a smoke leg awaiting its first cluster run), so the approval knows
exactly what the live gate must still prove.

## 7. Hard rules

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

## 8. Defect-pattern registry

Each entry: the pattern and its check. New entries arrive only through the retro
harvest (§10). Seeding entries — the first four are generic; the next three are scars
this repository actually earned in phases 0–2:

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

## 9. The scanner

Rules live in code wherever mechanically possible — a script's rules cost zero agent
context. Triage for every candidate rule: **script it, then template it, prose only as
last resort.** Implemented today: the projection-regeneration guard (`make check-sdd` —
the generated stage views must be byte-identical to a fresh render, or the projection is
stale); the comment-identifier gate (no spec, plan or decision identifier in shipped or
test sources — rules 1 and 8, which have no judgment in them). Rule backlog, in priority
order: front-matter completeness on spec/plan/PR; decision→task coverage (every table
row lands in a task); tier floor vs. diff paths; fixture smoke; findings-disposition
completeness on the execution log.

This document is projected into stage-scoped views (spec / plan / execute / pr /
retro) by a repo-local render script; each view is what a seat loads for its stage.
The projections are wiring, not standard: another environment renders its own or reads
this file. Never hand-edit a projection — edit here, re-render.

## 10. Verification-stack integrity, retro, and versioning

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

## 11. Solo provisions

- **Deep reading is a budget, not a spray**: blast radius first, teaching value second
  (a diff that introduces a subsystem or encodes an unfamiliar domain rule deserves a
  deep read at any tier), and the restated claim as the floor on every T2 approval.
- **The one-way-door ledger**: decisions that are expensive to reverse (the data model,
  public contracts, authorization walls) get three lines — the constraint that forced
  the decision, the price accepted, what would make it worth revisiting — and human
  design review regardless of code quality, forever.
- **Bus-factor is a recorded known-unknown**: every subsystem has exactly one human
  reader. The mitigation is this standard's artifact trail — specs, plans, and PR
  routes are written so a future reader (human or agent) can reconstruct intent without
  the author — and agent review seats on every diff.
