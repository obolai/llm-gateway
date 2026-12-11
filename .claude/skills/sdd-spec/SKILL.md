---
name: sdd-spec
description: Load before writing or reviewing a spec — decisions table, falsifiers, and the criticality rubric (SDD standard)
---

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


