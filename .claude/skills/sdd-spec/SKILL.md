---
name: sdd-spec
description: Load before writing or reviewing a spec — decisions table, falsifiers, and the criticality rubric (SDD standard)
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


## 2. Spec standard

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
| D7 | The body is opaque bytes; the one sanctioned rewrite is the `model` field | re-serialization silently kills provider prefix caching | GatewayGoldenBytesTest pins byte-fidelity of the forwarded body |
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


## 4. Criticality tiers

Three dimensions classify every diff — **by what it touches, never who
wrote it**: blast radius, reversibility, contract surface.

| Tier | Means | Agent seats (always on) | Human seat |
|---|---|---|---|
| **T0** | No behavior at risk: docs, comments, test polish | One review seat over the whole diff | Sampled, not read |
| **T1** | Product code, no contract change | Per-task reviews + final whole-branch | Read the risk cores |
| **T2** | Money, auth/tenancy, schema, public contracts, security surface | Full stack + security seat when applicable + live gates | Deep read; **restated claim** required |

- **4.1 — The floor rule.** Effective tier = `max(claimed, path-triggered
  floor)`. Migrations, security boundaries, and money paths are T2 whatever
  the label says. Escalation is automatic; de-escalation requires the
  approver's recorded sign-off. Amending this standard is permanently T2.
  *Why:* the common misjudgment is not malice, just an author who did not
  realize which tree they were standing in.
- **4.2 — Solo configuration.** One person fills every human seat. Agent
  seats produce the evidence; that person's approval is the governance
  event — accepting accountability over that evidence. The restated-claim
  floor on T2 stays exactly as written in §6.1. *Why:* evidence is not
  accountability — a review stack can produce the first; only a human can
  accept the second.

