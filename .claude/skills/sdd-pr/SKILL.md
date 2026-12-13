---
name: sdd-pr
description: Load when opening or reviewing a PR — the route body, risk cores with falsifiers, tier-routed approvals (SDD standard)
---

## Terms and citation forms

- **Seat** — a role in the process, filled by an agent or a human:
  implementer, reviewer, controller, approver. Every other term is defined
  in the rule that uses it.
- **Citation forms:** `§5` is a section, `§5.3` a rule; spec decisions as
  `D7@0.2`, registry rows by pattern name. The artifacts that describe the
  work cite them.


## 6. Pull request standard — the route

The PR body's shape, exactly:

```markdown
Tier:        <tier> — <why it lands there>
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

- **6.1 — The claim is the floor.** On T2 the approver restates it in
  their own words before approving. If you cannot say what the change does,
  you have not reviewed it — you have stamped it. *Why:* the restatement is
  the cheapest test that understanding, not momentum, produced the approval.
- **6.2 — Name every unexercised falsifier.** A falsifier is the check that
  fails when a decision is wrong (§2.1); a pinned check that has never
  run (a smoke leg awaiting its first cluster run) is a claim, not a gate;
  the PR says so. *Why:* the approval must know exactly what the live gate
  still owes.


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

