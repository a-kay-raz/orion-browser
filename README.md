<p align="center">
  <img src="docs/osiris-mark.svg" width="88" alt="OSIRIS">
</p>

<h1 align="center">OSIRIS</h1>
<p align="center">A small Android browser with one control at the bottom of the screen.</p>

---

OSIRIS is about 3 MB. It uses the Android System WebView that is already on your phone and blocks ads with Brave's adblock engine. It has no toolbar. You control it with a single pill at the bottom of the screen, styled after Samsung's One UI live notification pill.

## Using it

<p align="center">
  <img src="docs/demo.gif" width="270" alt="OSIRIS demo">
  <br><a href="docs/demo.mp4">Watch the full demo (MP4, with smooth playback)</a>
</p>


The pill shows the site you're on. Gestures on it:

| Gesture | What it does |
|---|---|
| Tap | Search or type an address |
| Swipe down | Search |
| Swipe left / right | Previous / next tab |
| Swipe up | All tabs, as a stack of cards |
| Hold | Quick actions: a grid of buttons (bookmark, share, reader, translate, text size, settings…) |

The round `+` beside the pill opens a new tab; hold it for an incognito tab.

The `( )` arcs next to the pill appear when there is another tab to swipe to. Each one takes the colour of that tab.

While you read, the pill shrinks and fills with the site's colour as you scroll down the page. It also turns into a media control when something is playing, and shows download progress.

In the tab view, tap a card to open it, swipe it sideways to close it, or hold and drag to reorder.

## Features

- Ad and tracker blocking with [adblock-rust](https://github.com/brave/adblock-rust), using EasyList, EasyPrivacy, Peter Lowe's list and uBlock Origin's filter lists, including uBlock's scriptlets (`##+js(...)`), redirect stubs and procedural rules (`:has-text()`, `:upward()`, `:remove()`…)
- Cookie banners hidden with the uBlock and EasyList cookie lists (can be switched off)
- Reader view, translate (through Google Translate) and text size per site, from the quick actions
- HTTPS first: sites that link with http:// open securely when they can
- Dark pages: bright sites are darkened when the phone is in dark mode (optional)
- Tabs you haven't used lately are put to sleep to save memory, and wake with their history
- Incognito tabs that keep their cookies and storage separate and clear them when the last one closes
- A plain home screen, with optional widgets in Settings → Home screen widgets (clock and sky, your most visited sites, open tabs, blocking stats, moon phase, a note)
- Bookmarks and history, with import and export in the format Chrome and Firefox use
- Downloads, find in page, desktop mode remembered per site, popup blocking
- Fullscreen video and picture-in-picture
- Google, DuckDuckGo, Brave Search, Bing, Startpage or a custom search engine
- Passkeys, where Android allows them for third-party browsers

There are no accounts and no sync.

Icons are from [Lucide](https://lucide.dev) (ISC). The home clock uses Unbounded, Fredoka and Bricolage Grotesque (SIL Open Font License, licences in `app/src/main/assets/fonts/`).

uBlock Origin's scriptlets and redirect resources (`app/src/main/assets/adblock-resources.json`) are © Raymond Hill and contributors, GPLv3, generated from [uBlock Origin](https://github.com/gorhill/uBlock) by `tools/gen-resources.mjs`.

## Install

Download the APK from [Releases](../../releases):

- `orion-arm64-v8a.apk` works on almost every phone from the last several years
- `orion-armeabi-v7a.apk` is for older 32-bit phones
- `orion-universal.apk` works on anything but is larger

You need Android 8 or newer. Android will ask you to allow installing apps from this source.

## Building

You need JDK 17, the Android SDK (platform 35) and Rust with the Android targets and NDK.
Gradle itself is pinned by the checked-in wrapper (8.9, for AGP 8.7.3) — no separate install needed.

```sh
./build-rust.sh          # builds the adblock library into app/src/main/jniLibs
./gradlew assembleRelease   # APKs end up in app/build/outputs/apk/release/
# or, on a PC, both steps at once (debug: ./build.sh debug):
./build.sh
```

`build-rust.sh` finds the NDK under `~/Android/Sdk/ndk` (or `$ANDROID_NDK_HOME`). On the
author's phone `./build.sh` instead runs inside Alpine (see `AGENTS.md`).

OSIRIS was written and built on an Android phone, inside Alpine Linux. `AGENTS.md` has the notes for that setup.

## Layout

```
app/src/main/java/app/ember/browser/
  BrowserActivity.kt   tabs, WebView setup, everything the browser does
  ui/Island.kt         the pill and its states
  ui/Wallet.kt         the tab cards
  adblock/             JNI bridge to the Rust engine
  data/                history, bookmarks, settings
app/src/main/assets/
  home.html            home screen and widgets
  cosmetic.js          hides ad elements, runs scriptlets and procedural rules
  reader.js            reader view
tools/gen-resources.mjs  builds uBlock's scriptlets into adblock-resources.json
rust/adblock-jni/      adblock-rust exposed through JNI
```

The package name is still `app.ember.browser` because the project started under the name Ember. Keeping it lets new versions install over old ones.

---

<sub>Ad blocking by adblock-rust (MPL-2.0). Filter lists belong to their authors.</sub>
