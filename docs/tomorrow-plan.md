# Osiris Browser — Tomorrow's Plan (Post-Tier 2 Merge)

> **Superseded:** WebExtensions (Tier 2) have been removed from `osiris-browser`. Userscripts (`.user.js`) and userstyles (`.user.css`) remain supported. This document is kept for historical context only.

**Baseline on `main` (`439ed51`)**:
- Tier 1 (Userscripts + UserCSS + 4-store UI + User Client Switcher) hardened & merged (`2621ba2`).
- Tier 2 (WebExtensions Phases 1–6: `.crx`/`.xpi`/`.zip` loader + compatibility gate, `chrome.*`/`browser.*` shim, lazy hidden background host + CORS-free `fetch`, `Peek` popups/options, MV3 `declarativeNetRequest` static rules, 6-store UI with AMO + Chrome Web Store) merged (`439ed51`), **45/45 unit tests passing**, debug APK verified on device with zero crashes.

---

## Priority 1 — Real-World On-Device Extension Testing (Morning)
Install and exercise 5 real extensions from AMO & Chrome Web Store on-device, capturing any `onConsoleMessage` / logcat errors to drive immediate shim fixes:
1. **Dark Reader** (AMO `.xpi`) — content scripts, `storage.sync`, background host, popup UI, dynamic CSS.
2. **SponsorBlock** (AMO `.xpi`) — YouTube SPA content scripts, CORS-free `fetch()` to `sponsor.ajay.app`, `storage.sync`, popup.
3. **Return YouTube Dislike** (AMO `.xpi`) — `fetch()` + SPA navigation.
4. **uBlock Origin Lite** or **ClearURLs** (MV3 `.xpi`/`.crx`) — `declarativeNetRequest` static rulesets + popup.
5. **Popup + Options extension** (e.g., Stylus/Bitwarden-style popup) — `tabs.query`, `runtime.openOptionsPage`, form inputs inside `Peek`.

**Deliverable**: Fix every real-world breakage found in `WebExtShim.kt`, `WebExtBgHost.kt`, `Extensions.kt`, and `WebExtDnr.kt`.

---

## Priority 2 — High-Value Missing WebExtension APIs
Add the APIs most frequently required by real MV2/MV3 extensions:
- **`chrome.runtime.onInstalled` & `chrome.runtime.openOptionsPage()`** — fire `onInstalled({ reason: "install" | "update" })` on first background start so extensions initialize default settings; wire `openOptionsPage()` to `BrowserActivity.openExtPopup()`.
- **`chrome.alarms`** (`create`, `get`, `getAll`, `clear`, `clearAll`, `onAlarm`) — lightweight `Handler`/`ScheduledExecutor` backing inside `WebExtBgHost` for periodic background sync.
- **`chrome.scripting`** (`executeScript`, `insertCSS`, `removeCSS`) — bridge from background/popup to target tab's isolated world (`evaluateJavascript` / message push).
- **`chrome.tabs` lifecycle & control** — `tabs.update`, `tabs.reload`, `tabs.remove`, and push events `tabs.onUpdated`, `tabs.onActivated`, `tabs.onRemoved`.
- **`chrome.declarativeNetRequest.updateEnabledRulesets` & `updateDynamicRules`** — persist per-extension enabled ruleset toggles and dynamic rules in `ext_storage` so privacy/adblock popups (like uBO Lite) work end-to-end.
- **`chrome.webNavigation.onHistoryStateUpdated`** — piggyback on existing SPA watcher for YouTube/SPA extensions.

---

## Priority 3 — UX & Store Polish
- **Real extension icons**: load `manifest.icons` (48/128px) from `pkg/` and show them in Installed list, tab sheet, and popup title bar.
- **Extension Console / Log viewer**: capture the last 30 `WebChromeClient.onConsoleMessage` entries per extension in `WebExtBgHost` / `openExtPopup` and expose a "Logs" button in `ExtUi.openDetailSheet` for 1-tap on-device debugging.
- **Badge background color**: wire `chrome.action.setBadgeBackgroundColor` into the tab sheet badge pill.
- **WebExtension updates**: extend "Check updates" to check AMO v5 `/api/v5/addons/addon/<id>/` (and CWS CRX version) for newer `.xpi`/`.crx` releases.
- **CWS UX**: add a direct "Install CRX" floating chip/button inside the Chrome Store tab bar when on any `/detail/.../<id>` page (in addition to the navigation prompt).

---

## Priority 4 — Security, Performance & Release Readiness
- **DNR indexing for large rulesets**: bucket `WebExtDnr` rules by `requestDomains` / `resourceTypes` if total active rules exceed 500 (e.g., uBO Lite's multi-thousand rule packs) to keep `shouldInterceptRequest` sub-millisecond.
- **Per-extension storage quota**: enforce caps in `Extensions.kt` (5 MB `local`, 100 KB `sync`) so a misbehaving extension cannot bloat SQLite.
- **Virtual-origin CSP**: attach safe `Content-Security-Policy` headers on `https://<id>.ext.osiris.invalid/` responses in `Extensions.intercept()`.
- **Release build & R8/ProGuard verification**: run full `./build.sh release` (including Rust adblock libs), verify no R8 stripping of JS bridges or `WebExt*` classes, remove untracked `AUDIT.md`, prune merged feature branches, and tag release.
- **Future (`androidx.webkit:1.19.0` stable)**: evaluate `WebViewCompat.addHeaderInterceptor` to unlock MV3 DNR `modifyHeaders` rules.
