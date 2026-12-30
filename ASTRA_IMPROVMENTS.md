# ASTRA_IMPROVMENTS — OSIRIS Browser review

**Reviewed revision:** [81b6319](https://github.com/gouravraghuwanshi/osiris-browser/tree/81b6319) · **Scope:** Android source, [demo](docs/demo.mp4), [README](README.md), [feature matrix](docs/FEATURES.md), [bug tracker](docs/BUGS.md) and [improvement notes](docs/IMPROVEMENTS.md).

**Recommendation: keep the design and spend the next release making everyday browsing dependable.** The floating pill, one-handed navigation, Wallet, Spaces, background media and small APK give OSIRIS a distinctive identity. A responsive address bar, recoverable tab closes and reliable downloads will do more for daily use than another large feature.

This was a static source and demo review, not a physical-device test. **Source observations** describe code at the linked revision. **Tracked issues** come from the project's own notes and need reproduction. **Proposals** are design choices, not confirmed defects. Ratings, effort estimates, performance targets and release numbers are suggestions, not measurements or commitments.

## 1. Overall assessment

| Area | Subjective score | Assessment |
|---|---:|---|
| UI identity | 9/10 | Distinctive and recognizable |
| One-handed usability | 9/10 | A strong reason to choose OSIRIS |
| Feature set | 9/10 | Substantial for the APK size |
| Visual consistency | 7/10 | Secondary screens need refinement |
| Discoverability | 6.5/10 | Useful features are hidden behind gestures |
| Accessibility | 6/10 | Improve large-text layouts and alternatives to gestures |
| Maintainability | 6/10 | Several classes own too many responsibilities |
| Testing infrastructure | 6/10 | Unit tests exist; more journey-level coverage would help |
| Product potential | 9.5/10 | Strong daily-browser potential if core flows are dependable |

## 2. Top ten priorities

**Progress: 10 of 10 implemented on separate branches; none merged into `main`.** Next: **combined integration and physical-device testing**. The findings below describe the original reviewed revision.

| Implementation | Changes | Verification |
|---|---|---|
| [#1 Address bar · `7fca1c8`](https://github.com/gouravraghuwanshi/osiris-browser/commit/7fca1c8) | Separate local and network workers, one database lookup per query, cancellation of obsolete tasks and rejection of stale replies. | Debug Gradle verification passed: 92 JVM tests, including 4 result-merging tests. Verify rapid typing and slow-network behavior on Android. |
| [#2 Background playback · `e69efd6`](https://github.com/gouravraghuwanshi/osiris-browser/commit/e69efd6) | Tabs and PWAs distinguish buffering from pause, freeze progress and keep Pause available during a 60-second recovery window. | Debug Gradle verification passed: 88 JVM tests and 5/5 JavaScript watcher tests. Verify screen-off recovery, wake-lock release and Samsung Now Bar on device. |
| [#3 Download reliability · `396fc25`](https://github.com/gouravraghuwanshi/osiris-browser/commit/396fc25) | Temporary download links get a 30s confirmation window, interrupted transfers clean up, incomplete blobs are not published, and error messages identify the failed stage. | 5/5 JavaScript tests passed with real object URLs and simulated clicks. Android debug compilation and all 88 JVM tests passed on this branch. Verify Flipkart invoices, cancellation and storage failures on device. |
| [#4 Single-tab Undo · `90d466e`](https://github.com/gouravraghuwanshi/osiris-browser/commit/90d466e) | Seven-second Wallet Undo for the latest eligible swipe, with original Space, position and best-effort WebView history. Excludes Incognito and PDFs. | Debug compilation and 95 JVM tests passed, including 7 new tests. Verify actual swipe, timeout, rapid closes, last-tab Home replacement and history restoration on Android. |
| [#5 Suggestion scope · `d0dfd2a`](https://github.com/gouravraghuwanshi/osiris-browser/commit/d0dfd2a) | Shared bookmarks; active-Space history by default; `>allspaces` for one normal address session. No Incognito history or remote suggestions. Each URL retains its latest Space tag. | Debug compilation and 92 JVM tests passed, including four policy tests. Device checks pending for mid-query switches, SQLite results and session reset. |
| [#6 Settings search · `b6c6ca4`](https://github.com/gouravraghuwanshi/osiris-browser/commit/b6c6ca4) | Match labels, values and aliases; jump to highlighted rows. Wrap titles and subtitles independently. | Debug compilation and 92 JVM tests passed (4 new). Device verification pending for keyboard, scrolling and large text. |
| [#7 Switch to tab · `20fafd9`](https://github.com/gouravraghuwanshi/osiris-browser/commit/20fafd9) | Up to three open web tabs matched by title or URL in the current Space and browsing mode. Recheck ID and URL before switching. | Debug compilation and 93 JVM tests passed (5 new). Device verification pending for tap targets, sleeping tabs and late results. |
| [#8 Gesture feedback · `2d131fb`](https://github.com/gouravraghuwanshi/osiris-browser/commit/2d131fb) | Stacked-card Wallet cue, Space fan haptic and retreat cancellation. [Threshold update](https://github.com/gouravraghuwanshi/osiris-browser/commit/31f61a0): pull past 96dp or pause 150ms past 60dp; Wallet unchanged. | Debug compilation and 92 JVM tests passed (4 new). Verify timing, haptics, interruptions, landscape and split-screen on device. |
| [#9 Site controls · `899ffce`](https://github.com/gouravraghuwanshi/osiris-browser/commit/899ffce) | Quick Actions site header opens controls, permission revocation, preference reset and separately confirmed profile-scoped site data deletion. | Debug compilation and 88 existing JVM tests passed. Verify WebView deletion boundaries, reset and Incognito behavior on device. |
| [#10 Accessibility · `b128ed1`](https://github.com/gouravraghuwanshi/osiris-browser/commit/b128ed1) | Tap menu for tabs and Spaces, TalkBack pill actions, wrapping rows, left alignment, contrast, haptics and shared spring controls. | Debug compilation and 88 existing JVM tests passed. Test TalkBack, touch targets, reduced motion, landscape and 200% font scaling on device. |

**Additional feature — [dual navigation](https://github.com/gouravraghuwanshi/osiris-browser/commit/e85a0c1)** (`easy-navigation`, independent of the ten branches). First launch without a saved choice offers Default pill or Easy navigation; Settings → Navigation changes modes later. Easy uses a persistent browsing dock and Wallet shortcuts without replacing the card deck. [Compact dock update](https://github.com/gouravraghuwanshi/osiris-browser/commit/71d2c56): default 42dp bar, 6dp gap, live sizing, configurable tab/history swipes and swipe-up Wallet. 96 JVM tests passed, including eight layout/label and gesture tests. ARM64 debug APK refreshed in `testing apk` with native adblocking and the same signing certificate. Verify onboarding, scrolling, Wallet, rotation, keyboard and accessibility on device. Reconcile with gesture and accessibility changes during integration.

**[V3 unified pill](https://github.com/gouravraghuwanshi/osiris-browser/commit/11cbf94)** (`unified-pill`, supersedes the V2 choice on this branch only). Settings → Customize pill adds five layouts, configurable browser and Wallet buttons, independent swipe/hold actions, live preview, opt-out stretching, reading and motion controls. 100 navtest JVM tests passed. Signed ARM64 test APK in `testing apk` uses the V2 navtest package and certificate. Device checks pending for migration, gestures, settings, Wallet and narrow screens. Reordering uses move commands rather than dragging.

**[V4 compact droplet](https://github.com/gouravraghuwanshi/osiris-browser/commit/878d605)** — `unified-pill` now defaults to compact width and a separate +, clears touch feedback before stretch capture and supports dragging shortcut rows onto the preview. Includes #3 download changes plus HTTP callback fallback, GitHub attachment handling and duplicate naming. 104 JVM and 5 JS tests passed. ARM64 navtest APK in `testing apk`. Check GitHub downloads, droplet, swipe visuals and drag placement on device.

**[Unified pill RC1](https://github.com/gouravraghuwanshi/osiris-browser/commit/d81c1f1)** — `rc/unified-pill` contains the V4 source without APK history. Pre-merge backup: `backup/pre-unified-5709f6f`. Android 8 theme and text compatibility corrected; certificate exceptions require a fingerprint. Debug and Navtest each passed the same 104 JVM tests; download JS 5/5; Navtest lint 0 errors, 123 warnings. [ARM64 test APK](https://github.com/gouravraghuwanshi/osiris-browser/raw/38aa7334000fff5dbad25bf7f40cb7296fd7e875/testing%20apk/OSIRIS-V4-RC1-Compact-Droplet-navtest-arm64.apk) uses the same Navtest signer and native adblock library as V4. Before merge, verify upgrade, pill gestures and drag placement, Wallet and repeated GitHub downloads on a phone. Production signing/build remains unverified; this is not a stable release.

**[Unified pill RC2](https://github.com/gouravraghuwanshi/osiris-browser/commit/9957ff5)** — [ARM64 test APK](https://github.com/gouravraghuwanshi/osiris-browser/raw/f9d39e2fa0c9aa9a3b6ab749b863ac6d2cfb1896/testing%20apk/OSIRIS-V4-RC2-Pill-Editor-navtest-arm64.apk). Responds to RC1 device reports: browser color preference for WebView, eligible HTTPS retry on Android 10+, direct generated Blob reads, five optional draggable controls with `>pill` recovery, default 24dp swipe-down save and reading collapse. Debug and Navtest each passed 110 JVM tests, JS 7/7; Navtest lint 0 errors, 120 warnings. Same Navtest signer and ARM64 native library as RC1. Desktop JVM ran the actual retry transfer against the public RC1 and RC2 GitHub links; both SHA-256 digests matched. Android download dispatch/storage, real Flipkart invoice, site colors, drag/drop and gesture feel still require phone verification before merge. Main unchanged.

**[Unified pill RC3](https://github.com/gouravraghuwanshi/osiris-browser/commit/884e4e5)** — [ARM64 test APK](https://github.com/gouravraghuwanshi/osiris-browser/raw/7a5e1457a992aa30a7a96a1ad02fdff39f25a6f5/testing%20apk/OSIRIS-V4-RC3-Title-Theme-navtest-arm64.apk). Title display now defaults on unless explicitly disabled. Removed RC2’s palette override and restored main’s system theme selection (d816c41). API 27+ light and night styles match main byte for byte; compiled theme variants verified. Debug and Navtest 110/110 each, download JS 7/7, lint 0 errors and 120 warnings. User reports other RC2 features working. The tester subsequently confirmed GitHub and Google theming works on the phone.

**Merged into `main`:** Unified pill RC3 (`rc/unified-pill` at `dfd2d29`), including download recovery and the restored system theme behavior. Test APKs remain on `testing-apks`. This source merge does not publish a production release.

**1.2.0 release preparation:** Version code 32. Updated the in-app What’s new sheet and [release notes](CHANGELOG.md). Release approved after phone theme confirmation. Production packaging is blocked here by missing signing configuration. Build all three ABIs with the original signing setup, verify the signature and upgrade from 1.1.1, and confirm downloads on the signed build before publishing. No public release yet.

**Post-release alignment test (`fix/plus-alignment`):** After v1.2.0 shipped, a phone screenshot showed the detached New tab button above the pill. Removed independent vertical drag and release motion from the button; the row now keeps it centered. Navtest 110/110, lint 0 errors and 120 warnings. Pending phone checks: scroll down/up repeatedly, interrupt an upward pull, switch tabs and confirm alignment at different pill heights.

**1.2.1 combined fixes (`fix/browsing-1.2.1`):** Includes the detached + alignment change. Desktop links now carry the source viewport across domains and into new tabs, background tabs, Peek and popups without changing destination preferences. Fresh address-bar visits use saved site settings. Debug and Navtest each passed 114 JVM tests, including four desktop navigation policy tests. Navtest lint: 0 errors, 120 warnings. Holding the combined APK until bug collection is complete; on-device verification pending.

**Remaining priority integration:** Reconcile #1/#5/#7 in Suggestions.kt, #6/#10 in SettingsScreen.kt and shared BrowserActivity and Island changes. Test a combined build on Android before release. Counts above are per branch, not cumulative.

| Rank | Improvement | Impact | Relative effort |
|---:|---|---|---|
| 1 | Address bar responsiveness — implemented on branch | Very high | Low–medium |
| 2 | Background playback reliability — implemented on branch | Very high | Medium |
| 3 | Download reliability — implemented on branch | Very high | Medium |
| 4 | Undo single-tab close — implemented on branch | Very high | Low–medium |
| 5 | Incognito and Space-aware suggestions — implemented on branch | High | Low–medium |
| 6 | Settings search and layout fixes — implemented on branch | High | Low |
| 7 | Switch to an existing tab from search — implemented on branch | High | Low–medium |
| 8 | Wallet and Spaces gesture feedback — implemented on branch | High | Medium |
| 9 | Unified per-site controls — implemented on branch | High | Medium |
| 10 | Accessibility and large-font support — implemented on branch | High | Medium |

## 3. Daily-driver reliability

### 3.1 Keep local suggestions fast on slow connections

**Source observation:** [Suggestions.kt](app/src/main/java/app/ember/browser/Suggestions.kt#L34) uses a single-thread executor for local lookups and remote requests. Connect and read timeouts are each three seconds. Once a network request starts, later local work can queue behind it. With remote suggestions enabled, the same query can also call `Db.suggest()` twice. Generation checks help reject stale results but do not free a blocked worker.

- Separate database work from network work. Cancel obsolete requests where possible and keep generation checks for late responses.
- Query local results once, publish them promptly and reuse them when merging remote results. Preserve the selected row and avoid moving a result under a user's finger.
- Consider a short-lived, mode-scoped cache for repeated searches only if profiling justifies it.

**Verify:** Delay the network response, type rapidly, then go offline. Local matches should keep updating without waiting for a timeout. No older query should replace the current results.

### 3.2 Make suggestion scope predictable

**Source observation:** [Suggestions.kt](app/src/main/java/app/ember/browser/Suggestions.kt#L59) hides recents for a blank Incognito query and disables remote suggestions there. Typing a nonblank query still calls [Db.suggest()](app/src/main/java/app/ember/browser/data/Db.kt#L196), which includes bookmarks and regular history without a Space filter. Blank normal queries also request recent history without supplying a Space. This concerns address-bar results, not cookie or WebView profile isolation.

| Context | Proposed default |
|---|---|
| Normal | Bookmarks, current Space history and optional remote suggestions |
| Incognito | Bookmarks only; no regular history or remote suggestions |
| Work / Personal | Show history from the active Space |
| Isolated Space | Only that Space's history; make bookmark scope explicit |

Offer **Search across all Spaces** as an explicit choice outside Incognito. Apply the same rules to empty queries, typed queries, open-tab matches and caches.

**Verify:** Visit distinct URLs in Work and Personal. Check blank and typed queries in both, switch Spaces mid-query, then repeat in Incognito. Results from the previous context must not reappear.

### 3.3 Distinguish buffering from pausing

**Tracked issue with source support:** [media.js](app/src/main/assets/media.js#L162) detects stalls in both event and polling paths. The tracker describes a stall being reported as paused, which can release background playback resources. Increasing one timeout alone would miss the other path.

Use explicit states across the JS bridge, [MediaService.kt](app/src/main/java/app/ember/browser/MediaService.kt), browser tabs and standalone web apps:

```text
IDLE → LOADING → PLAYING ⇄ BUFFERING
                    ↕
                  PAUSED       ENDED / ERROR
```

Report buffering with stationary progress and a visible indicator. Keep the session active during a bounded recovery window, resume progress when playback returns, and release resources after a genuine pause, end or failed recovery. Test a bounded grace period for paused WebViews rather than forcing visibility indefinitely. Reset artwork tracking when metadata is cleared so reusing the same image URL works.

**Verify:** Throttle a playing stream, lock the screen during a stall, then restore connectivity. Test deliberate pause, prolonged pause, resume, headset controls, a PWA and Samsung Now Bar. Check that playback does not restart after an intentional pause or retain resources indefinitely. Track the reported YouTube Music issue with the macOS Safari preset separately; compare with the default client without silently changing the user's choice.

### 3.4 Make accidental single-tab closes recoverable

**Source observation:** [BrowserActivity.walletClose()](app/src/main/java/app/ember/browser/BrowserActivity.kt#L1490) calls `closeTab()` directly. The nearby close-all flow already provides Undo. A single accidental swipe deserves the same protection.

```text
╭────────────────────────────────╮
│  Tab closed              Undo  │
╰────────────────────────────────╯
```

Restore the tab to its original Space and position, preserving navigation history where available. Start with a short-lived Undo action for explicit user closes. Do not apply it to temporary windows closed by the browser. Later, add Recently closed and `>reopen`. Never persist Incognito tabs in that list.

**Verify:** Close the active tab, a background tab and the last tab in a Space. Undo after switching Spaces and after several quick closes. Check ordering, active selection and cleanup when Undo expires.

### 3.5 Diagnose download failures and provide useful recovery

**Tracked issue:** Flipkart may announce completion while OSIRIS reports failure. An expiring blob URL during the confirmation prompt is a hypothesis, not a confirmed cause. Distinguish source retrieval, transfer, Android download handling and final storage before changing behavior in [Downloads.kt](app/src/main/java/app/ember/browser/Downloads.kt) or [PageScripts.kt](app/src/main/java/app/ember/browser/PageScripts.kt).

| Failure | Suggested feedback or action |
|---|---|
| Temporary file expired | File is no longer available. Request it again on the site. |
| Insufficient space | Not enough storage. Manage storage. |
| Interrupted connection | Download interrupted. Retry where the source is reusable. |
| Destination unavailable | Choose another save location or grant access if required. |
| Invalid response | The website did not provide a valid file. |
| Save failed | File could not be saved. Show details and a recovery action. |

```text
Download interrupted
invoice.pdf · 1.2 MB
[Retry]                 [Details]
```

**Verify:** Compare immediate and delayed confirmation, a normal file URL and a temporary blob, cancellation, offline transitions and low storage. Confirm the file exists, opens correctly and is not duplicated by retry. Avoid a success message until the save completes.

## 4. UI and interaction polish

### 4.1 Floating pill (Island)

[Island.kt](app/src/main/java/app/ember/browser/ui/Island.kt) is the most important interaction surface. Preserve its thumb-friendly placement and refine feedback rather than adding permanent controls.

| Interaction | Proposed refinement |
|---|---|
| Switch tabs | Tie the transition to finger movement and let cancellation reverse it |
| Swipe up | Preview Wallet before the Spaces threshold |
| Long press | Show subtle progress before activation |
| Back / forward | Adjustable haptics and a clearly disabled state |
| Loading | Thin, smooth progress line |
| Download complete | Brief checkmark transition |
| Copied URL | Confirmation inside the pill |
| Failed navigation | Compact retry action |
| Playing media | Smooth artwork and title changes without moving controls |

**Wallet versus Spaces:** The current gesture distinguishes a flick from a deliberate pull using timing and distance. Show the destination before release: start revealing tab cards, give one haptic tick at the threshold, then reveal Space orbs as the pull continues. Let users retreat before releasing. Test fast flicks, slow pulls, interrupted gestures, landscape and split-screen.

**Quick Actions:** The tracked pager issue is consistent with `actionBody.tag` retaining a page index when `hasPager` changes. Reset or clamp the index when actions change. Avoid snapping while a fling is still settling. Test Tools → page without Tools → normal page.

**Optional settings:** Compact/default/large size, left/center/right alignment, always visible/shrink/auto-hide, site accent on/off, haptic strength, animation speed and configurable swipe-down and long-press actions. Keep current defaults.

### 4.2 Make the address bar a command center

Build on the existing `>` command system. Prioritize switching to an already open tab instead of creating duplicates. Group results visually while keeping the most useful actions in thumb reach.

```text
╭──────────────────────────────────╮
│ OPEN TABS                        │
│ Spotify                   Switch │
│ Spotify Developer         Switch │
│ BOOKMARKS                        │
│ ☆ Spotify playlists              │
│ HISTORY                          │
│ ◷ Spotify Web Player             │
│ SEARCH                           │
│ ↗ spotify music                  │
│ ↗ spotify premium                │
├──────────────────────────────────┤
│ 🔍 spotify                     × │
╰──────────────────────────────────╯
```

Support fuzzy matching, so `>down` finds Downloads. Audit current actions before adding aliases: `>downloads`, `>history`, `>bookmarks`, `>tabs`, `>reopen`, `>settings`, `>extensions`, `>incognito`, `>reader`, `>translate`, `>clear`, `>theme`, `>spaces`. Confirm destructive commands rather than executing them immediately.

Optional search shortcuts: `@yt lofi music`, `@gh kotlin browser`, `@wiki android`, `@reddit osiris`. Keep these configurable and show the destination before submitting.

### 4.3 Home screen: preserve the empty space

Use the existing [home.html](app/src/main/assets/home.html) widget infrastructure to offer presets instead of building a new dashboard.

| Minimal | Personal | Focus |
|---|---|---|
| 15:20 · Friday, 11 December | 15:20 · Friday, 11 December | 15:20 · Good afternoon |
| Clock and date only | GitHub · Reddit · YouTube · Gmail | 42 trackers blocked · 3 pages saved |
| Search the web | Continue reading → Search the web | Search the web |

Allow favorite reordering, custom or monochrome icons, optional wallpaper with contrast adjustment, clock size and position, and widget ordering. Retire the long-press hint after users learn it. Keep online widgets optional and avoid news feeds, advertisements and recommendations.

### 4.4 Wallet: scale from five tabs to fifty

Keep the stacked cards in [Wallet.kt](app/src/main/java/app/ember/browser/ui/Wallet.kt) as the default. Offer an optional grid for roughly 10–30 tabs and a compact list for larger collections. These ranges describe use cases, not automatic layout switches.

- Search tabs, select multiple, move to another Space, close duplicates and sort by recent use.
- Share or bookmark selected links, reopen recently closed tabs and optionally group by domain.
- Keep the last thumbnail visible while a sleeping tab restores. Use consistent corner radii, reliable fallback icons and subtle audio, pinned and sleeping indicators.
- A sleeping tab should look available, not disabled. Keep status information accessible without relying on color alone.

### 4.5 Settings: make existing features easy to find

Add search to [SettingsScreen.kt](app/src/main/java/app/ember/browser/ui/SettingsScreen.kt). Match synonyms such as “tabs” and “Wallet.” Open the matching section and highlight the result.

```text
Settings
[ Search settings... ]
Appearance                Floating pill & gestures
Search & address bar      Tabs & Spaces
Privacy                   Ad blocking
Downloads                 Media & playback
Websites & permissions    Extensions
Accessibility             Advanced
About OSIRIS
```

The tracker reports clipped labels such as `Background play & vid...` and `User cli...`. Let titles and values wrap into a second line instead of competing for one row. For example, put **Background playback** above “Continue playing audio when the screen is off,” with the switch beside both lines.

| Existing term | Plain-language label or subtitle |
|---|---|
| User Client | User agent |
| Wallet | Tabs / Wallet |
| Island | Floating pill |
| Space Fan | Space switcher |
| Tier 1 Extensions | Userscripts & styles |
| Settle mode | Avoid website bottom bars |

Keep distinctive names where useful, but teach them alongside familiar terms. Test narrow widths, landscape, split-screen and large system text.

## 5. Smaller fixes for a focused release

These items are from the tracker or direct source review. Reproduce them on current builds before closing tickets.

| Issue | Location | Recommended change |
|---|---|---|
| PDF jump hidden by toolbar | `ui/PdfViewer.kt` | Align the target below the measured toolbar and verify the page counter |
| PDF search alignment | `ui/PdfViewer.kt` | Account for search bar height and show the actual match |
| Page proportions beyond page 50 | `ui/PdfViewer.kt` | Relayout rows when real page ratios replace estimates |
| PDF zoom and pan | `ui/PdfViewer.kt` | Check vertical reach and pointer changes while zoomed |
| Delete button clips | `ui/DownloadsScreen.kt` | Replace fixed 114dp width with adaptive sizing |
| Downloads layout switch loses position | `ui/DownloadsScreen.kt` | Restore item identity and offset instead of resetting to the top |
| Quick Actions remembers unavailable page | `ui/Island.kt` | Clamp or reset state and settle flings once |
| Settings labels truncate | `ui/SettingsScreen.kt` | Use adaptive two-line rows |
| Toast overlaps controls | Settings, extensions and list screens | Share an inset-aware notification component above the pill |
| Thumbnail cache sizing | `ui/DownloadsScreen.kt` | Budget by bitmap bytes, not just number of items |
| Late callbacks after dismissal | Settings, extensions and lists | Cancel work and animations when the owner is destroyed |
| Multi-touch and edge cases | Wallet, Peek, Island, Space Fan | Check pointer handoff, cancellation and top-edge clamping |
| Artwork does not refresh | `assets/media.js` | Clear artwork tracking when metadata resets |
| Paused media resource use | Browser and PWA activities | Bound the grace period and test reliable resume |
| Paper advertised but unavailable | README, Preferences, Settings | Correct the feature description or restore supported surfaces |

### Restore Paper without restyling every website

**Source observation:** [SettingsScreen.kt](app/src/main/java/app/ember/browser/ui/SettingsScreen.kt#L366) excludes `Theme.PAPER`. [Prefs.kt](app/src/main/java/app/ember/browser/data/Prefs.kt#L45) maps it back to Black. The README still advertises three themes. The tracker describes website styling problems on layered pages.

Separate **browser appearance** (Black / White / Paper), **website appearance** (Original / Dark / optional Paper) and **Reader appearance** (Black / White / Paper / Sepia). Restore Paper on browser surfaces first. Leave websites original by default and verify video thumbnails, overlays and highlighted text before offering site styling again.

## 6. Features worth adding after reliability work

### 6.1 Per-site control center

Bring existing controls together behind the site icon. Make overrides visible and reversible.

```text
youtube.com                         Connection information ›
Shield                       On     Trackers blocked      42
Desktop mode                Off     Background playback   On
Text size                  110%     Website appearance  Auto
User agent              Default
Site permissions ›   Site data ›   Reset site preferences ›
```

### 6.2 Reader Mode 2.0

Offer fonts, line spacing, margins, reading progress, time remaining, offline saving, resume position, a table of contents and Android text-to-speech. Share appearance controls with Paper where appropriate.

### 6.3 Read Later as a reading queue

Add **Unread / Reading / Finished** filters, article duration, saved date, completion percentage and optional offline availability. Let users opt into removal of finished articles after a chosen period.

### 6.4 Long screenshots

Offer visible page, entire page or selected area. Let users copy, save as image or use the existing PDF workflow. Bound memory usage on very long pages and explain when only partial capture is possible.

### 6.5 Storage management

Show website data, cached images, tab previews, reading list and filter-list sizes where Android exposes meaningful values. Offer **Manage by website** and **Clear selected data**, with an explanation of what will be removed. Do not imply exact per-site accounting when only an estimate is available.

### 6.6 Local backup and restore

Keep accounts optional by supporting local export/import of bookmarks, Spaces, regular open tabs, preferences, Read Later, home layout and appropriate extension settings. Preview the import, handle duplicates and explain exclusions. Keep Incognito activity out of backups.

### 6.7 Accessibility and reduced motion

Respect system animation preferences. Offer reduced motion, haptics off, larger controls, stronger contrast and left-handed layout. Add TalkBack labels and actions plus a tap-based alternative to every essential gesture. Users should be able to switch Spaces and manage tabs without performing a precise swipe.

## 7. Architecture and maintainability

Line counts at the reviewed revision illustrate where responsibilities have accumulated. They are not quality scores.

| File | Lines |
|---|---:|
| `BrowserActivity.kt` | 4,638 |
| `ui/Island.kt` | 2,741 |
| `ui/ExtStoreScreen.kt` | 1,765 |
| `ui/Wallet.kt` | 1,351 |
| `WebAppActivity.kt` | 1,230 |
| `ui/Kit.kt` | 1,110 |
| `ui/DownloadsScreen.kt` | 744 |
| `ui/PdfViewer.kt` | 635 |

### Extract one responsibility at a time

Keep Android lifecycle coordination and component wiring in `BrowserActivity`. Write characterization tests before moving behavior. The following is a possible destination, not a request for a rewrite:

```text
browser/
├── BrowserActivity.kt
├── tabs/         TabManager, TabLifecycle, TabPersistence, RecentlyClosedTabs
├── navigation/   NavigationController, AddressBarController
├── media/        MediaController, PictureInPictureController
├── spaces/       SpaceController
├── documents/    DocumentController
├── downloads/    DownloadController
└── ui/           BrowserUiController
    └── island/
        ├── Island.kt
        ├── IslandState.kt
        ├── IslandGestureHandler.kt
        ├── IslandAnimations.kt
        ├── AddressFace.kt
        ├── MediaFace.kt
        ├── DownloadFace.kt
        ├── FindFace.kt
        ├── PromptFace.kt
        └── QuickActionsFace.kt
```

Separate gesture recognition, rendering, state transitions, animation ownership and individual faces. Start with a single testable decision, such as choosing the active face when a download finishes during typing.

**Suggested priority, highest first:** critical user prompt → address editing → find in page → Quick Actions → active download interaction → media controls → reading mode → idle. Defer nonessential notifications instead of stealing focus. Test how the previous state is restored after dismissal.

### Shared design values

Build on `Kit.kt` and `Motion.kt`. Suggested starting points: spacing **4 / 8 / 16 / 24dp**; minimum interactive target **48dp**; corner radii **12 / 20 / 28dp** for small controls, cards and sheets; transitions **120 / 220 / 320ms** for fast, normal and large changes. Validate with real screens and preserve spring-driven interactions where they work better.

## 8. Performance plan

Preserve plain Android Views, native Rust adblocking and minimal dependencies. Establish a baseline before optimizing. Record device, WebView version, build type, refresh rate, tab count and warm/cold state. Report median and tail latency rather than only the best run.

| Journey | Proposed target, not measured |
|---|---:|
| Warm launch to interactive UI | <300ms |
| Initial address-bar response | <50ms |
| Local suggestions | <100ms |
| Wallet initial visual response | <100ms |
| Live tab switch response | <100ms |
| Gesture feedback | Next available frame |
| Frame interval at 60Hz / 120Hz | 16.67ms / 8.33ms |

Measure cold launch, keyboard transitions, Wallet with 50+ tabs, sleeping-tab restoration, large history queries, multiple PWAs, memory after closing all tabs, thumbnail usage and battery drain during playback and pause. Distinguish first visual feedback from completed page loading.

- Size bitmap caches by bytes. Cancel off-screen thumbnail requests and avoid bitmap allocation during gestures.
- Avoid rebuilding whole settings screens for small changes where practical. Eliminate duplicate database queries.
- Coalesce rapid tab persistence while ensuring the final state is saved before lifecycle transitions.
- Profile blur, shadows and animation on older phones. Add Android Macrobenchmark coverage for high-frequency journeys.
- Prefer a dependable browser over a smaller APK when the trade-off is real.

## 9. Testing and release process

The reviewed tree includes unit tests for adblocking helpers, extension parsing, PDF behavior and Wallet layout. No `.github` workflow directory or `app/src/androidTest` source set was visible at this revision. Start with repeatable unit tests and add instrumentation for interactions that depend on real Android behavior.

### Regression suite

- [ ] Open, close, undo and restore tabs after process death. Verify ordering and history.
- [ ] Switch Spaces while searching and validate suggestion scope.
- [ ] Exercise gesture thresholds, cancellation, repeated touches and non-gesture alternatives.
- [ ] Verify result ordering when remote suggestions arrive late or fail.
- [ ] Test download filenames, confirmation delays, interruptions and retry.
- [ ] Navigate mixed-size PDFs, search, zoom and jump beyond page 50.
- [ ] Persist settings and restore scroll positions after layout changes.
- [ ] Exercise media buffering, pause, lock-screen controls and recovery in tabs and PWAs.
- [ ] Test IME visibility, rotation, split-screen, large text and TalkBack.

### Device matrix

| Device or environment | Why |
|---|---|
| Android 8–9 | Minimum supported versions |
| Android 11–12 | Older mainstream devices |
| Android 13–14 | Common modern platform behavior |
| Android 15+ | Edge-to-edge layouts and newer APIs |
| Samsung One UI | Media, keyboard and background behavior |
| Pixel | Reference Android behavior |
| Xiaomi / OnePlus | Manufacturer-specific background behavior |
| Low-RAM device | Tab sleeping and memory pressure |
| Tablet / foldable | Responsive layouts and resizing |

Test gesture and three-button navigation, 60Hz and 120Hz displays, and font scaling at **100%, 130%, 150% and 200%**. Prioritize a small reliable smoke suite on each change and a wider device pass before release.

## 10. GitHub presentation and branding

Lead with the user benefit, then link to the detailed feature matrix. Suggested opening:

> **OSIRIS — A lightweight Android browser built for one hand.**
>
> One floating bar. Ad blocking. Independent Spaces. Background media. No accounts or telemetry.
>
> Download APK · Explore features · Community

Refresh the demo: the reviewed recording still shows **ORION** on the home screen. Show current screenshots of Home, the pill, Wallet, Spaces, media controls, Reader, extensions and Settings. Keep the installed package ID unchanged for update compatibility.

- Clarify the project-level license if one has not been established; keep third-party notices separate.
- Add contributing instructions, issue templates, a public roadmap and a compatibility/limitations page.
- Keep the README and feature matrix aligned with enabled functionality, especially Paper. Avoid universal claims about playback and website compatibility.

## 11. What not to add

Avoid an unrelated AI chatbot, cryptocurrency wallet, shopping recommendations, sponsored tiles, mandatory accounts, social features, a news feed, excessive animation, multiple fixed toolbars, unnecessary preinstalled integrations or a framework migration without measured benefit. Preserve one-handed browsing and the small default surface.

## 12. Suggested roadmap

These are proposed milestones, not announced release plans. Ship fixes independently when ready.

### v1.1.x — Stability and polish

- [x] Separate local and remote suggestions (#1, branch implementation).
- [x] Distinguish buffering from pause (#2, branch implementation).
- [ ] Complete Android builds, device verification and integration for #1 and #2.
- [x] Enforce Incognito and Space suggestion scope (#5, branch implementation).
- [ ] Verify long-pause resource cleanup separately from buffering timeout.
- [x] Reproduce the generic temporary URL race, mitigate it and improve download messages (#3, branch implementation).
- [ ] Verify the cause of actual Flipkart failures and confirm saved invoices open on device.
- [x] Add single-tab Undo (#4, branch implementation).
- [ ] Correct Quick Actions pager state.
- [ ] Fix PDF offsets, Downloads scroll loss, text clipping and notification overlap.
- [ ] Improve bitmap cache accounting and update branding and documentation.

### v1.2 — Refinement

- [x] Add settings search (#6, branch implementation).
- [x] Add open-tab matches (#7, branch implementation).
- [ ] Add Recently closed.
- [x] Improve Wallet and Spaces gesture feedback (#8, branch implementation).
- [ ] Improve onboarding and floating pill customization.
- [x] Unify per-site controls (#9, branch implementation).
- [x] Offer reduced spring motion and accessible alternatives (#10, branch implementation).
- [ ] Restore Paper for browser UI independently of website styling.

### v1.3 — Power-user tools

- [ ] Add tab search, multi-select, grid/list views and duplicate management.
- [ ] Improve Reader and offline Read Later; add optional search shortcuts.
- [ ] Add local backup, storage controls and long screenshots.

### v1.4 — Engineering and performance

- [ ] Continue incremental BrowserActivity and Island extraction.
- [ ] Expand automated UI regressions and startup/scrolling benchmarks.
- [ ] Optimize tablet and foldable layouts, battery use and extension compatibility.

Start regression tests alongside the first fixes rather than waiting for the engineering milestone.

## 13. Recommended allocation for the next development cycle

| Work | Share |
|---|---:|
| Reliability and bug fixes | 40% |
| UI and interaction polish | 25% |
| Performance and battery | 15% |
| Code quality and automated testing | 10% |
| Carefully selected new features | 10% |

**Bottom line:** OSIRIS already has a recognizable interface, a distinct navigation model and a strong feature-to-size ratio. Keep those strengths. The next release should make searching on a slow connection, recovering a closed tab, saving an invoice and listening with the screen locked feel routine.
