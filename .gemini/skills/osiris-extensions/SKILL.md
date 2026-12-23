---
name: osiris-extensions
description: Works on this fork's extension runtime — Chrome MV3/MV2 and Firefox (.crx/.xpi) WebExtensions plus userscripts (.user.js) and userstyles (.user.css). Use when touching app/src/main/java/app/ember/browser/ext/, ui/ExtStoreScreen.kt, ui/ExtUi.kt, or extension hooks in BrowserActivity.kt. Don't use for core adblock-rust filtering (use webview-adblock) or general app UI (use kit-ui).
---

# OSIRIS Extensions (`ext/`) — fork state

This fork (a-kay-raz/osiris-browser) KEEPS the full WebExtension system even
though upstream removed it (owner decision, 2026-12-22). Never remove,
disable, or reject `.crx`/`.xpi` support, DNR, the background host, extension
popups, or the AMO/Chrome Web Store tabs. Upstream merges that delete these
must be rejected in favour of the fork code.

Supported: Chrome MV3 (uBO Lite, Dark Reader type), Chrome MV2, Firefox AMO
packages, userscripts, userstyles. Runtime pieces: `Extensions.kt` (RPC,
attach, DNR/webRequest evaluation, per-extension user config), `WebExtShim.kt`
(chrome.* / browser.* APIs), `WebExtPkg.kt` (manifest parse/install),
`WebExtDnr.kt`, `WebExtBgHost.kt` (hidden background WebView), `ExtMeta.kt`.

## Non-negotiable rules

1. **Extension failure never breaks browsing:** a bad row, bundle, or RPC is
   skipped/refused; the website still opens and the app never crashes.
2. **Strict Incognito isolation:** incognito storage/decisions stay in memory;
   extensions run in incognito only when the user allowed that extension.
3. **User config defaults allow:** site access defaults to all sites, no
   permission is revoked by default, and `permissions.request` may only grant
   manifest-optional permissions — never un-revoke what the user revoked.
4. **Dynamic content scripts are first-class:** extensions with no manifest
   content_scripts (uBO Lite) register via `scripting.registerContentScripts`;
   their RPC origin check and bridge listener must cover registered matches
   and host permissions, not only manifest matches.
5. **Install discipline:** zip-slip/zip-bomb caps, SSRF-pinned HTTPS fetch,
   atomic directory swap carrying `wx-state.json`, background restart and
   bundle-cache clear on update.
6. **UI & theme parity:** plain Views, existing Sheet system; Glass theme gets
   hard blur on sheets, other themes stay official/plain.

## Verification before saying "done"

1. `./gradlew testDebugUnitTest` where an SDK exists; otherwise state compile
   is unproven and the GitHub build is the check.
2. `node --check` on extracted shim JS plus a mock-bridge smoke test.
3. Phone test list: uBO Lite install/popup/dashboard/filtering, a Chrome MV3
   content-script extension, a Firefox AMO extension, store + .crx/.xpi tap
   install, site-access and permission-revoke settings.
