# OSIRIS Improvements

Living list of **UX, motion, and visual polish improvements** tracked alongside [`docs/FEATURES.md`](FEATURES.md) and [`docs/BUGS.md`](BUGS.md).

Move completed items into [`docs/FEATURES.md`](FEATURES.md) when shipped and remove them from here (or move to **Recently Shipped**).

---

## Follow-Up Polish Checks (`v1.0.0+`)

### Floating Pill ("Island") & Spaces
- **Jelly & water drag polish (`ui/Island.kt`)**
  - Verify **White** and **Paper** themes on device (bent shadow contrast and rim look).
  - Dial bend / blur intensity if needed after daily-driving on S25.
  - Keep `card` loading border / progress fill live if a user drags while a page is still loading (currently snapshots `card` on drag start).
  - Confirm smooth transition with the `+` metaball neck (`drawNeck()`) during horizontal release.
- **Trailing `+` Create Space orb (`ui/SpaceFanOverlay.kt`)** — Consider appending a trailing `+` orb even when 2+ Spaces exist so new Spaces can always be created straight from the fan.
- **Space-fan / gesture feel tuning** — Audit vertical pull-down drag vs. bottom gesture bar area across Black/White/Paper and high-refresh displays.

---

## Recently Shipped (`v1.0.0`)
- **Jelly & water drag bend + directional blur (`ui/Island.kt`)** — Live `24×6` `Canvas.drawBitmapMesh` warp rendered through a `64dp`-padded hardware `RenderNode` with `RenderEffect.createBlurEffect` (API 31+, blur-free mesh fallback on API 26–30) and AA rounded-capsule mask.
- **Pull-up-and-hold `+` Create Space orb (`Spaces.kt`, `ui/SpaceFanOverlay.kt`)** — When only the default `OSIRIS` Space exists, pull-up-and-hold blooms a single theme-matched `+` orb (`"New Space"` label) that opens the Create Space sheet on release.
- **What's New hero summary line wrap (`ui/Changelog.kt`)** — Bumped hero summary `lines = 2 → 3` and moved headline features to the top (`HIGHLIGHTS`).
- **Live Dark pages toggle (`ui/SettingsScreen.kt`, `BrowserActivity.kt`)** — Applies immediately to open WebViews without switching away or reloading.
