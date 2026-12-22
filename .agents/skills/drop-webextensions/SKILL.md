---
name: drop-webextensions
description: Safely removes Firefox/Chrome WebExtension (Tier 2 MV3, .xpi/.crx, DNR, background host, extension popups, AMO and Chrome Web Store tabs) support from osiris-browser while preserving Tier 1 userscripts (.user.js), userstyles (.user.css), and all core browser features. Use when executing or auditing the WebExtension removal refactor in osiris-browser. Don't use for adding extension features, modifying adblock-rust, or general UI work.
---

# Drop WebExtensions (Keep Userscripts & Userstyles)

Remove Tier 2 WebExtension support (`.xpi` / `.crx`, MV3 shim, `declarativeNetRequest`, background WebView host, WebExt popups, AMO/Firefox and Chrome Web Store) from `osiris-browser` while keeping Tier 1 (`.user.js` userscripts and `.user.css` userstyles) and all core browser features intact.

Use alongside `osiris-build`, `kit-ui`, and `webview-adblock` skills.

`$PKG` = `app/src/main/java/app/ember/browser`. Line numbers are hints from the repo at the time of writing; always re-verify with `rg`.

## Hard Invariants (Never Violate)

1. **Preserve Tier 1 completely:** `.user.js` userscripts (`GM_*`, `@connect` consent, Incognito reset), `.user.css` userstyles (Stylus & `@-moz-document`), and retained stores (**Greasy Fork**, **UserStyles**, **OpenUserJS**, **GitHub** userscript search) must keep working.
2. **Protect required Tier 1 assets:** Keep `app/src/main/assets/ext/stylus-renderer.min.js` (`UserCss.kt` requires it).
3. **Preserve core browser subsystems:** Do not touch `rust/adblock-jni/`, `adblock/`, `Wallet.kt`, `Island.kt`, `ui/Kit.kt`, themes, Incognito isolation, or `ui/Peek.kt`. (`Peek`'s `popupMode` parameter becomes unused once the extension popup is gone; leave it, since a dead parameter is harmless and editing `Peek` is out of scope.)
4. **Do NOT globally strip "Chrome" or "Firefox" strings:** `UserClient.kt` (UA presets), the UA strings in `ExtStoreScreen.kt` (~1692), `WebChromeClient` imports, and Chrome/Firefox bookmark import/export legitimately reference them.
5. **Never crash or auto-delete user data on upgrade:** `data/Db.kt` owns `extensions` and `ext_storage`. Keep the schema and Tier 1 storage unchanged. Legacy `kind=webext` rows are **skipped before `parseRow`**, never thrown on, never auto-deleted (Phase 2, Step 1).
6. **Never delete a shared helper or shared test file:** Trim `ExtCompat.kt`, `ExtStoreParser.kt`, `ExtMeta.kt`, `Extensions.kt` and their tests rather than deleting them.
7. **Protect the working tree:** Work on a new branch (`git switch -c drop-webextensions` if it does not exist; if it already exists, switch to it and verify its base — never reset or force it). Never run `git add -A`, `git reset --hard`, or `git clean`. Leave unrelated untracked files untouched. Commit with explicit paths.
8. **Compile gates at green boundaries only.** There are exactly three: after Phase 2 Step 1, after Phase 2 Step 2, and at the end of the Phase 3 runtime cut. Run the Gradle compile gates from the `osiris-build` environment: `./gradlew compileDebugKotlin compileDebugUnitTestKotlin` on PC/CI, or inside Alpine with `android-env.sh` on the phone. Run them at each gate (main **and** test sources). Do not insert gates inside the Phase 3 cut: its parts reference each other (`LoadedExt.webExt`, `BG_HOST_TAB_ID`, `openExtPopup`, `WebExt*.kt`), so partial states cannot compile. Inside the cut, use the compiler error list and `rg` as the worklist.

## Deletion Order Rule

`WebExtPkg.kt` is **not** Tier 2-only in practice. Kept code depends on it:

| Symbol in `WebExtPkg` | Used by (kept files) | Goes away when |
|---|---|---|
| `MiniJson` | `ExtStoreParser.parseAmoJson` (~68) | `parseAmoJson` removed (Step 2) |
| `UNSUPPORTED_PERMS`, `PARTIAL_PERMS` | `ExtStoreParser.classifyAmoFile` (~106–109) | AMO parsing removed (Step 2) |
| `MAX_ARCHIVE_BYTES` | `Extensions.kt` (~343), `ExtUi.kt` (~489) | package paths removed (Steps 2–3) |
| `isPackageName` | `BrowserActivity` (~1000), `ExtUi` (~339), `ExtStoreScreen` (~951, 996, 1634), `ExtStoreParserTest` (~92) | all call sites removed (Steps 2–3) |
| `Manifest`, `ParseResult`, `fromManifestJson` | `Extensions.kt`, `ExtUi`, `ExtCompat.checkPackage`, `ExtCompatTest` | runtime cut (Step 3) |

`MiniJson` is also used by `WebExtDnr.kt` (also deleted), so it has no remaining users after Step 2. The four `WebExt*.kt` files are deleted **inside the Phase 3 cut**, and the compiler plus `rg "WebExtPkg|WebExtDnr|WebExtBgHost|WebExtShim" app/` must show no references from kept code before the cut is declared done.

## Phase 1: Live Discovery & Impact Map (Read-Only First)

1. `git status`; then create or switch to `drop-webextensions` without resetting it (`git switch -c drop-webextensions` only if it does not exist).
2. Inspect `$PKG/ext/`, `app/src/test/`, `app/src/main/assets/ext/`.
3. Search with `rg` / `git grep`:
   - `WebExt`, `webext`, `"wx\.`, `\.webExt`
   - `Dnr`, `dnr`, `interceptDnr`, `dnrMainFrameRedirect`, `serveLocalDnrRedirect`
   - `BG_HOST_TAB_ID`, `BgHost`, `WebExtShim`, `buildWebExtContentBundle`, `nextPopupTabId`, `openExtPopup`, `onOpenPopup`
   - `.xpi`, `.crx`, `application/x-xpinstall`, `application/x-chrome-extension`, `addons.mozilla.org`, `chromewebstore`, `StoreKey.AMO`, `StoreKey.CWS`
   - (`wxSession` / `executeWxFetch` had no hits at the time of writing.)
4. Buckets:
   - **DELETE (inside the Phase 3 cut):** `ext/WebExtPkg.kt`, `ext/WebExtDnr.kt`, `ext/WebExtBgHost.kt`, `ext/WebExtShim.kt`; tests `WebExtPkgTest.kt`, `WebExtDnrTest.kt`, `WebExtShimTest.kt`.
   - **TRIM:** `BrowserActivity.kt`, `ext/Extensions.kt`, `ext/ExtMeta.kt`, `ext/ExtCompat.kt`, `ext/ExtStoreParser.kt` (including the `StoreKey` enum), `ui/ExtUi.kt`, `ui/ExtStoreScreen.kt`, `ui/Changelog.kt` (add an entry only), and shared tests `ExtCompatTest.kt`, `ExtMetaTest.kt`, `ExtStoreParserTest.kt`.
   - **KEEP UNTOUCHED:** `ext/UserCss.kt`, `assets/ext/stylus-renderer.min.js`, `PageScripts.kt`, `Downloads.kt`, `AndroidManifest.xml`, `adblock/`, `rust/adblock-jni/`, `UserClient.kt`, `ui/Peek.kt`, `ui/Island.kt`, `ui/Wallet.kt`, `ui/Kit.kt`, `data/Prefs.kt`, `data/Db.kt`, core JS assets.
   - **`Prefs.kt`:** no WebExt-only prefs exist. Keep `extensionsEnabled`, `extConnectDecision`, `setExtConnectDecision`, `clearExtConnectDecisions` (Tier 1).
5. `build.gradle.kts`: no Tier 2-only dependency existed at the time of writing; confirm and change nothing unless `rg` proves otherwise.

## Phase 2: Green-Build Steps (each ends compiling)

### Step 1: Legacy-row guard + authoritative row kind (do this first)

In `ext/Extensions.kt`. `ExtRow` is a **top-level** class in `app.ember.browser.data` (not `Db.ExtRow`).

```kotlin
import app.ember.browser.data.ExtRow

/** Only these kinds are supported; anything else (legacy "webext") is ignored, never deleted. */
internal fun isSupportedKind(kind: String): Boolean = kind == "userscript" || kind == "userstyle"

/** The DB row kind is authoritative; never let manifest_json overturn it. */
internal fun effectiveKind(row: ExtRow): String = row.kind

internal fun supportedRows(rows: List<ExtRow>): List<ExtRow> = rows.filter { isSupportedKind(effectiveKind(it)) }
```

- In `reloadFromDb()` replace `val rows = Db.extensions()` with `val rows = supportedRows(Db.extensions())`.
- **Make the row's kind authoritative through `effectiveKind(row)`.** `parseRow` currently does `val kind = m.optString("kind", r.kind)` (~1855), so a row marked `userscript` whose `manifest_json` says `webext` could still be misparsed. Change it to `val kind = effectiveKind(r)`. This is safe for Tier 1: install code writes the same `m.kind` into both the row (~472) and the manifest (~452).
- Do not call `Db.deleteExtension`; do not alter the schema.
- Add the legacy-row / `effectiveKind` unit test now before Compile Gate #1 (the exact assertions are listed in Phase 4, Step 2), including the `userscript` row whose `manifestJson` contains `"kind":"webext"`. Do not defer or write this test twice.
- Accepted consequence: skipped rows are invisible in the UI, so they cannot be uninstalled, and their files under `filesDir/extensions/<id>/` and `ext_storage` rows remain as inert orphans. Do not auto-delete; report it and mention it in the changelog.

**Compile gate #1.**

### Step 2: Store, parser and picker side (Extensions.kt left intact)

All of these must change together because `StoreKey` ripples through them. `Extensions.kt` and `BrowserActivity.kt` are not touched in this step, so everything still compiles against their existing (now partly unused) APIs.

- **`ext/ExtStoreParser.kt`:**
  - Remove `StoreKey.AMO` and `StoreKey.CWS` from the **enum declaration** (~14–15) and their entries in the allowed-hosts map (~234–235) and the `when` at ~315–316 (`extractorJs`).
  - Remove `parseAmoJson` (~68), `classifyAmoFile`, `pickLocalized` (if AMO-only), `extractCwsId`, `cwsCrxDownloadUrl`, `parseCwsHtml`, and the AMO/CWS branches of `isAllowedStoreUrl` and `parseExtractedJson`.
  - Remove the now-unused `compatHint` and `compatRank` fields from `StoreItem` (they exist only for AMO ranking).
  - Keep `parseGitHubJson`, `parseUserStylesHtml`, `pickGitHubScriptDownloadUrl`, `isValidGitHubRepo`, `formatInstallMeta`, `roundRobinMerge`, `formatCount`.
- **`ui/ExtStoreScreen.kt`:**
  - Remove the AMO fetch (~671–690), the CWS fetch (~693–710), the CWS install dialog (~959–968), and every `when` branch over the removed keys (~1653, 1670–1671, 1781–1782).
  - Remove compatibility-badge code that reads `item.compatHint` (~1156–1176) and the `isBlocked` branch (~1228), the `"webext"` branch in `kindStyle` (~1599), package matching in `findMatchingInstalled` (~1632–1638), and package URL/MIME handling in both `shouldOverrideUrlLoading` and `setDownloadListener` (~951, 996). Retained stores install only userscripts/userstyles.
  - The screen uses **numeric store indices** ("Store 0..5", `STORES[idx]`). After removal the order is 0 Greasy Fork, 1 UserStyles, 2 OpenUserJS, 3 GitHub; remove the 4/5 blocks and re-derive every index-based branch from `STORES` itself. Never leave a hard-coded index pointing at a shifted entry.
  - Stop passing `isPackage`/package URLs into `installExtensionFromStore` (its default parameter keeps compiling until Step 3). Remove the now-unused `WebExtPkg` import.
  - Update **all** user-visible/copy references: header comment (~53, "6-store"), gate copy (~436), help sheet (~1742–1746), empty-state text (~1513), badge legend (drop "XPI = Firefox add-on, CRX = Chrome extension"), and `ExtUi.kt` (~30, ~32, ~155: "6 sources", "Six sources", "All 6 stores"). Use `rg -n -i '6|six|Firefox|Chrome|AMO|CWS|XPI|CRX|WebExtension' ui/ExtStoreScreen.kt ui/ExtUi.kt` and keep only legitimate UA/`WebChromeClient` references. Keep the experimental ("Not Baked") gate.
- **`ui/ExtUi.kt` (file picker side only):**
  - Remove the MIME types `application/zip`, `application/x-chrome-extension`, `application/x-xpinstall` from `EXTRA_MIME_TYPES` (~312–314). Keep the JavaScript/CSS/text types. `application/octet-stream` (~315) stays only if `.user.js`/`.user.css` picks need it; verify on-device, since some file managers report userscripts as octet-stream.
  - Update the doc comment at ~319 (drop `.crx/.xpi/.zip`).
  - Replace the `isPkg` branch (~339) with a clear message: "WebExtensions are not supported. Osiris supports userscripts (.user.js) and userstyles (.user.css)." A picked `.xpi`/`.crx`/archive must never be parsed as userscript text and must not crash.
  - **Keep a local package-rejection detector in `ExtUi.kt`:** check the picked display name first for `.xpi`, `.crx`, or `.zip` (case-insensitive) and reject with the unsupported message before opening/reading the file, so even a large package gets that message instead of a 2 MB size error. For other names, read the file and reject if the first bytes are ZIP (`PK`) or CRX (`Cr24`) magic via a local `looksLikeArchive(bytes)` helper. This detector is solely to reject packages before UTF-8 parsing; do **not** keep any install, unpack, preview, or URL-package logic.
  - In `readPickedBytes()`, replace `WebExtPkg.MAX_ARCHIVE_BYTES` with `MAX_IMPORT_BYTES`. `MAX_IMPORT_BYTES` already exists at the top of `ExtUi.kt` as `2 * 1024 * 1024`; do not invent a new constant or change its value.
- **`ExtStoreParserTest.kt`:** delete `parsesAmoJsonAndCwsIds`, `ranksAmoByCompatibility`, `parsesCwsHtmlForSearchAndCategoryMarkup`. Keep every other test.

**Compile gate #2** (main and tests).

## Phase 3: The Atomic Runtime Cut (one unit; gate only at the end)

Everything below is interdependent. Do all of it, then compile. Use the compiler error list as the worklist and iterate until green; commit once green.

1. **`ext/Extensions.kt`** (largest piece):
   - `WebExtBgHost.init(...)` in `init` (~236); `WebExtBgHost.syncEnabled(...)`, DNR state and `WebExtDnr.*` loading in `reloadFromDb`.
   - Callback properties `onWxTabsQuery` and `onWxTabCreate` and their default/no-op behavior; remove their wiring and teardown nulling in `BrowserActivity.kt` too.
   - `interceptDnr`, `dnrMainFrameRedirect`, `serveLocalDnrRedirect`, DNR rule vars.
   - Package install: `preparePackageInstall`, `discardPackagePreview`, `PackageInstallPreview`, `findExistingPackage`, `fetchPackageBytes`, `commitPackageInstall`, the `kind = "webext"` install branches (~390, ~402), archive fetch (~343).
   - All `wx.*` bridge handlers (~1156–1470), `buildWebExtContentBundle`, `buildExtensionPageShim`, `makeExtensionPageListener`, `WX_PAGE_BRIDGE`, background proxy logic (`notifyBgProxyReady`, `BG_HOST_TAB_ID` uses at ~553–566, 996, 1239–1310). Unknown `wx.*` messages must fall into the existing default/unknown branch and be rejected.
   - After removing the branches, delete every now-dead WebExt-only helper/field in `Extensions.kt` instead of leaving unused code: `PendingWxMsg`, `WxPortEntry`, `wxSessionStorage`, `wxPendingMsgs`, `wxPorts`, `wxActionBadges`, `wxActionTitles`, `runtimeMissingApis`, `runtimeErrors`, `runtimeReport`, `actionBadge`, `actionTitle`, `normalizeWxArea`, `readWxStorage`, `writeWxStorage`, `deleteWxStorage`, `broadcastWxStorageChanged`, `executeWxFetch`, `bgWakeLock`, `removeBgProxy`, `notifyBgProxyReady`, `awaitBgProxy`, and their cleanup lines in `uninstall()`/`clearIncognitoStorage()`. Keep shared Tier 1 helpers (`readExtStorage`, `writeExtStorage`, `deleteExtStorage`, `broadcastStorageDelta`, `replyOk`, `replyErr`, `pruneProxiesByTab`, shared fetch/header helpers).
   - WebExt web-accessible-resource serving and origin checks (~843–968): remove **only the `webext` branches**; keep Tier 1 `@require`/`@resource` serving and its origin checks. This sits in the request-interception security path, so re-read it after editing.
   - `LoadedExt.webExt` field and its construction in `parseRow` (~1856, 1870).
   - In `attach()` (~605–660): delete the `kind == "webext"` bundle branches (`mainWorldWxJs`, `ensureStarted`); the userscript/userstyle path stays byte-for-byte.
2. **`BrowserActivity.kt`:**
   - Remove `WebExtBgHost.destroyAll()` (~437).
   - Remove the DNR hooks (~2190 `dnrMainFrameRedirect`, ~2305 `interceptDnr`) and nothing else in `shouldInterceptRequest` (adblock, scheme validation, HTTPS-first and back-bounce logic stay exactly as is).
   - Remove `onWxTabsQuery` / `onWxTabCreate` assignments and the teardown nulling (~227–261, ~435–436).
   - Remove the entire `openExtPopup` function (~2621–2680, including its `Peek(..., popupMode = true)` call) **and** its wiring `onOpenPopup = { ext -> openExtPopup(ext) }` (~964).
   - Remove `isPackage` from `installExtensionFromStore` (~1000), its package branch, and the whole `installExtensionPackageUrl()` helper (~1036) including every caller.
   - Remove the `.crx`/`.xpi` special case in download handling (~1409) so those files take the normal Downloads path and never install anything.
3. **`ui/ExtUi.kt` (runtime side):** remove the `onOpenPopup` parameter (~107) and `popupExts` (~111–139), the `ext.webExt?...` reads (~115, 136–137), any `live.kind == "webext"` detail around ~73–84, the package preview sheets (`WebExtPkg.ParseResult` handling, ~418–470), `installPackageFromUrl()` (~389), and `openPackagePreview()` (~416). Remove remaining `WebExtPkg` imports/usages, but **keep the local package-rejection detector and unsupported message from Phase 2 Step 2 alongside Tier 1 `importFromUri()`** so picked `.xpi`/`.crx`/archives are still rejected before UTF-8 parsing.
4. **`ext/ExtMeta.kt`** (remove together with their last users):
   - **Remove:** `BG_HOST_TAB_ID`, `popupTabIdSeq`, `nextPopupTabId`, `canRouteRuntimeMessage`, `canAccessTabMetadata`, and any other helper that `rg` shows has **no remaining non-test reference** after items 1–3.
   - **Do not remove `EXT_VIRTUAL_HOST_SUFFIX`:** Tier 1 `@resource` URLs and the shared `intercept()` path still use it (resource `vUrl` around ~1790 and serving around ~831–885).
   - **Verify before removing, do not assume:** `pruneProxiesByTab` (used at Extensions ~710, ~989 outside the BG host), `ALLOWED_HTTP_METHODS` / `isAllowedHttpMethod` / `HOP_BY_HOP_HEADERS` / `sanitizeRequestHeaders` / `stripCrossOriginHeaders` (used at Extensions ~1620–1669 **and** ~2095–2161; the second block is the shared fetch path used by Tier 1 `GM_xmlhttpRequest`, so these **must stay**).
5. **`ext/ExtCompat.kt`:** remove `SHIMMED_APIS`, `PARTIAL_APIS`, `KNOWN_NAMESPACES`, `API_CALL_RE`, `MAX_SCAN_FILE_BYTES`, `MAX_SCAN_FILES`, `scanJsApis`, `checkPackage` and anything referencing `WebExtShim`/`WebExtPkg.Manifest`; keep `scanGmCalls`, `stripComments`, `checkScript` and userscript compatibility logic.
6. **Delete** `WebExtPkg.kt`, `WebExtDnr.kt`, `WebExtBgHost.kt`, `WebExtShim.kt` and tests `WebExtPkgTest.kt`, `WebExtDnrTest.kt`, `WebExtShimTest.kt`.
7. **Trim tests that referenced removed APIs:**
   - `ExtMetaTest.kt` (~335–355): remove the tab-id / `pruneProxiesByTab`-for-BG / `canRouteRuntimeMessage` / `canAccessTabMetadata` test body for anything removed; keep tests for kept helpers.
   - `ExtCompatTest.kt`: remove `scanJsApisDetectsRealRefsAndSkipsComments`, `checkPackageReturnsWorksForFullyShimmedExtension`, `checkPackageFlagsMissingPartialAndNotes`; keep or add `scanGmCalls` coverage.
8. **`ui/Changelog.kt`:** leave old entries; add one: WebExtension support removed, userscripts/userstyles remain, existing WebExtensions are kept on disk but inactive.

**Compile gate #3** (main and tests), then `rg "WebExtPkg|WebExtDnr|WebExtBgHost|WebExtShim|BG_HOST_TAB_ID|\.webExt\b" app/` must be empty. Also search `installPackageFromUrl`, `installExtensionPackageUrl`, `onWxTabsQuery`, `onWxTabCreate`, and `kind == "webext"` outside the legacy guard/test, old changelog entries, the local package-rejection detector, and the unsupported message.

## Phase 4: Tests & Residual Search

1. Run `testDebugUnitTest` in the same Gradle environment as the compile gates (`./gradlew testDebugUnitTest` on PC/CI, or inside Alpine with `android-env.sh` on the phone): all pass.
2. Legacy-row test (pure, no Android; the project has only `junit:4.13.2`, so do not instantiate `Db`). Build `ExtRow` values with all 12 fields (`id, kind, name, version, description, sourceUrl, enabled, incognito, manifestJson, entryPath, installedAt, updatedAt`). Assert:
   - kinds `userscript`, `userstyle`, `webext` → only the first two survive via `supportedRows`;
   - empty list and all-`webext` list return empty without throwing;
   - an unknown kind (e.g. `"future"`) is also skipped;
   - a `userscript` row whose `manifestJson` contains `"kind":"webext"` still returns `effectiveKind(row) == "userscript"` and survives `supportedRows`; likewise a `webext` row whose manifest says `userscript` is skipped. This pure helper was added in Phase 2 Step 1 and `parseRow` must use it.
3. Residual search: `rg -i "WebExt|webext|\bdnr\b|BG_HOST|\.xpi|\.crx|x-xpinstall|x-chrome-extension|addons\.mozilla|chromewebstore|\"wx\." app/`. Also verify none of the dead helpers listed in Phase 3 item 1 remain (`rg -n 'PendingWxMsg|WxPortEntry|wxSessionStorage|wxPendingMsgs|wxPorts|wxActionBadges|wxActionTitles|runtimeMissingApis|runtimeErrors|runtimeReport|actionBadge|actionTitle|normalizeWxArea|executeWxFetch|buildExtensionPageShim|makeExtensionPageListener|buildWebExtContentBundle|WX_PAGE_BRIDGE' app/`). Every remaining match must be an old `Changelog.kt` entry, the legacy-row guard/test, the local package-rejection detector or "not supported" message in `ExtUi`, or a comment explaining the guard. `EXT_VIRTUAL_HOST_SUFFIX`, `EXT_VIRTUAL_HOST`, and shared `intercept()` are allowed only where still serving Tier 1 `@resource` files.

## Phase 5: Build & On-Device Verification

1. `./build.sh --skip-rust debug` (see `osiris-build`): clean, zero unresolved references.
2. On-device (via `adb`/`rish`; if none attached, state clearly that verification is pending):
   - **Upgrade test (most important):** use the **same build variant** for the previous and new APKs — both debug on `app.ember.browser.dev`, or both signed release on `app.ember.browser` with the same signing key. Otherwise Android installs them side-by-side and does not test an upgrade. Install the previous build, add a userscript, a userstyle and (if possible) a WebExtension, then install the new build over it. App launches, `logcat -d -b crash` is empty, userscript/userstyle still run, the WebExtension simply does not appear, and the Extensions sheet shows no popup entries.
   - Ad-heavy pages (adblock-rust still blocks) and a link preview (`Peek`).
   - Store screen: Greasy Fork, UserStyles, OpenUserJS, GitHub each return results and install; no Firefox/Chrome tabs; no tab/index mix-ups.
   - Install and enable `.user.js` and `.user.css` via store **and** file picker (confirm the MIME filter still lists them); verify `@connect` consent and Incognito behavior; verify a `GM_xmlhttpRequest` still works (shared fetch helpers).
   - Pick an `.xpi`/`.crx`: clear "not supported" message, nothing installed. Download a `.crx` link from a normal page: ordinary file download.

## Phase 6: Update Docs & Agent Skills

1. `README.md` (~70–72, 127, 131, 133) and `AGENTS.md`: describe userscript/userstyle support only; drop "WebExtension", `.xpi`/`.crx`/MV3/DNR, and "extension popup sheet" wording for `Peek.kt` (it is a link preview).
2. Search all docs/skills with `rg -n -i 'WebExtension|webext|\.xpi|\.crx|6-store|AMO|Chrome Web Store|extension popup|Six sources|six sources' README.md AGENTS.md .agents/skills docs/tomorrow-plan.md` and update every stale reference; keep legitimate browser UA/Chrome/Firefox bookmark wording.
3. `.agents/skills/README.md` (the `osiris-extensions` row mentions WebExtensions and DNR): update.
4. `.agents/skills/osiris-extensions/SKILL.md`: remove Tier 2, `BG_HOST_TAB_ID`/popup tab-id rules, DNR notes (`serveLocalDnrRedirect` / `dnrMainFrameRedirect`), `.xpi`/`.crx` path sanitization, Tier 2 verification and troubleshooting lines.
5. `.agents/skills/kit-ui/SKILL.md` (~31 "extension popup sheet", ~40 "6-store", ~56 "DNR… WebExtension"): update. `webview-adblock/SKILL.md`: grep for DNR/WebExt and update if present. `osiris-build/SKILL.md`: at the time of writing it only has a generic "extension runtime work (use osiris-extensions)" line, which stays valid; re-grep and update only if WebExt tests/steps appear.
6. Re-sync `.claude/skills/`, `.codex/skills/`, `.cursor/skills/`, `.gemini/skills/`. These are **real directory copies, not symlinks**, so copy the updated files into each.
7. `docs/tomorrow-plan.md` is a stale WebExtension roadmap: add a "superseded, WebExtensions removed" note at the top rather than deleting it.
8. Final report: files deleted, files trimmed, legacy `kind=webext` handling (including the orphaned-files consequence), unit/build results, and any on-device checks still pending.
