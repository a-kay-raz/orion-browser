---
name: drop-webextensions
description: Upstream-only refactor record. DO NOT USE in this fork — the owner explicitly kept Chrome/Firefox WebExtension support. Use osiris-extensions instead.
---

# Drop WebExtensions — NOT for this fork

Upstream osiris-browser removed Tier 2 WebExtensions; this fork
(a-kay-raz/osiris-browser) deliberately kept them (owner decision,
2026-12-22: "Extension system rakho"). Do not execute, audit, or prepare
this removal here, and reject upstream merge hunks that delete the
WebExtension runtime, `.crx`/`.xpi` install, DNR, background host, popups,
or AMO/Chrome Web Store support. See `osiris-extensions/SKILL.md`.
