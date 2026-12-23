<div align="center">

<a href="docs/osiris-mark.svg"> <img src="docs/osiris-mark.svg" alt="OSIRIS" width="128" /> </a>

# OSIRIS

**Fast. Smooth. Snappy. One floating pill. Zero bloat.**

A **~4.8 MB** Android browser built with plain Android Views, Brave's native Rust adblock engine, isolated Spaces, standalone PWAs, and effortless one-handed gestures.  
**No accounts. No sync. No telemetry.**

<p> <a href="https://github.com/gouravraghuwanshi/osiris-browser/releases"> <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android 8.0+" /> </a> <a href="https://github.com/gouravraghuwanshi/osiris-browser/releases"> <img src="https://img.shields.io/badge/ARM64_APK-~4.8_MB-111111?style=for-the-badge" alt="ARM64 APK ~4.8 MB" /> </a> <a href="https://github.com/brave/adblock-rust"> <img src="https://img.shields.io/badge/Engine-adblock--rust-FB542B?style=for-the-badge&logo=rust&logoColor=white" alt="adblock-rust" /> </a> <a href="https://www.reddit.com/r/OsirisBrowser/"> <img src="https://img.shields.io/badge/Community-r%2FOsirisBrowser-FF4500?style=for-the-badge&logo=reddit&logoColor=white" alt="r/OsirisBrowser" /> </a> </p>

<br />

<a href="docs/demo.mp4"> <img src="docs/demo.gif" alt="OSIRIS Demo" width="270" /> </a>

