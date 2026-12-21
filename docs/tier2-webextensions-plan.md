# OSIRIS Tier 2 — WebExtensions Plan (`feat/webextensions`)

> **Superseded:** WebExtensions (Tier 2) have been removed from `osiris-browser`. Userscripts (`.user.js`) and userstyles (`.user.css`) remain supported. This document is kept for historical context only.

Baseline: `main` (`2621ba2`, Tier 1 `.user.js` / `.user.css` + 4-Store UI + hardening).

---

## 1. Key Research Findings

- **Zero SQLite schema migration needed:** `Db.kt:47-61` (`extensions` + `ext_storage`) already fits Tier 2:
  - `kind = "webext"`, `entry_path = "manifest.json"`, normalized envelope in `manifest_json`.
  - `ext_storage` keys namespaced as `local:<k>` and `sync:<k>`; `storage.session` held in-memory (`ConcurrentHashMap`).
- **`Peek` `popupMode` is already built:** `ui/Peek.kt:34, 69, 152, 195` disables drag-up-to-tab and sideways tuck when `popupMode = true`.
- **CRX3 binary layout (Chromium `crx3.proto`):**
  - `[0..3]` `"Cr24"` magic, `[4..7]` LE32 version (`3`), `[8..11]` LE32 header length `N`, `[12..12+N-1]` protobuf header, `[12+N..]` ZIP archive.
  - CRX2 fallback: `[4..7]` version `2`, `[8..11]` pubKeyLen, `[12..15]` sigLen, `[16+pubKeyLen+sigLen..]` ZIP archive.
  - `.xpi` / `.zip`: raw ZIP starting with `PK\x03\x04`.
- **`androidx.webkit` capabilities (official Dec 2026 release notes):**
  - Stable in `1.18.0`: `JavaScriptExecutionWorld`, `addJavaScriptOnEvent`, `JavaScriptReplyProxy#executeJavaScript`, `WebViewCompat#addNavigationListener` (for `tabs.onUpdated`), `Profile#addCustomHeader`.
  - Experimental in `1.19.0-alpha04` (Dec 16, 2026): `WebViewCompat#addHeaderInterceptor` / `Profile#addHeaderInterceptor` (unlocks DNR `modifyHeaders` once stable) and `Profile#configureIsolatedSites` (separate renderer process for `https://<id>.ext.osiris.invalid`).

---

## 2. Core Security Boundary

- **Virtual origin (`https://<id>.ext.osiris.invalid/*`, `Extensions.kt`):**
  - `Extensions.intercept(req, incognito, ownerExtId: String? = null)` derives `ownerExtId` strictly from the Kotlin `WebView` instance (non-null **only** on background/popup/options WebViews; always `null` on normal tab WebViews).
  - `ownerExtId == id` → serve any canonical file under `filesDir/extensions/<id>/pkg/` without `Access-Control-Allow-Origin: *`.
  - `ownerExtId == null` → enforce `web_accessible_resources` (including MV3 per-entry `matches` against `Origin`/`Referer`).
- **RPC origin allowlist (`ExtMeta.kt`):** Allow `https://<id>.ext.osiris.invalid` only for extension-owned contexts; keep strict URL/path match checks for content scripts.

---

## 3. Phased Implementation Plan

### Phase 1 — Package Loader, Unpacker & Compatibility Gate
- **Create:** `ext/WebExtPkg.kt`, `test/.../ext/WebExtPkgTest.kt`.
- **Modify:** `ext/Extensions.kt` (`LoadedExt.webExt`, `preparePackageInstall` / `commitPackageInstall`, `ownerExtId` in `intercept()`), `ui/ExtUi.kt` (`.crx`/`.xpi`/`.zip` import + package preview Sheet), `BrowserActivity.kt` (`.crx`/`.xpi` download intercept).
- **Scope:** CRX2/CRX3/ZIP stripping, zip-slip + zip-bomb safe extraction (25 MB unpacked, 1,000 files, 8 MB/file), MV2/MV3 `manifest.json` + `_locales` parsing, hard compatibility gate.

### Phase 2 — Content Scripts & `chrome.*` / `browser.*` API Shim
- **Create:** `ext/WebExtShim.kt`, `test/.../ext/WebExtShimTest.kt`.
- **Modify:** `ext/Extensions.kt` (`attach()` per-entry `content_scripts[]` with `matches`, `all_frames`, `run_at`, `css[]`, `js[]`, `ISOLATED` vs MV3 `"world": "MAIN"`; `wx.*` RPC ops), `ext/ExtMeta.kt` (`isRpcOriginPermitted`).
- **Scope:** Callback `chrome.*` + Promise `browser.*` for `storage.local/sync/session` (+ `onChanged`), `runtime.{id,getURL,getManifest,sendMessage,onMessage,connect,onConnect}`, `i18n.{getMessage,getUILanguage}`, `extension.getURL`.

### Phase 3 — Background Runtime, Message Bus & CORS-Free `fetch`/`XHR`
- **Create:** `ext/WebExtBgHost.kt`.
- **Modify:** `ext/Extensions.kt`, `BrowserActivity.kt`.
- **Scope:** Lazy-started hidden `WebView` per enabled `webext` with `background` (`_osiris_bg.html`), MV2 `scripts`/`page` + MV3 `service_worker` (`self = window`, sync `importScripts()`, ES module support), `onRenderProcessGone` backoff + 5-min idle sleep, shared `executeProxiedHttp()` enforcing `host_permissions` + SSRF IP pinning.

### Phase 4 — Toolbar Action Popups (`Peek` + `ExtUi`)
- **Modify:** `BrowserActivity.kt` (`openExtPopup()` with `Peek(..., popupMode = true)`), `ui/ExtUi.kt` (`openTabSheet()` lists active WebExtension actions), `ext/Extensions.kt` (`chrome.action` badge/title state).

### Phase 5 — Declarative Net Request (DNR) → `adblock-rust`
- **Create:** `ext/DnrCompiler.kt`, `test/.../ext/DnrCompilerTest.kt`.
- **Modify:** `adblock/Adblock.kt` (separate secondary `dnrHandle` with `trusted = false`, fast swap without touching EasyList/`engine-v4.dat`), `ext/Extensions.kt` (`dnr.txt` cache + reload hook).
- **Scope:** Static `block`, `allow`, `allowAllRequests` rules; install-time warning for `modifyHeaders`/`redirect` (upgrade to `WebViewCompat#addHeaderInterceptor` when `androidx.webkit:1.19.0` stabilizes).

### Phase 6 — Store UX (Firefox AMO + Chrome Web Store)
- **Modify:** `ext/ExtStoreParser.kt`, `ui/ExtStoreScreen.kt` (generalize 4-slot arrays to `STORES.size` = 6).
- **Scope:** AMO JSON v5 API (direct `.xpi` URLs) + CWS WebView search with `clients2.google.com/service/update2/crx` CRX3 download (plus Web-mode fallback).

---

## 4. Compatibility Gate

- **Works out of the box:** Dark Reader, SponsorBlock, Return YouTube Dislike, Unhook / Enhancer for YouTube, uBO Lite (static block/allow), simple DOM/translator/highlighter extensions.
- **Rejected cleanly at install time:** `webRequestBlocking`, `nativeMessaging`, `proxy`, `debugger`, `devtools_page`, `tabCapture`, `desktopCapture`, `cookies`, `identity`, `chrome_url_overrides`, `offscreen` (hard dependency), header/redirect-only DNR extensions.
