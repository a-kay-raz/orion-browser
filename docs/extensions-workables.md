# Osiris Extensions — Workables Checklist

> **Superseded:** WebExtensions (Tier 2) have been removed from `osiris-browser`. Userscripts (`.user.js`) and userstyles (`.user.css`) remain supported. This document is kept for historical context only.

Status: Extensions store is gated behind the **Not Baked** opt-in screen (`Prefs.extensionsEnabled = false` by default). Users can toggle **Enable extensions** on the same page to try the experimental 6-store UI, and turn it back off from the Help (`i`) sheet (**Hide extensions screen**).

---

## Completed Recently
- Anchored editorial provider tab bar with sliding store-accent indicator, inline tabular counts, and live status dots (`loading` / `challenge` / `error` / `ok`).
- `EXPERIMENTAL` badge in the store header + **Not Baked** opt-in screen (`DMSerifItalic.ttf`).
- Static compatibility checker (`ExtCompat.kt`) mirroring `WebExtShim.kt` (grades **Works** / **Partial** / **Won't work** for WebExtensions, userscripts, and userstyles).
- Runtime missing-API `Proxy` trap + non-content uncaught error trap (`wx.compat.missing`, `wx.compat.error`), surfaced in `ExtUi.openDetailSheet`.
- Firefox Add-ons (AMO) pre-download compatibility ranking (**Likely** -> **Partial** -> **Won't work**) using AMO v5 `current_version.file.permissions` and `size`, with `page_size=40` and 4 MB JSON fetch cap.
- Native Chrome Web Store **Cards** via SSR HTML parsing (`parseCwsHtml`) with direct CRX3 install URLs and live tab counts.
- Fixed full-screen focus-highlight wash (`defaultFocusHighlightEnabled = false`), `installBg` alpha mask, Help sheet line clipping, redundant **Close/OK** buttons on `Incompatible extension`, and readable install error sheets.

---

## 1. Real-World Extension Testing & Quick Fixes
- [ ] Install and smoke-test 4–5 real extensions on device: **Enhancer for YouTube™**, **Dark Reader**, **SponsorBlock**, **BetterTTV**, plus a popup/options MV3 extension; inspect `runtimeReport()` output in each extension's details sheet.
- [ ] Add `extension.inIncognitoContext` in `WebExtShim.kt` (flagged by live scan of *Enhancer for YouTube™*).
- [ ] Handle oversized `.xpi`/`.crx` files gracefully — *uBlock Origin* hit `MAX_SINGLE_FILE_BYTES = 8 MB` before reaching the compatibility gate; inspect `manifest.json` first or bump the cap so users see the real incompatibility reason.
- [ ] Double-check Greasy Fork 403/challenge UX on zero-result queries (currently shows the live-view verification banner).

## 2. High-Value Missing WebExtension APIs (`WebExtShim.kt` / `Extensions.kt` / `WebExtBgHost.kt`)
- [ ] **`runtime.openOptionsPage()` & `runtime.onInstalled`** — open options in `Peek` and fire `install` / `update` once on first background boot so extensions initialize default settings.
- [ ] **`scripting.executeScript` / `insertCSS` / `removeCSS`** (and MV2 `tabs.executeScript` / `insertCSS` / `removeCSS`) — currently no-op stubs; bridge to the target tab's isolated world.
- [ ] **`tabs.update` / `reload` / `remove`** + push events (`onUpdated`, `onActivated`, `onRemoved`).
- [ ] **Persistent `alarms`** backed by `Handler`/`ScheduledExecutor` inside `WebExtBgHost`.
- [ ] **Dynamic DNR** (`updateEnabledRulesets`, `updateDynamicRules`) persisted per extension in `ext_storage`.
- [ ] **`webNavigation.onHistoryStateUpdated`** hooked into the existing SPA watcher.

## 3. Store & UX Polish
- [ ] **Real extension icons** loaded from `manifest.icons` in Installed list, tab sheet, and popup bar.
- [ ] **Console/Log viewer** inside `ExtUi.openDetailSheet` (last ~30 `onConsoleMessage` lines per extension).
- [ ] **WebExtension updates** (AMO v5 `/addon/<id>/` and CWS version check) + **UserStyle `@var` customizer UI**.
- [ ] **Wire `action.setBadgeBackgroundColor`** into the tab sheet badge pill.
- [ ] **Compatibility ranking for Chrome Store / GitHub** (AMO is already ranked `Likely` -> `Partial` -> `Won't work`).

## 4. Security, Performance & Release Readiness
- [ ] **DNR indexing** for large rulesets (> 500 rules) to keep `shouldInterceptRequest` sub-millisecond.
- [ ] **Per-extension storage quota** (5 MB `local`, 100 KB `sync`) + **CSP headers** on `https://<id>.ext.osiris.invalid/`.
- [ ] **Full release build & R8 verification** (`./build.sh release` including Rust `adblock-jni`, verifying JS bridges and `WebExt*` classes survive R8) + prune merged feature branches before tagging.
- [ ] **Release signing**: verify APK is signed with the same keystore as existing installs (see `AGENTS.md`).
