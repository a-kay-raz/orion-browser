#!/bin/sh
# Sync Orion's canonical Agent Skills (.agents/skills/) into every other
# agent's discovery folder. Canonical source of truth: .agents/skills/
# Edit skills THERE, then run:  sh tools/sync-agent-skills.sh [--global]
# No args  -> project folders: .claude/skills .codex/skills .cursor/skills .gemini/skills
# --global -> also ~/.claude/skills ~/.codex/skills ~/.gemini/skills ~/.config/opencode/skills
set -eu
cd "$(dirname "$0")/.."
SRC=".agents/skills"
[ -d "$SRC" ] || { echo "No $SRC"; exit 1; }

sync_to() {
  dest="$1"; mkdir -p "$dest"
  for d in "$SRC"/*/; do
    name=$(basename "$d")
    mkdir -p "$dest/$name"
    cp "$d/SKILL.md" "$dest/$name/SKILL.md"
    echo "  $dest/$name/SKILL.md"
  done
}

echo "Project skills:"
sync_to ".claude/skills"
sync_to ".codex/skills"
sync_to ".cursor/skills"
sync_to ".gemini/skills"

case " $* " in
  *" --global "*)
    echo "Global skills:"
    sync_to "$HOME/.agents/skills"
    sync_to "$HOME/.claude/skills"
    sync_to "$HOME/.codex/skills"
    sync_to "$HOME/.gemini/skills"
    sync_to "$HOME/.config/opencode/skills"
    sync_to "$HOME/.pi/agent/skills"
    ;;
esac
echo "Done. Antigravity + Pi read .agents/skills/ natively; others now read their copies."
