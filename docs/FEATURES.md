# OSIRIS Features

Living master list of **everything currently implemented** in OSIRIS (`app.ember.browser`).

> **Rule (see [`AGENTS.md`](../AGENTS.md)):** Every commit that adds, changes, or removes a user-facing feature must update this file in the same commit.

---

## Core & Navigation
- **Minimal Android browser** built on System WebView + Rust `adblock-jni` (plain Android Views, no Compose/AppCompat/Material; minSdk 26, targetSdk 35).
- **Address bar & search engines** — Google, DuckDuckGo, Brave Search, Bing, Startpage, and Custom (`%s` template); tap the engine icon in the expanded address bar to switch engines.
- **Debounced search suggestions & command bar** — local bookmarks/history + debounced (`160ms`) remote suggestions without flicker; trailing `↙` insert button fills the pill without submitting; `>` prefix runs quick commands.
- **Default-browser & link intents** — `VIEW` (`http`/`https`), `WEB_SEARCH`, `SEND`, and `PROCESS_TEXT`; skips replays on recreation/Recents while allowing the same link to reopen on a fresh cold start.
- **External app links (`intent://`, `market://`, app schemes)** — prompts before leaving OSIRIS, clamps parsed `intent://` actions to `ACTION_VIEW`, filters dangerous `intent.data` / `browser_fallback_url` schemes, supports `browser_fallback_url` and Play Store fallback, and closes empty launcher tabs.
- **In-tab Find on page** with match counter and swipe gestures (left = next, right = previous).
- **Pull-to-refresh** gated on real top-of-scroll detection (`scroll.js`, shadow-piercing).
- **Smart keyboard focus rescue (`focus.js`)** — handles programmatic/click-mediated editor focus and blocks resize-loop self-blurs while IME opens.
- **Back-bounce protection** — skips redirect pages on Back while clearing the bounce window on genuine link taps.
- **Renderer crash recovery** (`onRenderProcessGone` reloads the tab cleanly).
- **QR code scanner** (via `+` menu / Quick Actions).

## Floating Pill ("Island") & Gestures

### Settings → Customize pill

One browsing pill replaces the Default pill and Easy navigation modes. Tap the address to search or enter a URL. The default buttons are **+**, **Wallet** and **•••** (Quick Actions). Changes apply immediately. Tap or swipe the preview to see the action name without navigating, opening tabs or changing the current page.

- **Presets** — OSIRIS (default), Minimal (menu only), Classic (Back, Forward, Wallet and menu), Power user (Reload, Toggle bookmark, Wallet and menu) and One-handed (buttons before the address). Presets change the button layout and compact width, not gesture assignments.
- **Appearance** — choose height (38, **42**, 48 or 54dp), bottom gap (2, **6** or 12dp), left/center/right alignment, compact width (on by default, 280dp maximum including the + droplet), capsule corners, website icon and title instead of domain. Height and gap also apply to Wallet.
- **Buttons** — hold an available or existing shortcut row and drag it to the preview to add or reorder it. When full, drop on a removable button to replace it. Alternatively, tap an available shortcut to add or replace, or tap an existing row for **Move earlier**, **Move later** or **Remove**. **Separate + droplet** (on by default) places New tab outside the pill on the right; turn it off to position + inline. At most four buttons fit, including the permanent Quick Actions menu. Remove a shortcut to make room for another. Narrow windows hide extra buttons without deleting the layout. **Buttons before address** moves the whole group.
- **Motion & reading** — pill stretching, shared spring motion, tab slide and shared haptics start on. Turn off **Pill stretching** to keep swipes without the elastic effect. Turning off **Spring motion** also disables stretching and tab slides. **Shrink while reading** starts off.
- **Restore defaults** — resets pill and Wallet controls after confirmation, without deleting tabs or browsing data. On upgrade, V2 sizing, spacing, swipe distance and tab/history choices carry over. Former Default pill users start with + and the menu and retain their reading preference.

### Gesture assignments

Choose **Gestures**, tap an input and select an action or **Off**. These are fresh-install defaults:

