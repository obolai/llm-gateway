---
name: sdd-pr
description: Load when opening or reviewing a PR — the route body, risk cores with falsifiers, tier-routed approvals (SDD standard)
---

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


