---
name: kit-ui
description: Builds OSIRIS app UI in the approved One UI 9.5 "live pill" language using plain Android Views and ui/Kit.kt — Island, Wallet tab cards, Peek sheets, themes (Black, White, Paper), switches, and Lucide icons. Use when changing app-facing UI, motion, themes, or home screen. Don't use for web-page content/adblock (use webview-adblock), extension runtime logic (use osiris-extensions), or Compose/AppCompat/Material/web CSS frameworks.
---

# OSIRIS UI (`Kit` / `Island`)

## Visual language (owner-approved, live)

- **One UI 9.5 live pill:** slim solid capsule at thumb reach, rounded-square colour tile (`Island.TILE_W`), bold text, thin `( )` brackets on either side when neighboring tabs exist (tinted to each tab's color). No glassmorphism, no side buttons (Android edge swipe = back).
- **Three crafted themes:** **Black**, **White**, and **Paper** (textured grain in `Kit.kt`, vignette, serif book typography, `assets/paper.js`), plus optional **Dark pages** and **Full screen** modes. Every new screen, sheet, or reader tweak must render cleanly across all three themes — especially Paper.
- **Shared primitives:** reuse `ui/Kit.kt` (typography, colors, `OSwitch`, `Sheet`, Paper grain, `Kit.glyph`) and `ui/Widgets.kt` — never hand-roll duplicate controls.
- **Home screen (`assets/home.html`):** 7 animated clock styles with sky-gradient colors, favorite site arc, and optional swipeable widgets (ads crushed, moon phase, sticky note with checklists, jump back in, read later). Keep defaults clean; new home widgets stay opt-in.

## Non-negotiable rules

1. **Plain Views only.** No AppCompat, Material Components, or Compose — keeping the arm64 APK lean (`~3 MB`) is a core constraint.
2. **Lucide line icons only.** Add icons via `tools/lucide2vd.py` (update its `ICONS` map and rerun). Never use emoji in UI; `Kit.glyph` maps legacy emoji strings to vector icons.
3. **All prompts/toasts go through the Island:** use `island.ask` / `island.flash`. Never use Android `Toast` or `AlertDialog` for in-app feedback.
4. **Scale `0..1` springs by `×1000`:** `DynamicAnimation` stops below ~1 unit of delta, so an unscaled `0..1` spring snaps straight to the end.
5. **Preserve the `+` drop button lifecycle:** water-drop of the pill (`dropT` spring, `0` = inside pill, `1` = beside it; hold `+` opens Incognito); `Island.dispatchDraw` draws the metaball neck. Opening a panel retracts it fast; closing waits for pill shape (`dripWhenPill`); landing on a home tab re-drips (`setHomeKey`).
6. **Bottom strip & pill settle:** on normal pages and large modals, the pill floats edge-to-edge. When a compact site toolbar or chat input would be covered, a sleek `60dp` site-colored bottom strip keeps controls unobstructed (`Prefs.liftFor` per-site override). Do not re-add ancestor-climbing bar detection or jump the pill arbitrarily; freeze inset changes while the IME is open. Read `AGENTS.md` and `BrowserActivity.kt` before touching `updateLift()` or `scroll.js`.
7. **Keyboard focus (`focus.js`):** handled generically by setting `inputmode=none` on script-triggered focus until the user touches or types. Do not add per-site focus hacks without checking `AGENTS.md`.
8. **Tabs & memory:** cap live WebViews at 5 (3 if `memoryClass < 256`, 2 on low-RAM). LRU tabs sleep via `saveState`/`restoreState`; current tab and active media tab never sleep. `onTrimMemory`: `BACKGROUND`/`MODERATE`/`COMPLETE` → keep 1; `RUNNING_LOW`/`CRITICAL` → keep 2 (`UI_HIDDEN = 20` is not memory pressure).
9. **Incognito UI boundaries:** never surface Incognito tabs, titles, URLs, or previews in history, bookmarks, Saved shelf, or home "jump back in".

## UI file map (`app/src/main/java/app/ember/browser/ui/`)

- `Island.kt` — bottom pill (faces: IDLE, MINI, MEDIA, DOWNLOAD, FLASH, ASK, FIND, ADDRESS, SHIELD, ACTIONS), gestures, `( )` brackets, loading border.
- `Wallet.kt` — stacked tab cards, pull-to-spread, swipe-to-close, long-press reorder, tab pinning, and **Saved** read-later shelf.
- `Peek.kt` — bottom-anchored floating link preview and extension popup sheet.
- `Kit.kt` — shared typography, colors, `OSwitch`, `Sheet` bottom sheets, Paper grain, `Kit.glyph`.
- `Motion.kt` — `View.spring()` and `Haptics`.
- `FunkyText.kt` — animated Unbounded pill titles.
- `CardArt.kt` — per-site glowing card artwork.
- `Widgets.kt` — `FavView`, `RingView`, `FillView`, `TopCropImageView`.
- `SettingsScreen.kt` — grouped One UI-style settings.
- `ListScreen.kt` — bookmarks and tree-structured history.
- `DownloadsScreen.kt` — downloads grid with image previews.
- `ExtStoreScreen.kt` — 6-store extension browser and "Not Baked" experimental gate.
- `Changelog.kt` — categorized "What's new" update sheet.
- Quick actions = `Face.ACTIONS` grid (hold the pill), built from `BrowserActivity.actions()`.

## Review checklist (before calling UI work done)

1. Reuses `ui/Kit.kt` and `ui/Widgets.kt` primitives; follows the pill/card language across **Black, White, and Paper** themes.
2. Zero emoji, stock Material widgets, AppCompat, or Compose introduced.
3. All `0..1` springs are `×1000`-scaled, interruptible, and frequency-appropriate (no heavy motion on 100+/day actions).
4. `+` drop lifecycle (`dripWhenPill`, panel swallow, `setHomeKey` re-drip, hold-for-Incognito) still works cleanly.
5. Bottom strip / pill settle and IME-open freeze remain intact.
6. Verified **on device** via screenshot (`adb exec-out screencap -p` or `rish` — see `osiris-build` skill); never judge layout from code alone.

## Don't use for

- Page scripts, cosmetic filtering, HTTPS-first, or adblock → `webview-adblock` skill.
- Extension runtime, DNR, or userscript/WebExtension behavior → `osiris-extensions` skill.
- Build, signing, or release problems → `osiris-build` skill.
- Generic web CSS/UI advice (Tailwind, shadcn, CSS easing tables) — does not transfer to Android Views / `DynamicAnimation`.
