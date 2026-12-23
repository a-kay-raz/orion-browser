# OSIRIS Known Bugs & Polish List

Living list of **known non-blocking bugs, quirks, and polish items** tracked alongside [`docs/FEATURES.md`](FEATURES.md).

Remove an item once fixed (and update `docs/FEATURES.md` if behavior changes).

---

## Open

### UI & Layout
- **Paper-theme Incognito Home screen clock/date contrast (`assets/home.html:159`)** — `skyInk()` returns `['#111','#111']` for `D.theme === 'paper'` without checking `!D.incognito`, rendering black clock/date digits on the dark `#120E1A` Incognito Home background. *Fix:* change to `if(D.theme==='paper' && !D.incognito)`.
- **Wallet Space chip count & pill lag after closing Incognito card (`ui/Wallet.kt`)** — After swiping away the Incognito card in Wallet, the header updates to `4 open` while the Space chip still reads `work 5` and the bottom pill shows the Incognito mask until Wallet closes.
- **Settings row label truncation (`ui/SettingsScreen.kt`)** — On S25 width, `Background play & vid...` and `User cli...` truncate tightly inside the row container.
- **PDF jump & search scroll offset (`ui/PdfViewer.kt`)** — Jumping via Go-to-page or API 35+ text search calls `list.setSelection(index)`, which aligns the top of the target page slightly behind the floating top/search bar (and leaves the page counter badge showing the previous page due to a 1px overlap under `paddingTop`). *Fix:* switch to `list.setSelectionFromTop(hit.pageIndex, dpi(108f))` (and `dpi(56f)` for Go-to-page).
- **PDF dynamic row height & zoom overscroll (`ui/PdfViewer.kt`)** — Pages past index 50 default to `1.414f` without resizing when `pageRatios[index]` updates, and zoom scales `ListView` without vertical overscroll padding/pan pointer-ID tracking. *(Deferred from `v0.9.17`/`v1.0.0` audit: `U-02`, `U-07`.)*
- **System cold-start window flash & bar polarity (`res/values/colors.xml`, `themes.xml`)** — `Theme.Ember` uses light `@color/bg` (`#FFFFFF`), so cold launches on dark themes can flash white; Paper theme status-bar icons also stay light on cream parchment. *Fix:* sync window background and `WindowInsetsController` flags from `Palette.theme` (`U-06`).
- **Settings & ExtStore toast overlap + lifecycle polish (`ui/SettingsScreen.kt`, `ui/ExtStoreScreen.kt`, `ui/ExtUi.kt`, `ui/ListScreen.kt`, `ui/DownloadsScreen.kt`)** — Offset `toast()` above `navInset + Screen.PILL_ROOM`; add `isFinishing || isDestroyed` / `io.isShutdown` guards; cancel animations in `applyExtensionsGate()`; switch `DownloadsScreen` thumbnail `LruCache` to byte-based sizing (`U-12`–`U-15`).
- **Paper fade & gesture edge cases (`ui/Kit.kt`, `ui/Wallet.kt`, `ui/Peek.kt`, `ui/Island.kt`, `ui/SpaceFanOverlay.kt`)** — `Paper.setAlpha()` is a no-op (`U-05`); `Wallet` / `Peek` touch pointer-ID & `requestDisallowInterceptTouchEvent` (`U-03`, `U-08`); `Island` `navTouch` `fanLastX`/`fanLastY` update, 60ms focus runnable guards, `textStepper` pill animation, `siteColorAnim` detach cleanup, active icon contrast (`U-09`, `U-10`); `SpaceFanOverlay` top-edge clamp in landscape/split-screen.

### Multi-Activity, Adblock & Extensions (Deferred Post-Release)
- **Standalone PWA live userscript/Stylus refresh parity (`ext/Extensions.kt`, `WebAppActivity.kt`)** — Audit item #9 (deferred): `Extensions.onDocStartStorageChanged` and `Extensions.onStylusCompiled` remain single global callbacks, so a standalone `WebAppActivity` won't live-refresh userscript storage or recompiled Stylus CSS while `BrowserActivity` isn't running. *Fix:* replace with listener lists/maps scoped by owner or tab ID.
- **Extension security & correctness hardening (`ext/Extensions.kt`, `ext/ExtMeta.kt`, `ext/UserCss.kt`)** — Deferred from static audit: scope `PAGE_WORLD` `ScriptHandler`s by `originRules` instead of `setOf("*")` (`E-03`); cancel `activeXhrs` on `uninstall()` / `clearIncognitoStorage()` (`E-04`); respect `Prefs.blockThirdPartyCookies` in `GM_xmlhttpRequest` `Set-Cookie` (`E-05`); validate `Origin`+`Referer` path matching in `checkVirtualAssetCaller()` (`E-06`); match optional `:port` consistently (`E-07`); precompile `@include`/`@exclude` regexes (`E-08`); build `refreshStorageScripts()` off UI thread; replace `replyProxy.hashCode()` `frameKey`; validate hex colors in `UserCss.stylusPreamble()`.
- **Core, viewers & injected JS polish (`BrowserActivity.kt`, `WebAppActivity.kt`, `Downloads.kt`, `Adblock.kt`, `Lists.kt`, `MediaService.kt`, `Prefs.kt`, `Db.kt`, `assets/*.js`)** — Deferred from static audit: deny superseded/destroyed `pendingPerm`/`pendingGeo` (`M-01`); remove `CountDownLatch` from `HomeBridge.data()` (`M-02`); `isFinishing || isDestroyed` guards on async UI callbacks (`M-03`); validate `og:image`/`srcset` protocols in `reader.js` (`M-06`); case-insensitive `;base64` check in `Downloads`/`Adblock`; API <29 partial blob cleanup & `DownloadManager.query()` off main thread; `evalCond()` / `MiniJson` depth cap; `PopupBlocker.compile()` max line length; `Prefs.hiddenActions` defensive copy; `Db.addBookmark()` unique constraint; `cosmetic.js` `adoptedStyleSheets` & `seenC`/`seenI` cap; `focus.js`/`scroll.js` Shadow DOM checks.
- **Cross-site `Accept: */*` script fallback monitoring (`adblock/Adblock.kt`)** — `isAmbiguousCrossSiteScript()` re-checks extensionless cross-site `Accept: */*` `"other"` requests as `"script"` (fixed `dotmovies.pics`/`nexdrive.love` parity with Brave). Watch during daily driving for any legitimate cross-site `fetch()` blocked by a `$script,3p`-only rule.

---

## Recently Fixed (`v0.9.17` cycle)
- **PDF pull-to-refresh triggered on downward swipe** — Fixed in `1111da3` by excluding `t.pdfFile != null || t.pdfUri != null` from `swipe.isEnabled` and `setOnChildScrollUpCallback`, plus `swipe.isEnabled = false` in `showScreen()`.
- **PWA white blank screen while opening** — Fixed in `1111da3` by persisting manifest `background_color` and showing an instant branded splash overlay until `onPageCommitVisible` (1.8 s timeout).
- **PWA splash title truncation (`"G..."`) & unrounded icon corners** — Fixed in `8c6b97c` by using full-width splash label container and an opaque fill on the icon `GradientDrawable` outline.
- **Black-theme webpage loading flash (`#000000`)** — Fixed in `b4b6a05` via `WebViewSetup.webBackgroundColor()`.
