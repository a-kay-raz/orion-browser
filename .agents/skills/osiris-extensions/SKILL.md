---
name: osiris-extensions
description: Works on OSIRIS's experimental extension runtime — userscripts (.user.js), userstyles (.user.css), and the 4-store browser. Use when touching app/src/main/java/app/ember/browser/ext/, ui/ExtStoreScreen.kt, ui/ExtUi.kt, or extension hooks in BrowserActivity.kt. Don't use for core adblock-rust filtering (use webview-adblock) or general app UI (use kit-ui).
---

# OSIRIS Extensions (`ext/`)

## Architecture in one breath

OSIRIS supports userscripts and userstyles under `app/src/main/java/app/ember/browser/ext/`, gated behind the **"Not Baked"** toggle in `ui/ExtStoreScreen.kt` (unified 4-store browser: Greasy Fork, UserStyles, OpenUserJS, GitHub):
- **Userscripts & Userstyles:** `.user.js` (`GM_*` APIs, `@connect` consent) and `.user.css` (Stylus & `@-moz-document` matching) via `ExtMeta.kt`, `ExtCompat.kt`, `ExtStoreParser.kt`, `Extensions.kt`, `UserCss.kt`, and `ui/ExtUi.kt`.
- **Legacy DB rows:** `Db.kt` schema is unchanged; legacy `kind=webext` rows are skipped by `supportedRows()` / `effectiveKind()` in `Extensions.kt` without auto-deletion.

## Non-negotiable rules

1. **Strict Incognito isolation:**
   - Keep `incogStorage` and `@connect` decisions strictly in-memory for Incognito so Normal and Incognito never cross-contaminate.
   - Never persist Incognito origins, permissions, or extension session data to disk.
2. **Proxy lifecycle & origin safety:**
   - Clean up stale message proxies on tab close/detach (`pruneProxiesByTab`).
   - Pass dynamic data into injected JS/HTML via `JSON.parse` / proper escaping inside a shared `try` scope — never interpolate raw strings into script or HTML templates.
   - Keep virtual-origin serving (`EXT_VIRTUAL_HOST_SUFFIX`) restricted to pinned Tier 1 `@resource` assets with origin checks.
3. **Network & install discipline:**
   - Enforce strict URL/scheme and origin checks on store installs and `GM_xmlhttpRequest` (`@connect` consent, SSRF IP pinning, bounded reads).
   - Reject `.xpi` / `.crx` / `.zip` and archive magic bytes in `ExtUi.kt` before UTF-8 parsing with a clear unsupported message.
4. **UI & theme parity:**
   - `ui/ExtStoreScreen.kt` and sheets in `ui/ExtUi.kt` must follow `kit-ui` rules (plain Views, Lucide icons, Black/White/Paper themes, no Compose/Material).

## Verification before saying "done"

1. Run `./gradlew testDebugUnitTest` — verify all JVM unit tests pass (add unit tests for new parsing/matching/origin logic).
2. Test on device across **Normal and Incognito** (see `osiris-build` skill):
   - Install/toggle a `.user.js` and `.user.css` via store and file picker; verify `@connect` prompt, `GM_xmlhttpRequest`, and Incognito reset.
   - Pick an `.xpi` / `.crx` file and verify the clear unsupported message with nothing installed.
   - Confirm the "Not Baked" gate in `ExtStoreScreen.kt` still toggles cleanly.
3. Check `logcat` for uncaught JS exceptions, WebView console errors, or proxy leaks when switching/closing tabs.

## Common failure smells

- Userscript works in Normal but leaks or breaks in Incognito → missing mode scoping on storage or `@connect`.
- Legacy `kind=webext` row causes errors or appears in UI → `reloadFromDb()` or `parseRow()` bypassed `supportedRows()` / `effectiveKind()`.
- Picked `.xpi` / `.crx` fails with a size error or parses as UTF-8 → `isUnsupportedPackageName()` check moved after reading or `looksLikeArchive()` bypassed.
