# ORION Features

Living master list of **everything currently implemented** in ORION (`app.ember.browser`).

> **Rule (see [`AGENTS.md`](../AGENTS.md)):** Every commit that adds, changes, or removes a user-facing feature must update this file in the same commit.

---

## Core & Navigation
- **Minimal Android browser** built on System WebView + Rust `adblock-jni` (plain Android Views, no Compose/AppCompat/Material; minSdk 26, targetSdk 35).
- **Address bar & search engines** — Google, DuckDuckGo, Brave Search, Bing, Startpage, and Custom (`%s` template); quick engine switching from the pill logo.
- **Debounced search suggestions & command bar** — local bookmarks/history + debounced (`160ms`) remote suggestions without flicker; trailing `↙` insert button fills the pill without submitting; `>` prefix runs quick commands.
- **Default-browser & link intents** — `VIEW` (`http`/`https`), `WEB_SEARCH`, `SEND`, and `PROCESS_TEXT`, plus replay guard on cold start.
- **External app links (`intent://`, `market://`, app schemes)** — prompts before leaving OSIRIS, clamps parsed `intent://` actions to `ACTION_VIEW`, filters dangerous `intent.data` / `browser_fallback_url` schemes, supports `browser_fallback_url` and Play Store fallback, and closes empty launcher tabs.
- **In-tab Find on page** with match counter and swipe gestures (left = next, right = previous).
- **Pull-to-refresh** gated on real top-of-scroll detection (`scroll.js`, shadow-piercing).
- **Smart keyboard focus rescue (`focus.js`)** — handles programmatic/click-mediated editor focus and blocks resize-loop self-blurs while IME opens.
- **Back-bounce protection** — skips redirect pages on Back while clearing the bounce window on genuine link taps.
- **Renderer crash recovery** (`onRenderProcessGone` reloads the tab cleanly).
- **QR code scanner** (via `+` menu / Quick Actions).

## Floating Pill ("Island") & Gestures
- **One UI 9.5 live pill** (`ui/Island.kt`) — morphs between `IDLE`, `MINI` (reading), `MEDIA`, `DOWNLOAD`, `FLASH`, `ASK`, `FIND`, `ADDRESS`, `SHIELD`, and `ACTIONS` faces with spring animations and API 31+ background blur.
- **Single dual-function nav chevron** — tap or swipe left for Back; swipe right or hold (when forward history exists) for Forward, with haptic tick and directional dart animation.
- **Tab-swipe gestures & liquid jelly feedback** — swipe pill sideways to switch tabs within the active Space; subtle `(` `)` brackets hint at neighbors in their site color. While actively dragging in any direction, the pill responds with a live `24×6` `drawBitmapMesh` jelly warp through an AA capsule-masked `RenderNode` with directional blur (API 31+, blur-free fallback on API 26–30), rubber-band resistance, volume-preserving squash/stretch, liquid neck lag on the `+` drop, and bracket stretch, then springs back cleanly at rest.
- **Swipe down to Read Later** — saves current page to the Read Later shelf/widget.
- **Quick Actions grid** — hold pill for customizable, most-used-first actions (Bookmark, Pin, Desktop, Reader, Share, Copy, Find, Translate, Save PDF, Shield, User client, Move space, Extensions, Reload, Forward, New tab, Incognito, Bookmarks, History, Downloads, Passwords, Settings).
- **Floating `+` water-drop button** — metaball drop emerging from the pill (`tap` = new tab with circular reveal; `hold` = Incognito / QR menu).
- **Deferred pill color transition** — keeps the previous page's color while loading and smoothly cross-fades (`260ms`) once the new page paints its first visible frame (`onPageCommitVisible` / `readPageInfo`).
- **Funky pill flashes** — pill feedback messages rendered in `Kit.FUNKY` (Unbounded).
- **Bottom-bar settle mode** — detects flush bottom bars/inputs and lifts web content above the pill (with per-site override).
- **Shrink while reading** — collapses into a compact reading capsule with progress fill while scrolling down.
- **Space indicator dot** — colored dot on the pill tile when browsing in a non-default Space (with pop spring on switch).
- **Swipe-up-and-hold Space fan** (`ui/SpaceFanOverlay.kt`) — quick flick opens Wallet; pulling up past a `72dp` detent (or pausing `150ms` past `30dp`) blooms Space orbs from the finger (uppercase initial + isolated shield badge, arc clamped inside screen edges) to switch Spaces, or a single **`+` New Space** orb when only the default Space exists; releasing on empty space cancels, and a fast flick still opens Wallet.
- **Versioned Gesture Guide overlay** (`GestureGuide.kt`, `ui/GestureGuideOverlay.kt`) — zero-asset Canvas spotlight + animated thumb trail anchored to the real pill (`PILL`, `CHEVRON`, `PLUS`). Fresh installs get the full 8-step tour (replacing the old static intro sheet); upgrading users only see new unseen gestures after *What's new* closes. Skipping/Back marks the current queue seen; replay anytime via **Settings → Gesture guide**.

