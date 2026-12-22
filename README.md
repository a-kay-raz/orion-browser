<p align="center">
  <img src="docs/osiris-mark.svg" width="88" alt="OSIRIS">
</p>

<h1 align="center">OSIRIS</h1>
<p align="center">A fast, minimal Android browser controlled by a single pill at the bottom of the screen.</p>

<p align="center">
  <a href="../../releases"><img src="https://img.shields.io/badge/Android-8.0%2B-111113?style=flat-square" alt="Android 8.0+"></a>
  <img src="https://img.shields.io/badge/Adblock-adblock--rust-orange?style=flat-square" alt="adblock-rust">
  <img src="https://img.shields.io/badge/Themes-Black%20%C2%B7%20White%20%C2%B7%20Paper-6E8BFF?style=flat-square" alt="Themes">
  <img src="https://img.shields.io/badge/Accounts-None-2FBF71?style=flat-square" alt="No accounts">
</p>

---

OSIRIS runs on your phone's Android System WebView, blocks ads and trackers natively with Brave's Rust adblock engine, and replaces traditional toolbars with one floating capsule (**the pill**) styled for effortless one-handed use.

No accounts. No sync. No bloat.

## Demo

<p align="center">
  <img src="docs/demo.gif" width="270" alt="OSIRIS demo">
  <br><a href="docs/demo.mp4">Watch the full demo (MP4)</a>
</p>

## One Pill, Every Control

The pill sits in thumb reach and adapts to whatever you're doing: idle title, search & address bar, reading progress bar, media controls, download ring, permission/SSL prompts, and find-in-page.

| Gesture | What it does |
|---|---|
| **Tap** | Search or enter an address |
| **Swipe down** | Save the current page to Read later (or search on Home) |
| **Swipe left / right** | Switch to previous / next tab |
| **Swipe up** | Open all tabs as a stacked card deck (**Wallet**) |
| **Swipe up & hold** | Open the **Space fan** — drag onto a Space orb to move the current tab or switch Spaces |
| **Hold** | Quick actions: bookmark, share, reader, translate, text size, pin, PDF, add to Home, move space, shield, settings… |

- The round **`+`** beside the pill opens a new tab; hold it for an **Incognito** tab.
- The **`( )`** arcs on either side appear when neighboring tabs exist, tinted to each tab's color.
- **Smart site-colored bottom strip:** On normal pages and big modals, the pill floats edge-to-edge over the page with no bar behind it. Only when a compact site toolbar or chat input would be covered does a sleek `60dp` strip appear in the site's bottom background color, keeping those controls unobstructed.

## Features

### Tabs, Navigation & Reading
- **Wallet tab deck:** Stacked cards tinted by each site's color, with smooth pill-to-card animation, pull-to-spread, swipe-to-close, long-press drag reorder, Space-scoped close-all, tab pinning (swipe-protected), and a dedicated **Saved** read-later shelf.
- **Spaces (workspaces):** Organize tabs into named, color-accented Spaces with a locked **OSIRIS** default, optional per-Space cookie/session isolation (`ProfileStore`), a Space filter bar in History, and the swipe-up-and-hold Space fan.
- **Standalone Web Apps (PWAs):** Install `https://` sites to your Home screen with Web App Manifest parsing, adaptive safe-zone icons, separate Recents cards, Space-bound sessions, OAuth popup support, and a **Settings → Web apps** manager (launch, re-pin, inline two-tap delete).
- **Built-in PDF & Markdown viewers:** Open PDFs inline via `PdfRenderer` (lazy zoom & paging) and view `.md` files safely with a strict CSP and Black, White, or Paper theme parity — including from Android **Open with**.
- **Peek link previews:** Preview links in a bottom-anchored floating sheet with one-tap open in tab, open in Incognito, share, and drag-to-dismiss.
- **Smart tab sleeping:** Idle tabs sleep to save RAM and restore with back/forward history intact.
- **Three crafted themes:** **Black**, **White**, and **Paper** (textured grain, vignette, and serif book typography), plus optional **Dark pages** and **Full screen** modes.
- **Theme-aware Reader view:** Distraction-free reading that matches Black, White, or Paper with unified serif headings, plus Google Translate and per-site text zoom.
- **Home screen & widgets:** 7 animated clock styles with sky-gradient colors, favorite site arc, and optional swipeable widgets (ads crushed, moon phase, sticky note with checklists, jump back in, read later).