| Input on the browsing pill | Default action |
|---|---|
| Swipe left / right | Next / previous tab in the active Space |
| Swipe up | Open Wallet |
| Swipe down | Off |
| Hold address | Quick Actions |
| Double tap address | Off |
| Hold + | New tab menu (Incognito and QR options) |
| Hold Wallet | Off |
| Pull up and hold | Spaces, controlled separately |

Choose a swipe distance of 32, **48** or 72dp. At 48dp, a fast upward flick can also trigger the assigned swipe-up action. For tap-only browsing, turn off each input, including **Pull up and hold for Spaces**. The **•••** menu remains accessible.

Buttons and assignable gestures share actions for tab switching, page history, reload, bookmarks, downloads, saving for later, sharing, copying links, QR scanning, finding text, reading, translation, desktop mode, Shield, moving a tab to a Space, Settings and Customize pill. Some actions require a webpage or another Space.

### Pill behavior
- **One UI 9.5 live pill** (`ui/Island.kt`) — morphs between `IDLE`, `MINI` (reading), `MEDIA`, `DOWNLOAD`, `FLASH`, `ASK`, `FIND`, `ADDRESS`, `SHIELD`, and `ACTIONS` faces with spring animations and API 31+ background blur.
- **History controls** — assign Back or Forward to buttons or swipes. Reaching either end of history leaves the current tab open.
- **Tab-swipe gestures & liquid jelly feedback** — swipe pill sideways to switch tabs within the active Space; subtle `(` `)` brackets hint at neighbors in their site color. While actively dragging in any direction, the pill responds with a live `24×6` `drawBitmapMesh` jelly warp through an AA capsule-masked `RenderNode` with directional blur (API 31+, blur-free fallback on API 26–30), rubber-band resistance, volume-preserving squash/stretch, and bracket stretch, then springs back cleanly at rest.
- **Optional swipe down to Read Later** — saves current page to the Read Later shelf/widget.
- **Quick Actions bottom-sheet menus** — tap **•••** or, by default, hold the address for one-handed bottom-sheet menus capped cleanly with a drag handle. **Webpage menu:** domain/favicon header + Shield & Edit circles, zoom stepper pill, swipeable 2-page `2×4` grid (`Page` / `Tools`) with combined Bookmarks tile (tap = list, hold = toggle save), hairline divider, and elevated Thumb Dock (`+` hold → Incognito, Reload, split Share / Copy with `UrlUtil.clean()` and morphing checkmark; `"Share / Copy"` toggle controls the pill cleanly). Middle menu content scrolls cleanly in landscape/split-screen while header and Thumb Dock stay pinned. **Home menu:** `QUICK ACTIONS` + Edit header and symmetrical `2×4` grid anchored to the thumb zone.
- **New tab button** — tap + to create a tab, hold for Incognito / QR by default.
- **Deferred pill color transition** — keeps the previous page's color while loading and smoothly cross-fades (`260ms`) once the new page paints its first visible frame (`onPageCommitVisible` / `readPageInfo`).
- **Funky pill flashes** — pill feedback messages rendered in `Kit.FUNKY` (Unbounded).
- **Bottom-bar settle mode** — detects flush bottom bars/inputs and lifts web content above the pill (with per-site override).
- **Shrink while reading** — collapses into a compact reading capsule with progress fill while scrolling down.
- **Space indicator dot** — colored dot on the pill tile when browsing in a non-default Space (with pop spring on switch).
- **Swipe-up-and-hold Space fan** (`ui/SpaceFanOverlay.kt`) — when enabled, pull slowly past `96dp` or hold past `60dp` for `150ms` (`350ms` with **Longer Spaces hold**) to show Space orbs (uppercase initial + isolated shield badge, arc clamped inside screen edges) to switch Spaces, or a single **`+` New Space** orb when only the default Space exists; releasing on empty space cancels.
- **First launch** — a dismissible introduction offers customization without requiring a mode choice.

