---
name: sdd-spec
description: Load before writing or reviewing a spec — decisions table, falsifiers, and the criticality rubric (SDD standard)
---

## Terms and citation forms

- **Seat** — a role in the process, filled by an agent or a human:
  implementer, reviewer, controller, approver. Every other term is defined
  in the rule that uses it.
- **Citation forms:** `§5` is a section, `§5.3` a rule; spec decisions as
  `D7@0.2`, registry rows by pattern name. The artifacts that describe the
  work cite them.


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