### Browsing & Power Tools
- **User client switcher:** Built-in browser presets or custom User-Agent with Client Hints, desktop mode remembered per site, and improved web-app compatibility.
- **Bookmarks & History:** One-handed bottom search bar with clear button, tree-structured history, and Chrome/Firefox HTML import & export (`osiris-bookmarks.html`).
- **Downloads & Media:** Built-in Downloads shelf with progress cards and image previews, background audio/video playback, fullscreen video, and Picture-in-Picture (Android 12–15 safe lifecycle).
- **Search engines:** Google, DuckDuckGo, Brave Search, Bing, Startpage, or a validated custom `https://…%s` search URL.
- **Built-in updates & changelog:** Checks GitHub Releases (with HTTPS, optional SHA-256 digest, and signing-certificate verification) and shows a **"What's new"** sheet after updates (also accessible in **Settings → Updates**).
- **Passkeys & QR scanner:** System passkey support where Android permits third-party browsers, plus a built-in QR scanner with strict scheme validation.

### Privacy & Security
- **Native ad & tracker blocking:** Powered by [adblock-rust](https://github.com/brave/adblock-rust) via JNI (panic/exception-hardened) with EasyList, EasyPrivacy, Peter Lowe's list, uBlock Origin filters, scriptlets (`##+js(...)`), redirect stubs, and procedural rules.
- **Cookie banner hiding:** Optional uBlock & EasyList cookie rules.
- **Stronger Incognito isolation:** Separate WebView cookie profile (where supported), mode-scoped SSL exceptions, permissions, and extension session storage, plus no history or preview leaks.
- **HTTPS first:** Upgrades `http://` links when possible, falling back gracefully on sites without working HTTPS (only remembered outside Incognito).
- **Hardened internals:** Strict URL/QR/store scheme validation, bounded stream readers, WAL-safe SQLite transactions, and atomic filter-list writes.

### Extensions *(Experimental)*
OSIRIS includes an experimental extension runtime supporting userscripts (`.user.js`) and userstyles (`.user.css` with Stylus & `@-moz-document`) with a unified 4-store browser (Greasy Fork, UserStyles, OpenUserJS, GitHub).

Because extension support is still actively evolving, the Extensions store sits behind a **"Not Baked"** screen with a quick toggle when you want to experiment.

## Install

Download the APK from [Releases](../../releases):

- **`arm64-v8a`** — recommended for almost every modern Android phone
- **`armeabi-v7a`** — for older 32-bit phones
- **`universal`** — works on any ABI (larger file)

Requires **Android 8.0 (API 26)** or newer.

> Dev builds use `app.ember.browser.dev` (`-dev` suffix), so they install side-by-side with release builds without overwriting your data.

## Building from Source

You need **JDK 17**, **Android SDK (Platform 35)**, **NDK**, and **Rust** with Android targets. Gradle (`8.9` / AGP `8.7.3`) is included via the wrapper.

```sh
# 1. Build the native Rust adblock library into app/src/main/jniLibs/
./build-rust.sh

# 2. Build debug APKs (app/build/outputs/apk/debug/)
./gradlew assembleDebug

# 3. Build release APKs (app/build/outputs/apk/release/)
./gradlew assembleRelease
```

`build-rust.sh` locates the NDK under `$ANDROID_NDK_HOME` or `~/Android/Sdk/ndk`. You can also run `./build.sh` (or `./build.sh debug`) to run both steps together. See [AGENTS.md](AGENTS.md) for the phone-based Alpine Linux build workflow.

### Release signing

Release builds fail fast if signing credentials aren't configured. Provide them via `keystore.properties` (git-ignored), `~/.gradle/gradle.properties`, or environment variables:

```properties
orionKeystore=/path/to/release.keystore
orionStorePassword=...
orionKeyAlias=...
orionKeyPassword=...
```

*(Environment variable equivalents: `ORION_KEYSTORE`, `ORION_STORE_PASSWORD`, `ORION_KEY_ALIAS`, `ORION_KEY_PASSWORD`.)*

## Project Layout

```text
app/src/main/java/app/ember/browser/
  BrowserActivity.kt     tabs, WebView lifecycle, gestures, bottom strip, updates
  WebAppActivity.kt      standalone chromeless PWA host (own Recents task)
  WebViewSetup.kt        shared WebView hardening, redirect-safe fetchers & icons
  Spaces.kt              workspaces model, profile scoping & JSON persistence
  WebApps.kt             PWA manifest parser, scope matcher & icon selection
  Markdown.kt            strict-CSP Markdown-to-HTML renderer
  UserClient.kt          browser presets, custom User-Agent & Client Hints
  Downloads.kt           download manager, notifications & safe file naming
  MediaService.kt        background playback, seekbar & Picture-in-Picture
  Updater.kt             GitHub Releases checker, digest & cert verifier
  adblock/               JNI bridge to adblock-rust
  data/                  SQLite DB (WAL), bookmarks, history & preferences
  ext/                   experimental userscript & userstyle runtime
  ui/
    Island.kt            the bottom pill and all its morphing faces
    SpaceFanOverlay.kt   swipe-up-and-hold Space orb fan
    Wallet.kt            stacked tab cards, pinning, Spaces & saved shelf
    Peek.kt              floating link preview sheet
    PdfViewer.kt         inline PdfRenderer viewer with zoom & paging
    Changelog.kt         categorized "What's new" update sheet
    ExtStoreScreen.kt    4-store extension browser & Not Baked gate
    SettingsScreen.kt    grouped One UI-style settings
    ListScreen.kt        bookmarks & tree history
    DownloadsScreen.kt   downloads grid with image previews
    Kit.kt               shared typography, colors, sheets & Paper grain
    FunkyText.kt         animated Unbounded pill titles
    CardArt.kt           per-site glowing card artwork
    Widgets.kt           FavView, RingView, FillView, TopCropImageView
app/src/main/assets/
  home.html              new-tab clock, widgets & favorites arc
  scroll.js              scroll-top & compact bottom-bar detection/coloring
  cosmetic.js            element hiding, scriptlets & procedural rules
  reader.js              theme-aware reader view
  paper.js               paper-theme website styling
  media.js / focus.js    playback & keyboard focus helpers
rust/adblock-jni/        adblock-rust exposed via hardened JNI
tools/gen-resources.mjs  builds uBlock scriptlets into adblock-resources.json
```

The package ID remains `app.ember.browser` (from the project's original name, Ember) so updates install cleanly over existing versions.

## Credits & Licenses

- Ad blocking engine: [adblock-rust](https://github.com/brave/adblock-rust) (MPL-2.0). Filter lists belong to their respective authors.
- uBlock Origin scriptlets & redirect resources (`app/src/main/assets/adblock-resources.json`): © Raymond Hill and contributors, GPLv3, generated from [uBlock Origin](https://github.com/gorhill/uBlock) via `tools/gen-resources.mjs`.
- Icons: [Lucide](https://lucide.dev) (ISC).
- Fonts: Inter, Unbounded, Fredoka, Bricolage Grotesque, Monoton, DM Serif Display/Italic, Major Mono Display, Shrikhand (SIL Open Font License, licenses in `app/src/main/assets/fonts/`).
