# OSIRIS Known Bugs & Polish List

Living list of **known non-blocking bugs, quirks, and polish items** tracked alongside [`docs/FEATURES.md`](FEATURES.md).

Remove an item once fixed (and update `docs/FEATURES.md` if behavior changes).

---

## Open

### UI & Layout
- **PDF jump & search scroll offset (`ui/PdfViewer.kt`)** — Jumping via Go-to-page or API 35+ text search calls `list.setSelection(index)`, which aligns the top of the target page slightly behind the floating top/search bar (and leaves the page counter badge showing the previous page due to a 1px overlap under `paddingTop`). *Fix:* switch to `list.setSelectionFromTop(hit.pageIndex, dpi(108f))` (and `dpi(56f)` for Go-to-page).
- **System cold-start window flash on dark themes (`res/values/colors.xml`, `themes.xml`)** — `Theme.Ember` uses light `@color/bg` (`#FFFFFF`), so cold launches of `BrowserActivity` or `WebAppActivity` can briefly flash a white Android starting window before `onCreate()` draws the first frame. *Fix:* consider `values-night/colors.xml` or a theme-matched starting window strategy.
- **Settings toast overlaps bottom pill (`ui/SettingsScreen.kt`)** — Pre-existing `SettingsScreen.toast()` placement renders feedback messages (e.g., `"Removed GitHub"`) slightly overlapping the bottom floating pill.

### Multi-Activity & Extensions
- **Standalone PWA live userscript/Stylus refresh parity (`ext/Extensions.kt`, `WebAppActivity.kt`)** — Audit item #9 (deferred): `Extensions.onDocStartStorageChanged` and `Extensions.onStylusCompiled` remain single global callbacks, so a standalone `WebAppActivity` won't live-refresh userscript storage or recompiled Stylus CSS while `BrowserActivity` isn't running. *Fix:* replace with listener lists/maps scoped by owner or tab ID.

---

## Recently Fixed (`v0.9.17` cycle)
- **PDF pull-to-refresh triggered on downward swipe** — Fixed in `1111da3` by excluding `t.pdfFile != null || t.pdfUri != null` from `swipe.isEnabled` and `setOnChildScrollUpCallback`, plus `swipe.isEnabled = false` in `showScreen()`.
- **PWA white blank screen while opening** — Fixed in `1111da3` by persisting manifest `background_color` and showing an instant branded splash overlay until `onPageCommitVisible` (1.8 s timeout).
- **PWA splash title truncation (`"G..."`) & unrounded icon corners** — Fixed in `8c6b97c` by using full-width splash label container and an opaque fill on the icon `GradientDrawable` outline.
- **Black-theme webpage loading flash (`#000000`)** — Fixed in `b4b6a05` via `WebViewSetup.webBackgroundColor()`.
