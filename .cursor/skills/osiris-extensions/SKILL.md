---
name: osiris-extensions
description: Works on OSIRIS's experimental extension runtime — Tier 1 userscripts (.user.js) and userstyles (.user.css), Tier 2 MV3 WebExtensions (.xpi/.crx, declarativeNetRequest, background host, shim), and the 6-store browser. Use when touching app/src/main/java/app/ember/browser/ext/, ui/ExtStoreScreen.kt, extension popups in ui/Peek.kt, or extension hooks in BrowserActivity.kt. Don't use for core adblock-rust filtering (use webview-adblock) or general app UI (use kit-ui).
---

# OSIRIS Extensions (`ext/`)

## Architecture in one breath

OSIRIS runs two extension tiers under `app/src/main/java/app/ember/browser/ext/`, gated behind the **"Not Baked"** toggle in `ui/ExtStoreScreen.kt` (unified 6-store browser with compatibility ranking):
- **Tier 1 (Userscripts & Userstyles):** `.user.js` (`GM_*` APIs, `@connect` consent) and `.user.css` (Stylus & `@-moz-document` matching) via `ExtMeta.kt`, `Extensions.kt`, `UserCss.kt`, `ExtUi.kt`.
- **Tier 2 (WebExtensions MV3):** `.xpi` / `.crx` package loader (`WebExtPkg.kt`), `declarativeNetRequest` (`WebExtDnr.kt`), background host (`WebExtBgHost.kt`), and runtime shim (`WebExtShim.kt`). Extension popups display through `ui/Peek.kt`.

## Non-negotiable rules

1. **Strict Incognito isolation:**
   - Scope `wxSessionStorage`, `@connect` decisions (in-memory only for Incognito), and `tabs.query` results so Normal and Incognito never cross-contaminate.
   - Guard Incognito popups explicitly; never persist Incognito origins, permissions, or extension session data to disk.
2. **Isolate synthetic tab IDs & proxy lifecycle:**
   - Background hosts (`BG_HOST_TAB_ID`) and extension popups must keep distinct negative/non-tab IDs that never collide with real browser tabs.
   - Clean up stale message proxies on teardown and wake the background host cleanly on incoming messages.
3. **Safe injection & archive/path hardening:**
   - Pass dynamic data into injected JS/HTML via `JSON.parse` / proper escaping inside a shared `try` scope — never interpolate raw strings into script or HTML templates.
   - Strictly sanitize relative paths when unpacking `.xpi` / `.crx` archives (block `..` traversal and absolute paths) and bound file/stream reads consistently; use size checks before `readText()` / `readBytes()` where applicable.
   - Isolate message ports per extension so one extension cannot hijack another's port.
4. **Network & DNR discipline:**
   - Never return HTTP 307 from `shouldInterceptRequest` for DNR rules; serve DNR extension-local redirects as a `WebResourceResponse` (`serveLocalDnrRedirect`) and keep main-frame redirects on the `shouldOverrideUrlLoading` path (`dnrMainFrameRedirect`) so main-frame safety is preserved and logic coordinates cleanly with `adblock-rust` (`webview-adblock` skill).
   - Enforce strict URL/scheme and origin checks on store installs, `GM_xmlhttpRequest`, and `executeWxFetch` (`@connect` consent).
5. **UI & theme parity:**
   - `ui/ExtStoreScreen.kt` and popup sheets in `ui/Peek.kt` must follow `kit-ui` rules (plain Views, Lucide icons, Black/White/Paper themes, no Compose/Material).

## Verification before saying "done"

1. Run `./gradlew testDebugUnitTest` — verify all JVM unit tests pass (add unit tests for new manifest/path/DNR/origin logic).
2. Test on device across **Normal and Incognito** (see `osiris-build` skill):
   - Tier 1: install/toggle a `.user.js` and `.user.css`, verify `@connect` prompt and Incognito reset.
   - Tier 2: install/enable a WebExtension, verify DNR blocking/rules, background messaging, and popup in `Peek.kt`.
   - Confirm the "Not Baked" gate in `ExtStoreScreen.kt` still toggles cleanly.
3. Check `logcat` for uncaught JS exceptions, WebView console errors, or proxy leaks when switching/closing tabs.

## Common failure smells

- Extension popup or background message routes to the wrong tab → colliding tab IDs or stale proxy entry.
- Userscript/WebExtension works in Normal but leaks or breaks in Incognito → missing mode scoping on `tabs.query`, `wxSessionStorage`, or `@connect`.
- Site breaks or enters a redirect loop with DNR enabled → `shouldInterceptRequest` redirect or overly broad DNR rule hitting main frame.
- Blank/unparsed `.xpi` or `.crx` → strict path sanitization rejecting a valid normalized relative path or archive size limit hit.
