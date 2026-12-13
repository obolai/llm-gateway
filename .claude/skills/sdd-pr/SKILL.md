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
Claim:       one sentence in plain words; if the change resists one sentence,
             split the PR, not the sentence
Risk cores:  2-3 cores; everything else is mechanical. One bullet per core,
             each in this shape:
               <file> — <why it is the blast radius> — <the falsifying test>
Already      one bullet per gate or seat, each in this shape:
verified:      <gate, suite, or seat> — <what it proved>
             never-yet-run falsifiers get their own bullets, named
Route:       a numbered list, one stop per line:
               <n>. <file or artifact> — <what to look for there>
             test intents first — they encode the design
Decisions:   one bullet each → spec@version (link)
Deficits:    one bullet per item, each in this shape:
               <declined finding or known-unknown> — <its disposition>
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
  each, in the micro-shape the template shows; the claim stays one
  sentence. Prose inside a multi-item field is a defect in the route.
  *Why:* the approver scans the body against a clock — a paragraph hides
  its items the same way prose hides decisions a table would show.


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

