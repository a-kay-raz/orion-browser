# OSIRIS agent skills — universal format

One canonical copy per skill, in the open Agent Skills standard
(`<name>/SKILL.md` with `name` + `description` YAML frontmatter):

| Skill | Covers |
|---|---|
| `osiris-build` | Building/installing/debugging OSIRIS on phone (Alpine) or PC |
| `webview-adblock` | WebView page scripts, adblock engine/JNI, SSL + HTTP fallback, privacy hardening |
| `kit-ui` | One UI pill UI, Kit/Island/Wallet/Peek, themes, home, motion rules |
| `osiris-extensions` | Experimental userscripts, userstyles, WebExtensions, DNR, store UI |
| `drop-webextensions` | Safe refactor removing WebExtension support while preserving userscripts/userstyles |

## Which agents read what (no action needed)

| Agent | Reads `.agents/skills/` natively? | Also synced to |
|---|---|---|
| Antigravity (App/CLI/IDE) | Yes — workspace `.agents/skills/` | — |
| Pi / Saturn | Yes — `.agents/skills/` + `~/.agents/skills/` | — |
| Claude Code | No | `.claude/skills/` |
| Codex | No (uses `.codex/skills`) | `.codex/skills/` |
| Cursor | No | `.cursor/skills/` |
| Gemini CLI | No | `.gemini/skills/` |
| Any other agent | — | Just open the `SKILL.md` file; it is plain Markdown + frontmatter. Repo-root `AGENTS.md` is also read by Codex/Cursor/Copilot-class agents automatically. |

## Editing (avoid drift)

1. Edit only `.agents/skills/<name>/SKILL.md` (canonical).
2. Run `sh tools/sync-agent-skills.sh` to refresh the per-agent copies.
3. For global (all-project) use: `sh tools/sync-agent-skills.sh --global`.

Frontmatter rules that keep every agent happy: `name` = lowercase-hyphen folder name;
`description` ≤1024 chars, third person, says when to use **and** when not to
(negative triggers stop wrong-skill activation).
