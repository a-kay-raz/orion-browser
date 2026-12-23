# OSIRIS Improvements

Living list of **UX, motion, and visual polish improvements** tracked alongside [`docs/FEATURES.md`](FEATURES.md) and [`docs/BUGS.md`](BUGS.md).

Move completed items into [`docs/FEATURES.md`](FEATURES.md) when shipped and remove them from here (or move to **Recently Shipped**).

---

## Active (local `main` / `dev` build — not yet committed)

### Floating Pill ("Island") & Spaces
- **Jelly & water drag bend + directional blur (`ui/Island.kt`, `BrowserActivity.kt`)** — Live `24×6` `Canvas.drawBitmapMesh` warp rendered through a `64dp`-padded hardware `RenderNode` with `RenderEffect.createBlurEffect` (API 31+, blur-free mesh fallback on API 26–30). Vertical pulls bow into a Gaussian dome under the thumb; horizontal drags stretch parabolically with waist pinch, bracket edge tracking, and `+` drop lag; release snaps blur sharp while the pill rebounds like jelly.
  - *Next polish checks:*
    - Verify **White** and **Paper** themes on device (bent shadow contrast and rim look).
    - Dial bend / blur intensity if needed after daily-driving on S25.
    - Keep `card` loading border / progress fill live if a user drags while a page is still loading (currently snapshots `card` on drag start).
    - Confirm smooth transition with the `+` metaball neck (`drawNeck()`) during horizontal release.
- **Pull-up-and-hold `+` Create Space orb (`Spaces.kt`, `ui/SpaceFanOverlay.kt`, `BrowserActivity.kt`)** — When only the default `OSIRIS` Space exists, pull-up-and-hold blooms a single theme-matched `+` orb (`"New Space"` label) that opens the Create Space sheet on release.
  - *Optional follow-up:* consider appending a trailing `+` orb even when 2+ Spaces exist so new Spaces can always be created from the fan.

---

## Planned Polish Ideas
- **What's New hero summary line wrap (`ui/Changelog.kt`)** — Bump hero summary `lines = 2 → 3` so release highlights don't clip mid-phrase (noticed during upgrade QA).
- **Space-fan / gesture feel tuning** — Audit vertical pull-down drag vs. bottom gesture bar area across Black/White/Paper and high-refresh displays.