**[Watch the full demo (MP4)](docs/demo.mp4)** · **[Download Latest APK](https://github.com/gouravraghuwanshi/osiris-browser/releases)** · **[Full Feature Matrix](docs/FEATURES.md)**

</div>

---

## Why OSIRIS Feels Instant

Most mobile browsers bundle a 150 MB Chromium fork, Compose/Material overhead, shopping promos, and multi-bar chrome. OSIRIS takes the opposite path:

* **Plain Android Views & Spring Physics:** Zero Compose, zero AppCompat, zero Material libraries—every transition uses tuned spring physics, tactile haptics, and API 31+ native blur.
* **Smart Tab Sleeping:** Keeps at most 5 live WebViews in memory (scaling down to 3 or 2 on lower-RAM devices) and trims cleanly on `onTrimMemory`, restoring tabs with full back/forward history intact.
* **Deferred Visual Polish:** Keeps the previous page's color while loading and cross-fades the pill in `260ms` on first visible paint (`onPageCommitVisible`)—no jarring flashes, even on Black theme.
* **Native Rust Core:** Ad and tracker blocking runs in compiled Rust via hardened JNI, not slow JavaScript regex loops.

---

## Ad-Free Media: Screen-Off Audio & Picture-in-Picture

OSIRIS turns the web versions of your favorite media apps into fast, ad-free experiences—with **background playback when your screen is locked**, **smart Picture-in-Picture (PiP)**, and a **native lock-screen seekbar & Now Bar** with 512px artwork.

<table> <tr> <td align="center" valign="top" width="33%"> <img src="https://img.shields.io/badge/YouTube-Ad--Free_%2B_PiP-FF0000?style=for-the-badge&logo=youtube&logoColor=white" alt="YouTube" /><br /><br /> <strong>Watch &amp; Listen Without Interruptions</strong><br /><br /> • Blocks video, banner &amp; tracker ads natively via Rust + uBO scriptlets<br /> • <strong>Screen-off audio:</strong> keeps playing with your screen locked<br /> • <strong>Smart PiP pop-out:</strong> floats automatically when switching apps with live Play/Pause controls<br /> • Full lock-screen seekbar, duration &amp; thumbnail artwork </td> <td align="center" valign="top" width="33%"> <img src="https://img.shields.io/badge/YouTube_Music-Screen--Off_Audio-E50914?style=for-the-badge&logo=youtubemusic&logoColor=white" alt="YouTube Music" /><br /><br /> <strong>Pure Background Music Streaming</strong><br /><br /> • Ad-free playback powered by native Rust filters &amp; redirect stubs<br /> • <strong>Audio-first detection:</strong> stays in background audio instead of forcing PiP<br /> • Lock-screen Play / Pause / Prev / Next &amp; live waveform seekbar<br /> • Pin to Home screen as a <strong>standalone PWA</strong> with its own Recents card </td> <td align="center" valign="top" width="33%"> <img src="https://img.shields.io/badge/Spotify_Web-Ad--Free_Playback-1DB954?style=for-the-badge&logo=spotify&logoColor=white" alt="Spotify" /><br /><br /> <strong>Lightweight Web Player, Zero Bloat</strong><br /><br /> • Strips web ads &amp; trackers with EasyList, EasyPrivacy &amp; uBO rules<br /> • <strong>Background &amp; lock-screen playback</strong> with wake-lock &amp; visibility-pause protection<br /> • Native media notification with album art &amp; scrubbable seekbar<br /> • Pair with <strong>Desktop Mode</strong> or install as a dedicated Home-screen PWA </td> </tr> </table>

> Audio-aware background playback also works seamlessly on **SoundCloud**, **Apple Music**, **Tidal**, and **Amazon Music**—keeping music alive in the background without triggering unwanted video PiP.

---

## Native Rust Adblock Engine & Smart Redirects

OSIRIS embeds Brave's **[adblock-rust](https://github.com/brave/adblock-rust)** engine directly via hardened JNI (`rust/adblock-jni/`), giving you desktop-grade content blocking in a ~4.8 MB package:

* **Full Filter Stack:** Ships with **EasyList**, **EasyPrivacy**, **uBlock Origin** (filters, privacy, unbreak, quick-fixes, badware, cookies), **Peter Lowe's list**, and **EasyList Cookie**—compiled into a cached binary engine with scheduled updates.
* **Scriptlets & Redirect Stubs (`adblock-resources.json`):** Instead of just hard-blocking requests (which breaks players and triggers anti-adblock walls), OSIRIS injects trusted uBO **scriptlets (`##+js(...)`)** and **local redirect stubs** that cleanly satisfy ad/analytics calls so pages keep working smoothly.
* **Cosmetic & Procedural Filtering:** Hides leftover ad containers, cookie banners, and sponsored blocks via `cosmetic.js`, with an LRU-cached strict-CSP origin store for `document_start` scriptlet injection.
* **Per-Site Shield Panel:** Tap Shield to view live blocked counts, lifetime totals, filter list health, one-tap per-site toggling, and manual list updates.
* **Anti-Redirect & Clean Links:**
  * **Back-bounce protection** skips redirect traps when you press Back.
  * **Tracking parameter stripping** (`UrlUtil.clean`) cleans copied and shared URLs automatically.
  * **External app guard** prompts before handing off `intent://`, `market://`, or app schemes—supporting `browser_fallback_url` and Play Store fallback without silent hijacks.

---

## One Pill, Every Control

The floating pill (**Island**) stays in natural thumb reach and morphs cleanly between Idle, Reading (mini progress bar), Address/Search, Media, Download Ring, Find-in-Page, Shield, Prompt, and Quick Actions faces.

| Gesture | What it does |
| :--- | :--- |
| **Tap pill** | Search or enter an address (debounced suggestions, `↙` insert arrow, `>` quick commands) |
| **Tap / Swipe left on chevron** | Go Back |
| **Swipe right / Hold chevron** | Go Forward (with haptic tick and dart animation when forward history exists) |
| **Swipe pill left / right** | Switch to previous / next tab in the current Space (site-tinted `( )` neighbor arcs) |
| **Swipe down** | Save current page to **Read Later** (or open search on Home) |
| **Swipe up (flick)** | Open the **Wallet** stacked tab deck |
| **Pull up (past the detent)** | Bloom the **Space Fan** from your finger — slide onto any Space orb to switch Spaces, or release the `+` orb to create one |
| **Hold pill** | Open customizable **Quick Actions** (most-used-first) |
| **Tap / Hold `+` drop** | New tab with circular reveal · Hold for **Incognito** or **QR Scanner** |

* **Smart Bottom-Bar Settle Mode:** Floats edge-to-edge over normal pages; when a site has a fixed bottom toolbar or chat input, OSIRIS detects it and lifts content cleanly with a matching bottom strip (with per-site override).
* **Shrink While Reading:** Collapses into a slim reading capsule with a live scroll-progress bar as you read.

---

## What Makes OSIRIS Unique

### Spaces & Orbital Space Fan

Organize work, research, and personal browsing into **color-accented Spaces**—without turning the UI into a desktop tab tree.

* **Optional Session Isolation:** Create isolated Spaces backed by Android WebView **`ProfileStore`** (`space_<id>`), giving each Space its own separate cookies, logins, downloads, and SSL/HTTP scope.
* **One-Handed Space Fan:** Pull up on the pill past the detent to bloom Space orbs right under your thumb—keep sliding to switch Spaces or create one.
* **Space-Scoped History & Wallet:** Filter History by `All | <Spaces>`, reorder or close tabs per Space, and spot your active Space instantly via the colored corner indicator dot on the pill.

### Standalone Web Apps (PWAs)

Turn any `https://` web app into a first-class Android app via Quick Actions → **Add to Home**:

* **Native Launch Feel:** Parses the site's Web App Manifest (`name`, `start_url`, `scope`, `theme_color`, `background_color`, and adaptive icons) and displays an **instant branded splash screen** while the app shell wakes up.
* **Separate Recents Cards & Space Binding:** Each PWA opens in its own dedicated Android Recents task (`documentLaunchMode="intoExisting"`) and stays bound to the **Space profile** you installed it from.
* **Built for Real Web Apps:** Includes offline cache fallback (`LOAD_CACHE_ELSE_NETWORK`), an unobtrusive out-of-scope banner for external links, an **OAuth popup overlay** so "Sign in with Google" flows don't break, an auto-fading `⋯` menu (with **Find in page** & tamper-proof **Open in OSIRIS** handoff), and full OSIRIS adblock, downloads, media, and userscript support.
* **Clean Management:** Manage, launch, re-pin, or remove installed web apps anytime in **Settings → Web apps** (with clean shortcut disabling).

### Built-In Zero-Bloat PDF & Markdown Viewers

Open documents directly inside OSIRIS—from web links, Downloads, or Android's *"Open with"* menu—with zero external viewer dependencies:

* **Inline PDF Viewer (`PdfViewer.kt`):** Native `PdfRenderer` with bounded off-thread rendering, smooth vertical scrolling, pinch-to-zoom, tappable **Go to page** (`1 / N`) jump sheet, **native Android 15+ text search** with match highlights, and Save / Share / Open-externally actions.
* **Inline Markdown Viewer (`Markdown.kt`):** XSS-safe, strict-CSP Markdown renderer supporting GFM tables, task checklists, fenced code, blockquotes, and bundled Inter/Unbounded typography across all three themes.

### Wallet Tab Deck & Link Peek

* **Wallet (`Wallet.kt`):** Stacked cards tinted by each site's color with live thumbnails, drag-to-reorder, swipe-to-close, pinned tabs (swipe-protected), undoable Close All, and a dedicated **Read Later** shelf.
* **Link Peek (`Peek.kt`):** Preview any link in a floating bottom sheet with Copy, Share, Incognito, Open in Space, App, and Download actions—swipe up to promote to a tab, down to dismiss, or sideways to open in the background.

### Crafted Themes & Minimal Home Screen

* **Black, White, Paper, and Glass:** Full theme parity across every sheet, viewer, and Reader view—**Paper** adds subtle tactile grain, warm ink, serif book typography, and optional Paper CSS styling for websites.
* **Home Screen (`home.html`):** Clean clock with 3 switchable styles, optional favorite site tiles, and opt-in swipeable widgets (*Ads crushed*, *Moon tonight*, *Sticky note*, *Jump back in*, *Read later*).

### Power Tools, Privacy & Extensions

* **Desktop Mode & User Client Switcher:** 7 presets (Android Chrome, Windows Chrome, macOS Safari, Linux Chrome, iPhone Safari, Firefox, Custom UA) with `Sec-CH-UA` Client Hints and canonical `siteKey` persistence across subdomains.
* **Reading & Utilities:** Strict-CSP-safe **Reader mode** with reading time, per-site **Text Zoom (50%–300%)**, one-tap **Google Translate**, **Save page as PDF**, **Passkeys (WebAuthn)**, **Passwords** autofill sheet, **QR scanner**, and Chrome/Firefox **Bookmark HTML import & export**.
* **Hardened Privacy:** Stronger **Incognito** with dedicated `ProfileStore` auto-wipe on last tab close, third-party cookies blocked by default, **HTTPS-first** with automatic fallback, cert-pinned main-frame SSL prompts, and bounded redirect-safe fetches across downloads and viewers.
* **Downloads Manager:** Built-in shelf with progress ring on the pill, chunked `blob:` (256 MB cap) and `data:` (25 MB cap) support, profile-scoped cookies, and inline PDF/Markdown opening.
* **Experimental Extensions:** Opt-in userscript (`.user.js`), userstyle (`.user.css` with Stylus), and WebExtension (`.xpi` / `.crx`) runtime with a unified 6-store browser (*Greasy Fork*, *UserStyles*, *OpenUserJS*, *GitHub*, *Firefox Add-ons*, *Chrome Web Store*), `@connect` consent prompts, and Incognito storage separation.

---

### Extensions *(Experimental)*
OSIRIS includes an experimental extension runtime supporting userscripts (`.user.js`), userstyles (`.user.css` with Stylus & `@-moz-document`), and WebExtension packages (`.xpi` / `.crx`) with `declarativeNetRequest`, background host, and a unified 6-store browser with compatibility ranking.

Because WebExtension support is still actively evolving, the Extensions store sits behind a **"Not Baked"** screen with a quick toggle when you want to experiment.

## Install

Download the APK from **[Releases](https://github.com/gouravraghuwanshi/osiris-browser/releases)**:

| APK Variant | Recommended For |
| :--- | :--- |
| **`app-arm64-v8a-release.apk`** | Almost every modern Android phone *(~4.8 MB — recommended)* |
| **`app-armeabi-v7a-release.apk`** | Older 32-bit Android devices *(~4.0 MB)* |
| **`app-x86_64-release.apk`** | Chromebooks, emulators, and x86_64 tablets *(~4.8 MB)* |
| **`app-universal-release.apk`** | Any ABI in one file *(~9.3 MB)* |

Requires **Android 8.0 (API 26)** or newer.

> Dev builds use package ID `app.ember.browser.dev` (`-dev` suffix), so they install side-by-side with release builds without touching your data.

---

## Building from Source

You need **JDK 17**, **Android SDK (Platform 35)**, **NDK**, and **Rust** with Android targets. Gradle (`8.9` / AGP `8.7.3`) is included via the wrapper.

```bash
# 1. Build the native Rust adblock library into app/src/main/jniLibs/
./build-rust.sh

# 2. Build debug APKs (app/build/outputs/apk/debug/)
./gradlew assembleDebug

# 3. Build signed release APKs (app/build/outputs/apk/release/)
./gradlew assembleRelease
```

You can also run `./build.sh` (or `./build.sh debug` / `./build.sh --skip-rust release`) to run the steps together. See [AGENTS.md](AGENTS.md) for the on-phone Alpine Linux build workflow.

### Release Signing

Release builds fail fast if signing credentials are missing. Provide them via `keystore.properties` (git-ignored), `~/.gradle/gradle.properties`, or environment variables:

```properties
orionKeystore=/path/to/release.keystore
orionStorePassword=...
orionKeyAlias=...
orionKeyPassword=...
```

*(Environment variable equivalents: `ORION_KEYSTORE`, `ORION_STORE_PASSWORD`, `ORION_KEY_ALIAS`, `ORION_KEY_PASSWORD`.)*

---

## Project Layout

```text
app/src/main/java/app/ember/browser/
  BrowserActivity.kt     tabs, WebView lifecycle, gestures, bottom strip & Spaces
  WebAppActivity.kt      standalone PWA host, branded splash, OAuth popups & Find bar
  WebViewSetup.kt        shared WebView hardening, ProfileStore, bounded fetches & handoff
  Spaces.kt              Spaces model, ProfileStore scoping & SpaceFanMath
  WebApps.kt             Web App Manifest parser, scope matching & adaptive icon scoring
  Markdown.kt            zero-dependency, CSP-hardened Markdown → themed HTML renderer
  UserClient.kt          browser presets, custom User-Agent, Client Hints & siteKey
  Downloads.kt           download manager, blob/data saves & profile-scoped cookies
  MediaService.kt        background playback, lock-screen seekbar & PiP controls
  adblock/               JNI bridge to adblock-rust
  data/                  SQLite DB (WAL, v4 Space history), bookmarks, history & preferences
  ext/                   experimental userscript, userstyle & WebExtension runtime
  ui/
    Island.kt            the bottom pill, dual-function chevron & morphing faces
    SpaceFanOverlay.kt   swipe-up-and-hold orbital Space fan overlay
    Wallet.kt            stacked tab cards, pinning, Space strip & Read Later shelf
    Peek.kt              floating link preview & extension popup sheet
    PdfViewer.kt         native PdfRenderer viewer with Go-to-page & API 35+ search
    Changelog.kt         categorized "What's new" update sheet
    ExtStoreScreen.kt    6-store extension browser & Not Baked gate
    SettingsScreen.kt    grouped One UI-style settings & Web apps manager
    ListScreen.kt        bookmarks & Space-filtered tree history
    DownloadsScreen.kt   downloads grid with image previews
    Kit.kt               shared typography, colors, sheets & Paper grain
    Motion.kt            spring physics & haptics
app/src/main/assets/
  home.html              new-tab clock, widgets & favorites
  scroll.js              shadow-piercing scroll-top & compact bottom-bar detection
  cosmetic.js            element hiding, scriptlets & procedural rules
  reader.js              strict-CSP-safe theme-aware reader view
  paper.js               paper-theme website styling
  media.js / focus.js    background playback & keyboard focus helpers
rust/adblock-jni/        adblock-rust exposed via panic-hardened JNI
tools/gen-resources.mjs  builds uBlock scriptlets & redirect stubs into adblock-resources.json
```

*The package ID remains `app.ember.browser` (from the project's original name, Ember) so updates install cleanly over existing versions.*

---

## Community, Credits & Licenses

* **Community:** Join discussions, share scripts, or report bugs on **[r/OsirisBrowser](https://www.reddit.com/r/OsirisBrowser/)** or **[GitHub Issues](https://github.com/gouravraghuwanshi/osiris-browser/issues)**.
* **Ad Blocking Engine:** [adblock-rust](https://github.com/brave/adblock-rust) (MPL-2.0). Filter lists belong to their respective authors.
* **Scriptlets & Redirect Resources:** `app/src/main/assets/adblock-resources.json` — © Raymond Hill and contributors, GPLv3, generated from [uBlock Origin](https://github.com/gorhill/uBlock) via `tools/gen-resources.mjs`.
* **Icons:** [Lucide](https://lucide.dev/) (ISC).
* **Fonts:** Inter, Unbounded, Fredoka, Bricolage Grotesque, Monoton, DM Serif Display/Italic, Major Mono Display, Shrikhand (SIL Open Font License, licenses in `app/src/main/assets/fonts/`).
