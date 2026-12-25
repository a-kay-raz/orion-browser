# OSIRIS Improvements

Living list of **UX, motion, and visual polish improvements** tracked alongside [`docs/FEATURES.md`](FEATURES.md) and [`docs/BUGS.md`](BUGS.md).

Move completed items into [`docs/FEATURES.md`](FEATURES.md) when shipped and remove them from here (or move to **Recently Shipped**).

---

## Follow-Up Polish Checks (`v1.1.0+`)

### Floating Pill ("Island") & Spaces
- **Jelly & water drag polish (`ui/Island.kt`)**
  - Verify **White** theme on device (bent shadow contrast and rim look); revisit **Paper** once redesigned non-destructively.
  - Dial bend / blur intensity if needed after daily-driving on S25.
  - Keep `card` loading border / progress fill live if a user drags while a page is still loading (currently snapshots `card` on drag start).
  - Confirm smooth transition with the `+` metaball neck (`drawNeck()`) during horizontal release.
- **Trailing `+` Create Space orb (`ui/SpaceFanOverlay.kt`)** — Consider appending a trailing `+` orb even when 2+ Spaces exist so new Spaces can always be created straight from the fan.
- **Space-fan / gesture feel tuning** — Audit vertical pull-down drag vs. bottom gesture bar area across Black/White and high-refresh displays.

### Planned Polish from Pre-Release Audit (`osiris-v1-1-0-agent-fixes.md`)
*(Full technical root causes and suggested fixes live in [`docs/BUGS.md`](BUGS.md).)*
- **Validated modal sheets (`H11`, `ui/Kit.kt`)** — Keep Custom Search & Edit Bookmark sheets open when URL validation fails instead of dismissing and clearing input.
- **Update error feedback (`M2`, `Updater.kt`)** — Distinguish network/rate-limit errors from `"✓ OSIRIS is up to date"` on interactive checks.
- **`data:` download completion pill (`M5`, `Downloads.kt`)** — Show the `"Done · tap to open"` pill for `data:` saves instead of toast-only.
- **Wallet pinned drag clamping (`M9`, `ui/Wallet.kt`)** — Keep unpinned cards from dragging above pinned cards during reorder.
- **First-launch adblock baseline & offline retry (`H13`, `adblock/Adblock.kt`)** — Bundle a compact baseline snapshot and retry automatically when internet returns.
- **Standalone PWA keyboard & multi-file upload parity (`H6`, `WebAppActivity.kt`)** — Wire `tapEdit()` in `AppFocusBridge` and share `BrowserActivity`'s camera/`clipData` file chooser helper.

---

## Recently Shipped (`v1.1.0`)
- **Redesigned Webpage & Home menus (`ui/Island.kt`)** — One-handed bottom-sheet menus with drag handle, domain + Shield/Edit header, zoom pill, swipeable `Page`/`Tools` `2×4` grid, combined Bookmarks tile (tap = list, hold = save), elevated Thumb Dock (`+` hold → Incognito, Reload, split Share/Copy with `UrlUtil.clean()`), and scrollable middle content (`H10`) so the header and Thumb Dock stay pinned in landscape/split-screen.
- **Toggle Squash & Hold-to-confirm (`ui/Kit.kt`, `ui/SettingsScreen.kt`, `ui/ListScreen.kt`, `ui/DownloadsScreen.kt`, `ui/ExtUi.kt`)** — High-contrast spring-animated switches across Black, White, and Incognito, danger-red Hold-to-confirm destructive actions, and History `Clear` disabled while searching (`H12`).
- **Downloads Grid/Row, live search & multi-select (`ui/DownloadsScreen.kt`)** — Layout toggle, matching `16dp` search bar, multi-select Share and Hold-to-delete (Back exits selection), and cancel/lifecycle-safe `blob:` prompts (`H9`).
- **High-contrast Shield panel (`ui/Island.kt`)** — Clearer stats, status color, drag handle, and `Update lists` primary pill.
- **MediaSession polyfill, deferred navigation stop & PiP background resume (`assets/media.js`, `MediaService.kt`, `BrowserActivity.kt`, `WebAppActivity.kt`)** — Reliable track titles, album art, background controls, 5 s deferred stop on main-frame navigation (`H2`), PiP-entry check before hiding page (`H1`), and preserved background hold when dismissing PiP (`×`).

## Recently Shipped (`v1.0.0`)
- **Jelly & water drag bend + directional blur (`ui/Island.kt`)** — Live `24×6` `Canvas.drawBitmapMesh` warp rendered through a `64dp`-padded hardware `RenderNode` with `RenderEffect.createBlurEffect` (API 31+, blur-free mesh fallback on API 26–30) and AA rounded-capsule mask.
- **Pull-up-and-hold `+` Create Space orb (`Spaces.kt`, `ui/SpaceFanOverlay.kt`)** — When only the default `OSIRIS` Space exists, pull-up-and-hold blooms a single theme-matched `+` orb (`"New Space"` label) that opens the Create Space sheet on release.
- **What's New hero summary line wrap (`ui/Changelog.kt`)** — Bumped hero summary `lines = 2 → 3` and moved headline features to the top (`HIGHLIGHTS`).
- **Live Dark pages toggle (`ui/SettingsScreen.kt`, `BrowserActivity.kt`)** — Applies immediately to open WebViews without switching away or reloading.