## Tabs, Wallet Deck & Spaces
- **Wallet-style stacked tab deck** (`ui/Wallet.kt`) — drag-to-reorder, swipe-to-close, undoable Space-scoped Close All, Read Later shelf, live thumbnails (`Thumbs.kt`), and playing indicator.
- **Tab persistence & smart sleeping** — restores tabs across restarts (with 7-day stale-tab tidy prompt); keeps at most 5 live WebViews (3/2 on lower-RAM/low-memory devices) and trims on `onTrimMemory`.
- **Pinned tabs** — stay at the front of their Space and survive Close All.
- **Spaces (workspaces)** (`Spaces.kt`) — named, color-accented tab groups with locked permanent `OSIRIS` default Space, creation-time-only optional session isolation via WebView `ProfileStore`, Manage/Create/Edit/Delete sheets, Move-to-Space quick action & link menu, Space-scoped History filter bar (`Db` v3→v4), Space-scoped `sessionHttp` / SSL bypass keys, Space-scoped downloads/XHR cookies, and resilient `JsonMini` number parsing.
- **Standalone Web Apps (PWAs / "Add to Home")** (`WebApps.kt`, `WebAppActivity.kt`, `WebViewSetup.kt`) — installs `https://` (or loopback `http://`) web apps via `ShortcutManager` with Web App Manifest parsing (including `background_color` for instant branded launch splash), SVG-free adaptive safe-zone icons, same-origin `start_url`/`scope` enforcement with normalized path traversal protection (`%2f`/`%5c`/`%2e` rejected), re-install deduplication (`startUrl` + `spaceId`), Space-bound `ProfileStore` sessions (remapped to `OSIRIS` on Space delete), separate Recents cards (`documentLaunchMode="intoExisting"`), offline `LOAD_CACHE_ELSE_NETWORK` fallback, out-of-scope top banner, OAuth popup overlay WebView (cleaned up on renderer crash), auto-fading `⋯` menu chip (with **Find in page**), tamper-proof in-memory "Open in OSIRIS" handoff (`OsirisHandoff`), **Settings → Web apps** manager (cached app icon, launch, re-pin, trailing trash icon morphing into inline two-tap `Confirm` pill with `3s` auto-revert and `disableShortcuts`), and OSIRIS adblock/userscripts/downloads/owner-scoped media support.
- **Incognito mode** — separate `incognito` `ProfileStore` profile (when `MULTI_PROFILE` is supported), dark pill/cards, no history/thumbnails/lock-screen media, in-memory-only HTTP fallback & extension storage, automatic profile wipe when the last incognito tab/peek closes (using `allProfileNames` check + retry).
- **Link Peek** (`ui/Peek.kt`) — floating card preview for links with Copy, Share, Incognito, App, and Download chips; pill takeover gestures (tap/swipe up = promote to tab, down = dismiss, sideways = open in background).

