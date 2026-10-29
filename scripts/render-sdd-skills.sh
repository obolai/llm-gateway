#!/usr/bin/env bash
# Renders the SDD standard's stage projections (.claude/skills/sdd-*/SKILL.md) from
# docs/sdd-standard.md — the single source of truth. Never hand-edit a projection:
# edit the standard, re-run this, commit both.
# Guard: a clean regeneration must produce no diff (stale projections fail the check).
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
STANDARD="$REPO_ROOT/docs/sdd-standard.md"
# Overridable so the staleness guard can render to a temp dir and diff,
# instead of clobbering the tree it is checking.
SKILLS_DIR="${SDD_SKILLS_DIR:-$REPO_ROOT/.claude/skills}"

# section <heading-prefix> — prints the section body from the standard.
section() {
  awk -v want="$1" '
    $0 ~ "^## " want { found = 1; next }
    found && /^## / { exit }
    found { print }
  ' "$STANDARD"
}

# skill <dir> <name> <description> <heading-prefix>...
skill() {
  local dir="$1" name="$2" desc="$3"; shift 3
  local out="$SKILLS_DIR/$dir/SKILL.md"
  mkdir -p "$(dirname "$out")"
  {
    echo "---"
    echo "name: $name"
    echo "description: $desc"
    echo "---"
    for heading in "$@"; do
      section "$heading"
      echo
    done
  } > "$out"
}

skill sdd-spec sdd-spec \
  "Load before writing or reviewing a spec — decisions table, falsifiers, and the criticality rubric (SDD standard)" \
  "2. Spec standard" "4. Criticality tiers"

skill sdd-plan sdd-plan \
  "Load before writing a plan — decision-complete tasks, pins, sequencing, and the defect-pattern checks (SDD standard)" \
  "3. Plan standard" "8. Defect-pattern registry"

skill sdd-execute sdd-execute \
  "Load for implementer, reviewer, and controller seats during execution — gates, dispositions, hard rules (SDD standard)" \
  "5. Execution standard" "7. Hard rules"

skill sdd-pr sdd-pr \
  "Load when opening or reviewing a PR — the route body, risk cores with falsifiers, tier-routed approvals (SDD standard)" \
  "6. Pull request standard — the route" "4. Criticality tiers"

skill sdd-retro sdd-retro \
  "Load at merge — the harvest into the standard, calibration, escape analysis (SDD standard)" \
  "10. Verification-stack integrity, retro, and versioning"

echo "rendered 5 stage projections into .claude/skills/sdd-*/"
