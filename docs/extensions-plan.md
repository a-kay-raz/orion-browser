# Osiris Extensions Roadmap (`feat/extensions`)

> **Superseded:** WebExtensions (Tier 2) have been removed from `osiris-browser`. Userscripts (`.user.js`) and userstyles (`.user.css`) remain supported. This document is kept for historical context only.

Status at commit `ead062a`: **Tier 1 (`.user.js` & `.user.css` + 4-Store UI + Hardening)** is implemented, unit-tested (`36` JVM tests passing), and installed on S25.

---

## Implemented (Tier 1)

- **Storage & Registry (`Db.kt`, `Extensions.kt`)**
  - Schema v3 `extensions` + `ext_storage(ext_id, k, v)` with per-key/value/5 MB quotas, separate incognito in-memory storage, and atomic directory rotation (`stageDir` -> `dir`).
  - Virtual extension asset origin (`https://<id>.ext.osiris.invalid/*`) with path traversal blocking and `web_accessible_resources` allowlisting served before `Adblock.intercept()`.
- **Injection & RPC Bus (`ExtMeta.kt`, `Extensions.kt`)**
  - Isolated JS execution via `androidx.webkit:1.18.0` (`JavaScriptExecutionWorld` + `WebViewCompat.addJavaScriptOnEvent`) with sealed `PAGE_WORLD` fallback (`PAGE_BRIDGE`, deleted from `window`).
  - `@grant none` / omitted `@grant` userscripts run in `PAGE_WORLD` unless `@inject-into content`; UserStyles stay in isolated worlds.
  - Preloaded/cached sync `GM_getValue`/`GM_setValue`/`GM_deleteValue`/`GM_listValues` + `GM.*` async variants + `GM_addValueChangeListener` cross-tab push.
  - `GM_addStyle` (`<style>` element first with `adoptedStyleSheets` CSP fallback), `GM_registerMenuCommand`, `GM_getResourceText`/`URL`, `GM_openInTab`, `GM_setClipboard`, `GM_download`, `GM_notification`, `GM_log`.
  - SPA route detection for path-scoped `@match`/`@include` scripts and `@-moz-document` sections; debounced `document-start` storage script refreshes; non-top proxy eviction guard.
  - Hardened `GM_xmlhttpRequest` (`relative URLs`, `context`, `DOMParser` `responseType: "document"`, `req.abort()` socket cancel + callback suppression, manual redirects with cross-origin credential stripping, `PinnedIpSslFactory` public IP pinning, and one-tap `@connect` confirmation Sheet when `@connect` is omitted).
- **UserCSS (`UserCss.kt`)**
  - `@var` default substitution, `@-moz-document` extraction/unwrapping, and air-gapped offscreen WebView `@preprocessor stylus` compilation (`stylus-renderer.min.js`).
- **Extension Store (`ExtStoreScreen.kt`, `ExtStoreParser.kt`, `ExtUi.kt`)**
  - Unified 4-store view (Greasy Fork, UserStyles, OpenUserJS, GitHub) with `Cards | Web` toggle, simultaneous search, install preview Sheet, and manager UI (`orion://extensions`).
- **User Client Switcher (`UserClient.kt`, `Prefs.kt`, `BrowserActivity.kt`)**
  - Global + per-site User-Agent presets, custom UA dialog, `UserAgentMetadata` Client Hints, and desktop redirect fixes (e.g., `web.whatsapp.com`).

---

## Remaining Work

### 1. Tier 1 Verification & Polish
- [ ] Interactive on-device verification on S25:
  - SPA route changes (`/` -> `/watch` for path-scoped scripts & `@-moz-document` styles)
  - `@connect` confirmation Sheet prompt & persisted allow/deny
  - `GM_xmlhttpRequest.abort()` cancellation and Stylus air-gapped fallback
- [ ] UserStyle `@var` customizer Sheet UI (edit theme/color/select variables and re-compile locally)
- [ ] Script update checks (`@updateURL` / `@downloadURL` / `sourceUrl`)
- [ ] Fix `ExtStoreScreen` soft keyboard auto-opening on launch when the store overlay opens

### 2. Tier 2 — WebExtensions (`.crx` / `.xpi` / `.zip`, MV2 / MV3)
- [ ] **Package loader & compatibility gate**
  - Parse `manifest.json` from `.crx` / `.xpi` / `.zip`, extract icons/content scripts/locales, and reject unsupported Chrome-only APIs with clear reasons at install time.
- [ ] **Background runtime**
  - Hidden `WebView` running `background.scripts` / MV3 `service_worker` bundle inside `https://<id>.ext.osiris.invalid/`, recovering cleanly inside `onRenderProcessGone`.
- [ ] **WebExtension API shim (`chrome.*` / `browser.*`)**
  - `storage.local` & `storage.sync` (`onChanged` broadcasts via `JavaScriptReplyProxy`) backed by existing `ext_storage`.
  - `runtime.sendMessage` / `tabs.sendMessage` / `runtime.onMessage` routed over Kotlin RPC bus.
  - CORS-free `fetch()` / `XMLHttpRequest` proxy inside extension contexts enforcing `manifest.json` `host_permissions` and SSRF IP blocking.
- [ ] **Toolbar Action Popups (`Peek.kt`, `Island.kt`)**
  - Add `popupMode` to `Peek` (swipe-down and scrim tap dismiss only; disable drag-up-to-tab and sideways tuck) for `action.default_popup` opened from `Face.ACTIONS`.
- [ ] **Declarative Net Request (DNR)**
  - Translate static blocking rules into `adblock-rust` filters (preserving `ExtMeta` virtual-origin interception before `Adblock.intercept()`).
  - Evaluate `androidx.webkit` header interceptor APIs for static `modifyHeaders` rules.
- [ ] **Store UX**
  - Add Chrome Web Store (`clients2.google.com/service/update2/crx`) and Firefox AMO (`.xpi`) install helpers alongside the existing 4-store interface.

### 3. Merge Criteria to `main`
- [ ] S25 smoke test passes on Tier 1 installed scripts (`Dark-WhatsApp`, `Dark-GitHub`, `YouTube Downloader`)
- [ ] `gradle testDebugUnitTest assembleDebug` passes with 0 failures
- [ ] Merge `feat/extensions` into `main` (and build Tier 2 in a follow-up `feat/webextensions` branch)
