#!/usr/bin/env bash
# Renders the SDD standard's stage projections (.claude/skills/sdd-*/SKILL.md) from
# docs/sdd-standard.md — the single source of truth. Never hand-edit a projection:
# edit the standard, re-run this, commit both.
# Every projection opens with the terms every stage uses and the citation forms,
# then renders its sections rules-lean: rule bullets with their why lines, short
# statements, literal templates, and tables. Other terms are defined in the rule
# that uses them. The long narratives stay in the standard.
# Guard: a clean regeneration must produce no diff (stale projections fail the check).
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
STANDARD="$REPO_ROOT/docs/sdd-standard.md"
REGISTRY="$REPO_ROOT/docs/defect-registry.md"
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

# lean — keeps the machine layer of a section: rule bullets (with their
# continuation and why lines), fenced template blocks, tables, and short
# statements of three lines or fewer. Longer narrative paragraphs are dropped.
# Repeated blank lines collapse to one.
lean() {
  awk '
    function flush_prose() {
      if (pcount > 0 && pcount <= 3) {
        for (i = 1; i <= pcount; i++) print prose[i]
        lastblank = 0
      }
      pcount = 0
    }
    {
      if (infence) {
        print
        if ($0 ~ /^```/) { infence = 0; lastblank = 0 }
        else lastblank = ($0 ~ /^[[:space:]]*$/)
        next
      }
      if ($0 ~ /^```/)        { flush_prose(); infence = 1; inbullet = 0; print; lastblank = 0; next }
      if ($0 ~ /^\|/)         { flush_prose(); inbullet = 0; print; lastblank = 0; next }
      if ($0 ~ /^- \*\*[0-9]/) { flush_prose(); inbullet = 1; print; lastblank = 0; next }
      if (inbullet && $0 ~ /^[[:space:]]+[^[:space:]]/) { print; lastblank = 0; next }
      if ($0 ~ /^[[:space:]]*$/) {
        inbullet = 0
        flush_prose()
        if (!lastblank) { print; lastblank = 1 }
        next
      }
      inbullet = 0
      prose[++pcount] = $0
    }
    END { flush_prose() }
  '
}

# registry_table — the defect-pattern table from the registry document.
registry_table() {
  awk '/^\|/{print}' "$REGISTRY"
}
skill() {
  local dir="$1" name="$2" desc="$3"; shift 3
  local out="$SKILLS_DIR/$dir/SKILL.md"
  mkdir -p "$(dirname "$out")"
  {
    echo "---"
    echo "name: $name"
    echo "description: $desc"
    echo "---"
    echo
    echo "## Terms and citation forms"
    section "Terms every stage uses"
    for heading in "$@"; do
      echo
      echo "## $heading"
      section "$heading" | lean
      case "$heading" in
        8.*) echo; registry_table ;;
      esac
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
  "Load for implementer, reviewer, and controller seats during execution — gates, dispositions, hard rules, and the defect-pattern registry (SDD standard)" \
  "5. Execution standard" "7. Hard rules" "8. Defect-pattern registry"

skill sdd-pr sdd-pr \
  "Load when opening or reviewing a PR — the route body, risk cores with falsifiers, tier-routed approvals (SDD standard)" \
  "6. Pull request standard — the route" "4. Criticality tiers"

skill sdd-retro sdd-retro \
  "Load at merge — the harvest into the standard and its registry, calibration, escape analysis (SDD standard)" \
  "10. Verification-stack integrity, retro, and versioning" "8. Defect-pattern registry"

echo "rendered 5 stage projections into .claude/skills/sdd-*/"
