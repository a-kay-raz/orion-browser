---
name: webview-adblock
description: Works on OSIRIS WebView page scripts, adblock engine, and network/security hooks — cosmetic filtering, scriptlets/resources, JNI bridge, HTTPS-first/HTTP fallback, SSL errors, Incognito isolation, and reader/paper page injection. Use when touching assets/*.js, PageScripts.kt, adblock/Adblock.kt, rust/adblock-jni/, or when a page is blank, blocked, or leaking state. Don't use for app UI (use kit-ui) or extension runtime logic (use osiris-extensions).
---

# OSIRIS WebView + Adblock

## Architecture in one breath

`BrowserActivity.kt` owns browser tabs and WebView lifecycle; `WebAppActivity.kt` hosts standalone installed Web Apps (PWAs) in their own Recents task; `WebViewSetup.kt` centralizes shared WebView settings, profile/cookie binding, document-start scriptlets, canvas background colors, redirect-safe bounded fetchers, cert-pinned SSL keys, and adaptive shortcut icons; `PageScripts.kt` injects document-start scripts; `app/src/main/assets/` holds `cosmetic.js`, `media.js`, `scroll.js`, `focus.js`, `reader.js`, `paper.js`, and `home.html`; `adblock/Adblock.kt` downloads/compiles filter lists (atomic writes) and calls `adblock-rust` (`engine-v1.dat` cache in `filesDir`) through panic/exception-hardened JNI in `rust/adblock-jni/`.

Read repo `AGENTS.md` ("Adblock resources", "Gotchas", and bottom-bar/keyboard notes) before changing behavior. If a change touches userscripts or userstyles, load `osiris-extensions` too.

## Non-negotiable rules

1. **JS bridges are random per launch.** `PageScripts` registers `__emberAb`, `__emberMedia`, `__emberScroll`, and `__emberToggleKey` under random names and deletes them from `window` before page scripts run so sites cannot detect or invoke them. Exceptions: the download bridge stays under its random name (blob-download script injects later), and `__emberHome` is fixed only on `file:///android_asset`. Inside JS assets, use the bare closure names.
2. **Main-frame requests are never blocked.** Adblock intercepts subresources only.
3. **HTTPS-first + Incognito rule:** `http://` links upgrade to `https://`. Connection/SSL errors fall back to `http://` and persist in `Prefs.isHttpOnly` **only outside Incognito**. In Incognito — or on other failures / 5 s without a commit — fallback must stay session-only. `android:usesCleartextTraffic="true"` is required or WebView refuses every `http://` page.
4. **SSL errors + mode scoping:** subresource cert errors cancel silently. Only a genuine main-frame error (`Tab.mainNavUrl` / shared `WebViewSetup.sslSameUrl()`) may replace the page: try HTTP fallback first, else show "Not safe" + island **Proceed anyway**. Approvals live in session-only, **cert-pinned & mode/Space-scoped** keys built via `WebViewSetup.sslBypassKey()` (never shared between Normal, isolated Spaces, and Incognito) and reload via `handler.proceed()`.
5. **Incognito, Spaces, multi-activity & PWA hardening:**
   - **Profiles:** Isolated Spaces use WebView `ProfileStore` profile `"space_<id>"` (creation-time only; orphan profiles cleaned by `sweepOrphanSpaceProfiles()`). Incognito uses its own profile and wipes on last-tab close. Never leak Incognito hosts, SSL bypasses, permissions, or history to disk.
   - **Process-wide IDs & scoped listeners:** Always allocate tab IDs with `TabIds.next()` (`AtomicLong`), never per-activity counters. Use `Extensions.registerTabUiHooks`/`unregisterTabUiHooks` (plus `profileNameOverride`), owner-scoped `MediaService` (`owner`/`actionCb`/`seekCb`), and `Adblock.addEngineChangedListener`/`removeEngineChangedListener` so `BrowserActivity` and `WebAppActivity` never clobber or leak each other's callbacks.
   - **Redirect-safe bounded fetchers:** Use `WebViewSetup.fetchBytesBounded()` / `fetchToStreamBounded()` for manifest, icon, PDF, and Markdown fetches — they follow redirects manually, strip `Cookie`/`Referer` on cross-origin redirects, and block `https → http` downgrades.
   - **External intents & local viewers:** Gate external app launches in `WebAppActivity` on `WebViewSetup.BLOCKED_NAV_SCHEMES`, `req.hasGesture()`, `selector = null`, stripped `FLAG_GRANT_*` flags, and a confirmation `Kit.Sheet`. Filter WebView `PermissionRequest` grants to the specific Android permissions granted. Keep `Markdown.kt` locked down with its strict `<meta http-equiv="Content-Security-Policy">` (`http:`/`https:`-only images) and keep `PdfViewer.kt` bitmaps bounded (`<= 4096` height, `<= 8_000_000` pixels).
   - **Cross-activity handoff:** Pass `"Open in OSIRIS"` `(url, spaceId)` via single-use in-memory `OsirisHandoff` tokens — never trust raw `space_id` extras on exported `BrowserActivity`.
6. **Resources do not serialize in `adblock-rust`:** `Adblock.addResources()` loads `assets/adblock-resources.json` into every engine (fresh or deserialized) before sharing. uBO's own lists are parsed with `PermissionMask` bit 1 (`trusted`) so `trusted-*` scriptlets run only from them. Regenerate via `tools/gen-resources.mjs` (acorn-parses uBO source without executing it) after uBO updates.
7. **Bump `ENGINE_FORMAT`** in `Adblock.kt` whenever `adblock-rust` serialization changes so stale `engine-v1.dat` caches rebuild instead of crashing or garbling.
8. **Conservative resource-type guessing:** WebView does not expose request resource types; `Adblock.requestType()` infers from `Accept` header and extension. Keep guesses conservative so legitimate subresources aren't blocked.

## Verification (in order)

1. `cargo test --release` in `rust/adblock-jni/` — covers scriptlets, `trusted` gating, and redirects against `adblock-resources.json`. Run for any Rust or resource change.
2. `./gradlew testDebugUnitTest` — run for Kotlin changes.
3. Rebuild and test on device (see `osiris-build` skill): a normal page, an ad-heavy page, an HTTP-only site (both Normal and Incognito), a bad-cert site (both Normal and Incognito), and Reader / Paper view if `reader.js` or `paper.js` changed.
4. Inspect page console / CSP / Trusted-Types refusals using WebView remote debugging (`chrome://inspect` on debug builds) or `logcat`. Inline scriptlet injection falls back to app-registered document-start scripts (`Prefs.cspOrigins`, `BrowserActivity.refreshScriptlets()`) — never "fix" CSP errors by weakening CSP, and never add temporary Intent-to-`evaluateJavascript` hooks.

## Common failure smells

- Blank page after a filter change → suspect a main-frame block or overly broad cosmetic rule.
- Site detects the browser/automation → a bridge leaked its real name; check `PageScripts`.
- Old behavior persists after an engine update → stale `engine-v1.dat`; bump `ENGINE_FORMAT`.
- HTTP-only or SSL approval carries over between Normal and Incognito → missing mode scoping or Incognito guard.
- Back button bounces to Home → check `Client.shouldOverrideUrlLoading` / `t.backAt` window (gesture navigation resets it; redirects after Back are not bounces).