## Tabs, Wallet Deck & Spaces
- **Settings → Customize pill → Wallet buttons** — independently add, remove or reorder up to three shortcuts. History, Bookmarks and Incognito are the defaults; Downloads and Settings are also available. New tab, tab count (return) and More stay fixed. Open **More → Saved pages** when saved pages are available. Changing these controls leaves the card deck and Space chips unchanged.
- **Wallet-style stacked tab deck** (`ui/Wallet.kt`) — drag-to-reorder, swipe-to-close, undoable Space-scoped Close All, Read Later shelf, live thumbnails (`Thumbs.kt`), and playing indicator.
- **Tab persistence, recreate preservation & smart sleeping** — restores tabs across restarts (with configurable **Auto-close tabs**: Off / 7 / 14 / 30 days); preserves in-memory tabs (including Incognito and when Restore tabs is off) across theme/dark-mode `recreate()` without writing Incognito to disk; keeps at most 5 live WebViews (3/2 on lower-RAM/low-memory devices) and trims on `onTrimMemory`.
- **Pinned tabs** — stay at the front of their Space and survive Close All.
- **Spaces (workspaces)** (`Spaces.kt`) — named, color-accented tab groups with locked permanent `OSIRIS` default Space, creation-time-only optional session isolation via WebView `ProfileStore`, Manage/Create/Edit/Delete sheets, Move-to-Space quick action & link menu, Space-scoped History filter bar (`Db` v3→v4), Space-scoped `sessionHttp` / SSL bypass keys, Space-scoped downloads/XHR cookies, and resilient `JsonMini` number parsing.
- **Standalone Web Apps (PWAs / "Add to Home")** (`WebApps.kt`, `WebAppActivity.kt`, `WebViewSetup.kt`) — installs `https://` (or loopback `http://`) web apps via `ShortcutManager` with Web App Manifest parsing (including `background_color` for instant branded launch splash and `normalizeStartUrl()` stripping Spotify's desktop-forcing `utm_source=pwa_install`), SVG-free adaptive safe-zone icons, same-origin `start_url`/`scope` enforcement with normalized path traversal protection (`%2f`/`%5c`/`%2e` rejected), re-install deduplication (`startUrl` + `spaceId`), Space-bound `ProfileStore` sessions (remapped to `OSIRIS` on Space delete), separate Recents cards (`documentLaunchMode="intoExisting"`), offline `LOAD_CACHE_ELSE_NETWORK` fallback, out-of-scope top banner, OAuth popup overlay WebView (cleaned up on renderer crash), auto-fading `⋯` menu chip (with **Find in page** and **User client** picker), tamper-proof in-memory "Open in OSIRIS" handoff (`OsirisHandoff`), **Settings → Web apps** manager (cached app icon, launch, re-pin, danger-red `HoldIconButton` removal with `disableShortcuts`), and OSIRIS adblock/userscripts/downloads/owner-scoped media support (with real album art, deferred stop on full-page navigation, and immediate reset + fullscreen exit on renderer crash).
- **Incognito mode** — separate `incognito` `ProfileStore` profile (when `MULTI_PROFILE` is supported), dark pill/cards, no history/thumbnails/lock-screen media, in-memory-only HTTP fallback & extension storage, automatic profile wipe when the last incognito tab/peek closes (using `allProfileNames` check + retry).
- **Link Peek** (`ui/Peek.kt`) — floating card preview for links with Copy, Share, Incognito, App, and Download chips; pill takeover gestures (tap/swipe up = promote to tab, down = dismiss, sideways = open in background).

## Media, Lock Screen & PiP
- **Background & lock-screen playback** (`MediaService.kt`, `media.js`) — foreground `mediaPlayback` service using weak `MediaService.Controller` ownership (`isOwnedByOther()` guards prevent paused tabs/apps from stealing active notifications; stops cleanly on `BrowserActivity` `recreate()`), `PARTIAL_WAKE_LOCK` while playing, deferred 5 s stop across main-frame track navigations in both Browser and Web Apps, deferred stop cleanup on Android 12–15 (`stopRequested`), `MediaSession`-only progress updates (no 2s `Bitmap` notification IPC), optional Web App `contentIntent`, muted-autoplay filtering, `document-start` `MediaMetadata` / `navigator.mediaSession` polyfill (giving WebView sites real track titles, album art, and skip/seek handlers), `window`-phase `visibilitychange` / `blur` / `freeze` suppression, tighter active-element `.pause()` hold with track-switch grace window, debounced `pause`/`ended` transitions, `onPause()` media hold, and `WebView.onWindowVisibilityChanged(VISIBLE)` keep-alive + `wakeMediaView()` while a media notification is active (without stealing WebView's internal audio focus).
- **Native media notification & seekbar for all media** — `MediaMetadata` duration + `512px` artwork (`METADATA_KEY_ART` & `METADATA_KEY_ALBUM_ART`), `ACTION_SEEK_TO`, live position & playback rate, Play/Pause/Prev/Next controls, and One UI lock-screen Now Bar / waveform seekbar (livestreams hide seekbar cleanly).
- **Smart Picture-in-Picture (PiP)** — video tabs pop out on Home/app-switch with live Play/Pause `RemoteAction`, clean `object-fit:contain` full-bleed framing (chrome hidden and padding zeroed in PiP), only hiding the page after `enterPictureInPictureMode()` succeeds, keeping background `hold(true)` alive if PiP is dismissed (`×`) so notification Play resumes reliably (2.5 s wake window), and fullscreen PiP exit on renderer crash; audio/music sites (`music.youtube.com`, `open.spotify.com`, `soundcloud.com`, `music.apple.com`, `tidal.com`, `music.amazon.com`) and locked screens stay in background audio mode instead of forcing PiP.

## Documents, Reader & Site Controls
- **Inline PDF viewer** (`ui/PdfViewer.kt`) — zero-dependency Android `PdfRenderer` viewer with lazy off-thread rendering (height `<= 4096`, `<= 8M` pixels, eager ratio probe capped at first 50 pages), vertical scroll (with pull-to-refresh disabled), pinch-to-zoom, tappable page counter (`1 / N`) to jump to any page, native **API 35+ text search** (`PdfRenderer.Page.searchText()` with match highlight overlay), and Save / Share / Open-in-app actions. Opens non-attachment PDF links inline (bounded 64 MB, temp files wiped on close/cold start), falls back cleanly from Downloads, and registers Android `Open with` (`ACTION_VIEW`, `application/pdf`).
- **Inline Markdown viewer** (`Markdown.kt`) — zero-dependency, XSS-safe Markdown → themed HTML renderer (strict `<meta http-equiv="Content-Security-Policy">`, `http:`/`https:`-only images, headings, bold/italic/strikethrough with emphasis-safe URL/alt stashing, inline & fenced code, blockquotes, lists & task checkboxes, GFM tables, safe links, bundled Inter/Unbounded fonts, Black/White/Paper theme parity). Opens `.md` / `.markdown` / `text/markdown` files from Android `Open with`, Downloads, and web links.
- **Reader mode** (`assets/reader.js`) — clean article extraction (strict-CSP safe via `adoptedStyleSheets`) with estimated reading time.
- **Save page as PDF** via Android `PrintManager`.
- **Desktop mode & User Client presets** (`UserClient.kt`) — Default Android Chrome, Windows Chrome, macOS Safari, Linux Chrome, iPhone Safari, Firefox, and Custom UA with `Sec-CH-UA` Client Hints (strips `"Android WebView"` from spoofed brands). UA preset and desktop viewport are independent — picking a desktop-OS client (Windows/macOS/Linux/Firefox) no longer forces desktop mode; the per-site Desktop toggle alone controls viewport width (sole exception: the Default preset + Desktop ON sends a desktop Chrome UA so UA-sniffing sites serve their desktop pages). Wide viewport stays enabled when Desktop site is ON or on mobile presets (`r.desktopViewport || !r.preset.isDesktop`), preventing `980px` fallbacks on desktop-UA pages without viewport meta tags while preserving responsive mobile layouts. Canonical `siteKey(host)` keeps desktop mode active across subdomains (e.g. `*.vercel.com`) while isolating multi-tenant hosts (`*.vercel.app`, `*.github.io`), inherits desktop UA on `target="_blank"` windows, switches UA only on main-frame `GET` non-redirect requests (preserving `POST` bodies), and re-enforces viewport width on SPA navigations.
- **Per-site text zoom** (50%–300% stepper in Quick Actions).
- **Translate** current page via Google Translate in the chosen/device language.

## Privacy, Security & Adblock
- **Rust `adblock-rust` JNI engine** (`rust/adblock-jni/`, `adblock/Adblock.kt`, `adblock/Lists.kt`) — EasyList, EasyPrivacy, uBO filters/privacy/unbreak/quick/badware/annoyances/cookies, AdGuard Mobile Ads, AdGuard Popups, PGL, and EasyList Cookie, with cached compiled engine (`engine-v5.dat`), `0L` rebuild guard (keeps active engine on failure), `Referer`-aware iframe `$third-party` source matching, lookahead-free `!#if env_safari` regex fallback (recovering ~109 uBO regex rules that Rust's `regex` crate otherwise drops), cross-site `"other" → "script"` re-check for extensionless scripts where WebView strips `Sec-Fetch-Dest`, HTTP `403 Blocked` aborts for plain blocks (keeping `200 OK` only for `$redirect=` stubs), and scheduled updates.
- **Popunder / popup-tab blocking** (`adblock/PopupBlocker.kt`, `BrowserActivity.kt`, `WebAppActivity.kt`) — pure-Kotlin `$popup` rule matcher compiled from EasyList/uBO/AdGuard (~2,900+ rules cached in `popups-v1.txt`, supporting `third-party`, `strict3p`, `domain=`/`from=`, `to=` incl. bare TLDs, wildcards, and `@@` exceptions; skips unknown modifiers and unanchored `*` wildcards fail-safe), combined with `$document`/`$all`/cross-site ad-domain checks, `onCreateWindow` `SRC_ANCHOR_TYPE` `hitTestResult` pre-blocking, cleanup on commit/finish/error, and click-hijack redirection (sending hijacked `<a target="_blank">` taps straight to the intended link instead of ad popunders).
- **Cosmetic filtering, procedural filters & scriptlets** (`assets/cosmetic.js`, `assets/adblock-resources.json`) — hides ads, runs trusted uBO scriptlets/redirect stubs (with an isolated `scriptletGlobals` wrapper for uBO compatibility), re-applies overwritten `:style()` declarations via `setProperty()`, keeps `firstAsk` fast while easing later mutation/procedural cadence mid-scroll, and persists strict-CSP origins (LRU-capped at 64) for `document_start` scriptlet injection.
- **Per-site Shield panel** — live blocked count, lifetime total, filter list status (high-contrast emerald `Ready` & accent stats), drag handle, per-site toggle, and primary `Update lists` pill.
- **Third-party cookie blocking** (per-profile `CookieManager`, enabled by default).
- **HTTPS-first with automatic HTTP fallback** — upgrades `http://` → `https://`, remembers permanent HTTP-only hosts (normal mode), keeps session-only fallbacks scoped by Space/Incognito.
- **Main-frame SSL error handling** — cancels bad subresource certs silently; shows themed "Not safe" page + session-only, cert-pinned "Proceed anyway" prompt on genuine main-frame errors. If Android cannot provide a certificate fingerprint, the browser blocks the request without offering an exception.
- **Android 8 compatibility** — Android 8.0 uses a dark system navigation bar for white icon contrast. Android 8.1+ uses the themed surface and matching icon brightness. Android 8.x uses the writing animation instead of the Android 9+ variable-weight wave.
- **Hardened internal bridges** — random per-launch names deleted from `window` at `document_start`; bounded reads/streams across `Updater`, `Downloads`, `EngineIcons`, and `Suggestions`; bounded extension RPC pool; Origin/Referer validation on virtual `@resource` serving.
- **Site permissions & Passkeys** — camera, microphone, geolocation, and WebAuthn passkeys (guarded by `CREDENTIAL_MANAGER_SET_ORIGIN`).
- **Passwords sheet** (`Passwords.kt`) for quick access to Android autofill/saved credentials.
- **Tracking parameter stripping** (`UrlUtil.clean`) on shared/copied links.

## Downloads, History, Bookmarks & Home
- **Download reliability** — GitHub asset hosts and named HTTP attachments skip the page-script lookup. Other HTTP links fall back to response/URL naming after 800ms. Visible filename collisions use a numbered suffix. Temporary blob links get a bounded confirmation window, byte-count checks and incomplete-save cleanup.
- **Downloads manager & shelf** (`Downloads.kt`, `ui/DownloadsScreen.kt`) — system `DownloadManager` + chunked `blob:` (256 MB cap) + bounded `data:` (25 MB cap) saves with pill progress ring, retry, share/delete, profile-scoped cookies, lifecycle-safe `destroy()` / `onCancel` cleanup (no leaked cancelled `blob:` popup tabs), inline PDF/Markdown opening, Grid/Row layout toggle (`Prefs.downloadsListView`), live search (`16dp` search bar), and multi-select mode (button or long-press; Back cancels selection) with select-all, batch Share, and danger-red Hold-to-delete.
- **History & Bookmarks** (`ui/ListScreen.kt`, `data/Db.kt`) — tree-linked history with Space filter chips (`All | <Spaces>`), matching `16dp` search bars, scroll pagination past 500 entries, direct danger-red Hold-to-clear History button (deletes only active Space/search matches and shows `Filtered`), bookmarks, and HTML import/export.
- **Minimal Home screen** (`assets/home.html`) — 7 switchable clock styles (shared via `Prefs`, following phone 12/24-hour format) + date, optional favourite site tiles (up to 6), and opt-in swipeable widgets (`Ads crushed`, `Moon tonight`, `Sticky note` shared via `Prefs` and safe from site-data clears, `Jump back in`, `Read later`).

## Extensions (Experimental, Tier 1 Only)
- **Userscripts (`.user.js`) & Userstyles (`.user.css`)** (`ext/`, `ui/ExtUi.kt`, `ui/ExtStoreScreen.kt`) — opt-in gate in Settings; store browser (with lifecycle-safe async callbacks), URL/file import, `@connect` consent prompts, null-prototype RPC payloads/maps, strict JSON storage validation (`isValidJsonValue()`), Incognito storage separation, and Stylus compilation. *(Tier 2 WebExtensions were removed.)*

## Appearance, Settings & Updates
- **2 active themes & tactile controls** — **Black** and **White** (Paper theme is temporarily hidden while web-page styling is reworked; saved Paper installs fall back to Black — `Kit.kt` theme tokens, high-contrast **Toggle Squash** `OSwitch` controls, danger-red **Hold-to-confirm** `HoldButton`/`HoldIconButton` destructive actions, readable white text on Incognito Wallet cards, and bundled Unbounded / Bricolage Grotesque / DM Serif Italic / Inter fonts).
- **Live Dark pages, Lift page above pill & Fullscreen mode** — toggle **Dark pages** live on already-open tabs, control the docked bottom strip globally via **Lift page above pill** (applied live, respects per-site overrides; slides on GPU `translationY` with a single WebView resize), hide system bars in Fullscreen, **What's New** sheet (`ui/Changelog.kt`), **Gesture Guide** overlay, and haptic feedback (`ui/Motion.kt`).
- **In-app updater** (`Updater.kt`) — checks GitHub Releases (`JobScheduler` + startup), picks matching ABI or `universal` `.apk`, verifies bounded 64 MB stream, signing certificate, and monotonic `versionCode`, and opens Android installer (disabled in `.dev` builds).
- **Side-by-side dev builds** — debug uses `app.ember.browser.dev` with its own data and `chrome://inspect` remote debugging enabled.
