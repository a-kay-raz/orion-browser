---
name: webview-adblock
description: Works on Orion's WebView page scripts and adblock engine — cosmetic filtering, scriptlets/resources, the JNI bridge, HTTPS-first/http fallback, and SSL errors. Use when touching assets/*.js, PageScripts.kt, adblock/Adblock.kt, rust/adblock-jni/, or when a page is blank/blocked/wrongly filtered. Don't use for general web/frontend design (use kit-ui for app UI), and don't add fixed-name JS bridges or block main-frame requests.
---

# Orion WebView + adblock

## Architecture in one breath

`BrowserActivity.kt` owns tabs/WebView; `PageScripts.kt` injects the one document-start
script (cosmetic.js + media.js + scroll.js, plus focus.js) into every frame;
`adblock/Adblock.kt` downloads/compiles filter lists and calls the Rust engine
(`engine-v1.dat` cache in filesDir) through JNI in `rust/adblock-jni/`.
Canonical detail: repo `AGENTS.md`. Read its "Adblock resources", "Gotchas", and
bottom-bar/keyboard notes before changing behaviour.

## Non-negotiable rules

1. **Bridges are random per launch.** `PageScripts` registers `__emberAb`,
   `__emberMedia`, `__emberScroll`, `__emberToggleKey` under random names and the
   script deletes them from `window` before page scripts run — sites must not detect
   or call them. Exceptions: the download bridge (random, stays; blob-download script
   is injected later) and `__emberHome` (fixed, only on `file:///android_asset`).
   Inside assets use the bare closure names.
2. **Main-frame requests are never blocked.** Adblock intercepts subresources only.
3. **HTTPS first:** http links go to https; connection/SSL errors fall back to http and
   are remembered (`Prefs.isHttpOnly`); other failures or 5 s without a commit fall back
   for the session only. `android:usesCleartextTraffic="true"` is required or WebView
   refuses every http page.
4. **SSL errors:** subresource cert errors just cancel that resource silently. Only a
   genuine main-frame error (`Tab.mainNavUrl`/`sslSameUrl`) may replace the page; then
   http fallback first, else "Not safe" page + island **Proceed anyway** (approval goes
   to session-only `sslBypassHosts`, reload via `handler.proceed()`).
5. **Resources don't serialize** in adblock-rust: `Adblock.addResources()` loads
   `assets/adblock-resources.json` into every engine (fresh or deserialized) before
   sharing. uBO's own lists are parsed with PermissionMask bit 1 (`trusted`) so
   `trusted-*` scriptlets work only from them. Regenerate with
   `tools/gen-resources.mjs` (acorn-parses uBO source, runs none of it) after uBO updates.
6. **Bump `ENGINE_FORMAT`** in `Adblock.kt` if Rust engine serialization changes —
   old caches are then rebuilt instead of crashing/garbling.
7. WebView doesn't report resource types: `Adblock.requestType()` guesses from Accept
   header/extension. Keep guesses conservative; a wrong guess blocks legitimate content.

## Verification (in order)

1. `cargo test --release` in `rust/adblock-jni/` — covers scriptlets, trusted gating,
   redirects against the asset. Run it for any Rust/resource change.
2. Rebuild APK (see osiris-build skill) and test on device: a normal page, an
   ad-heavy page, an http-only site, and a bad-cert site.
3. For JS-asset changes, check the page console/`logcat` for CSP/Trusted-Types refusals:
   inline scriptlet injection falls back to app-registered document-start scripts
   (`Prefs.cspOrigins`, `BrowserActivity.refreshScriptlets()`) — don't "fix" that by
   weakening CSP.
4. Debug trick: temporarily add an intent-extra handler calling `evaluateJavascript`
   and logging the result; remove it after use. Debug builds only.

## Common failure smells

- Blank page after a filter change → suspect main-frame block or over-broad cosmetic rule.
- Site detects the browser/automation → a bridge leaked its real name; check `PageScripts`.
- Old behaviour persisting after an engine change → stale `engine-v1.dat`; bump format.
- Back-button bouncing to Home → check `Client.shouldOverrideUrlLoading`/`t.backAt`
  window (gesture navigation resets it; redirects after Back are not bounces).