## Media, Lock Screen & PiP
- **Background & lock-screen playback** (`MediaService.kt`, `media.js`) — foreground `mediaPlayback` service with owner-scoped action dispatch (`ownerAction ?: onAction`), `PARTIAL_WAKE_LOCK` while playing, muted-autoplay filtering, `window`-phase `visibilitychange` / `blur` / `freeze` suppression, `onPause()` media hold, and `WebView.onWindowVisibilityChanged(VISIBLE)` keep-alive while actively playing (without stealing WebView's internal audio focus).
- **Native media notification & seekbar for all media** — `MediaMetadata` duration + `512px` artwork (`METADATA_KEY_ART` & `METADATA_KEY_ALBUM_ART`), `ACTION_SEEK_TO`, live position & playback rate, Play/Pause/Prev/Next controls, and One UI lock-screen Now Bar / waveform seekbar (livestreams hide seekbar cleanly).
- **Smart Picture-in-Picture (PiP)** — video tabs pop out on Home/app-switch with live Play/Pause `RemoteAction` and clean `object-fit:contain` framing; audio/music sites (`music.youtube.com`, `open.spotify.com`, `soundcloud.com`, `music.apple.com`, `tidal.com`, `music.amazon.com`) and locked screens stay in background audio mode instead of forcing PiP.

## Documents, Reader & Site Controls
- **Inline PDF viewer** (`ui/PdfViewer.kt`) — zero-dependency Android `PdfRenderer` viewer with lazy off-thread rendering (height `<= 4096`, `<= 8M` pixels, eager ratio probe capped at first 50 pages), vertical scroll (with pull-to-refresh disabled), pinch-to-zoom, tappable page counter (`1 / N`) to jump to any page, native **API 35+ text search** (`PdfRenderer.Page.searchText()` with match highlight overlay), and Save / Share / Open-in-app actions. Opens non-attachment PDF links inline (bounded 64 MB, temp files wiped on close/cold start), falls back cleanly from Downloads, and registers Android `Open with` (`ACTION_VIEW`, `application/pdf`).
- **Inline Markdown viewer** (`Markdown.kt`) — zero-dependency, XSS-safe Markdown → themed HTML renderer (strict `<meta http-equiv="Content-Security-Policy">`, `http:`/`https:`-only images, headings, bold/italic/strikethrough with emphasis-safe URL/alt stashing, inline & fenced code, blockquotes, lists & task checkboxes, GFM tables, safe links, bundled Inter/Unbounded fonts, Black/White/Paper theme parity). Opens `.md` / `.markdown` / `text/markdown` files from Android `Open with`, Downloads, and web links.
- **Reader mode** (`assets/reader.js`) — clean article extraction (strict-CSP safe via `adoptedStyleSheets`) with estimated reading time.
- **Save page as PDF** via Android `PrintManager`.
- **Desktop mode & User Client presets** (`UserClient.kt`) — Default Android Chrome, Windows Chrome, macOS Safari, Linux Chrome, iPhone Safari, Firefox, and Custom UA with `Sec-CH-UA` Client Hints. UA preset and desktop viewport are independent — picking a desktop-OS client (Windows/macOS/Linux/Firefox) no longer forces desktop mode; the per-site Desktop toggle alone controls viewport width (sole exception: the Default preset + Desktop ON sends a desktop Chrome UA so UA-sniffing sites serve their desktop pages). Canonical `siteKey(host)` keeps desktop mode active across subdomains (e.g. `*.vercel.com`) while isolating multi-tenant hosts (`*.vercel.app`, `*.github.io`), inherits desktop UA on `target="_blank"` windows, and re-enforces viewport width on SPA navigations.
- **Per-site text zoom** (50%–300% stepper in Quick Actions).
- **Translate** current page via Google Translate in the chosen/device language.

## Privacy, Security & Adblock
- **Rust `adblock-rust` JNI engine** (`rust/adblock-jni/`, `adblock/Adblock.kt`, `adblock/Lists.kt`) — EasyList, EasyPrivacy, uBO filters/privacy/unbreak/quick/badware/annoyances/cookies, AdGuard Mobile Ads, AdGuard Popups, PGL, and EasyList Cookie, with cached compiled engine (`engine-v5.dat`), `0L` rebuild guard (keeps active engine on failure), `Referer`-aware iframe `$third-party` source matching, lookahead-free `!#if env_safari` regex fallback (recovering ~109 uBO regex rules that Rust's `regex` crate otherwise drops), cross-site `"other" → "script"` re-check for extensionless scripts where WebView strips `Sec-Fetch-Dest`, HTTP `403 Blocked` aborts for plain blocks (keeping `200 OK` only for `$redirect=` stubs), and scheduled updates.
- **Popunder / popup-tab blocking** (`adblock/PopupBlocker.kt`, `BrowserActivity.kt`, `WebAppActivity.kt`) — pure-Kotlin `$popup` rule matcher compiled from EasyList/uBO/AdGuard (~2,900+ rules cached in `popups-v1.txt`, supporting `third-party`, `strict3p`, `domain=`/`from=`, `to=` incl. bare TLDs, wildcards, and `@@` exceptions; skips unknown modifiers and unanchored `*` wildcards fail-safe), combined with `$document`/`$all`/cross-site ad-domain checks, `onCreateWindow` `SRC_ANCHOR_TYPE` `hitTestResult` pre-blocking, cleanup on commit/finish/error, and click-hijack redirection (sending hijacked `<a target="_blank">` taps straight to the intended link instead of ad popunders).
- **Cosmetic filtering, procedural filters & scriptlets** (`assets/cosmetic.js`, `assets/adblock-resources.json`) — hides ads, runs trusted uBO scriptlets/redirect stubs, re-applies overwritten `:style()` declarations via `setProperty()`, keeps `firstAsk` fast while easing later mutation/procedural cadence mid-scroll, and persists strict-CSP origins (LRU-capped at 64) for `document_start` scriptlet injection.
- **Per-site Shield panel** — live blocked count, lifetime total, filter list status, per-site toggle, and manual list update.
- **Third-party cookie blocking** (per-profile `CookieManager`, enabled by default).
- **HTTPS-first with automatic HTTP fallback** — upgrades `http://` → `https://`, remembers permanent HTTP-only hosts (normal mode), keeps session-only fallbacks scoped by Space/Incognito.
- **Main-frame SSL error handling** — cancels bad subresource certs silently; shows themed "Not safe" page + session-only, cert-pinned "Proceed anyway" prompt on genuine main-frame errors.
- **Hardened internal bridges** — random per-launch names deleted from `window` at `document_start`; bounded reads/streams across `Updater`, `Downloads`, `EngineIcons`, and `Suggestions`; bounded extension RPC pool; Origin/Referer validation on virtual `@resource` serving.
- **Site permissions & Passkeys** — camera, microphone, geolocation, and WebAuthn passkeys (guarded by `CREDENTIAL_MANAGER_SET_ORIGIN`).
- **Passwords sheet** (`Passwords.kt`) for quick access to Android autofill/saved credentials.
- **Tracking parameter stripping** (`UrlUtil.clean`) on shared/copied links.

## Downloads, History, Bookmarks & Home
- **Downloads manager & shelf** (`Downloads.kt`, `ui/DownloadsScreen.kt`) — system `DownloadManager` + chunked `blob:` (256 MB cap) + bounded `data:` (25 MB cap) saves with pill progress ring, retry, share/delete, profile-scoped cookies, lifecycle-safe `destroy()` cleanup, and inline PDF/Markdown opening.
- **History & Bookmarks** (`ui/ListScreen.kt`, `data/Db.kt`) — tree-linked history with Space filter chips (`All | <Spaces>`), bookmarks, and HTML import/export.
- **Minimal Home screen** (`assets/home.html`) — 3 switchable clock styles + date, optional favourite site tiles (up to 6), and opt-in swipeable widgets (`Ads crushed`, `Moon tonight`, `Sticky note`, `Jump back in`, `Read later`).

## Extensions (Experimental, Tier 1 Only)
- **Pin to toolbar** — a pinned extension shows its icon (with badge) in a round button beside the pill; tap opens its popup (or fires `action.onClicked`); at most three show, the rest sit behind a `+N` overflow list. Master switch off / disabled / not allowed in Incognito hides the icon.
- **MV2 webRequest extras** — `webRequest.ResourceType` enum, Firefox `browser.publicSuffix` (`getDomain`/`isPublicSuffix`/`getPublicSuffix` over a compact embedded suffix list), and `webRequest.filterResponseData` StreamFilter (host fetches via the fetch-proxy path and pipes the body through the extension in chunks; GET/HEAD and size-capped, onerror + unfiltered original otherwise).
- **User-script messaging** — scripts registered via `chrome.userScripts` (USER_SCRIPT world) message the background through `runtime.onUserScriptMessage` / `runtime.onUserScriptConnect` with sender tab/url and sendResponse/Promise replies; ordinary content scripts keep using `runtime.onMessage` / `runtime.onConnect`.
- **Userscripts (`.user.js`) & Userstyles (`.user.css`)** (`ext/`, `ui/ExtUi.kt`, `ui/ExtStoreScreen.kt`) — opt-in gate in Settings; store browser (with lifecycle-safe async callbacks), URL/file import, `@connect` consent prompts, null-prototype RPC payloads/maps, strict JSON storage validation (`isValidJsonValue()`), Incognito storage separation, and Stylus compilation. *(Tier 2 WebExtensions were removed.)*

## Appearance, Settings & Updates
- **3 full themes** — **Black**, **White**, and **Paper** (with Paper CSS injection, `Kit.kt` theme tokens, readable white text on Incognito Wallet cards, and bundled Unbounded / Bricolage Grotesque / DM Serif Italic / Inter fonts).
- **Live Dark pages, Lift page above pill & Fullscreen mode** — toggle **Dark pages** live on already-open tabs, control the docked bottom strip globally via **Lift page above pill** (applied live, respects per-site overrides; slides on GPU `translationY` with a single WebView resize), hide system bars in Fullscreen, **What's New** sheet (`ui/Changelog.kt`), **Gesture Guide** overlay, and haptic feedback (`ui/Motion.kt`).
- **In-app updater** (`Updater.kt`) — checks GitHub Releases (`JobScheduler` + startup), picks matching ABI or `universal` `.apk`, verifies bounded 64 MB stream, signing certificate, and monotonic `versionCode`, and opens Android installer (disabled in `.dev` builds).
- **Side-by-side dev builds** — debug uses `app.ember.browser.dev` with its own data and `chrome://inspect` remote debugging enabled.
