---
name: kit-ui
description: Builds Orion app UI in the approved One UI 9.5 "live pill" language using plain Android Views and ui/Kit.kt — Island, Wallet tab cards, sheets, switches, icons. Use when changing any app-facing UI, motion, or home screen. Don't use for web-page/frontend design or for content inside web pages (use webview-adblock), and don't introduce Compose, AppCompat, Tailwind/shadcn patterns, emoji, or stock Material widgets.
---

# Orion UI (Kit / Island)

## Visual language (owner-approved, already live)

**One UI 9.5 live pill:** pure black capsule, rounded-square colour tile (a little wider
than tall, `Island.TILE_W`), bold white text, thin `( )` brackets either side. Every other
surface follows it: black/grey grouped cards, line icons (never emoji), springy presses,
blur behind open panels (API 31+). Shared pieces live in `ui/Kit.kt` — reuse them; do not
hand-roll lookalikes. Home stays minimal: big clock (3 styles, tap to switch) + date;
anything else is an opt-in widget.

## Non-negotiable rules

1. **Plain Views only.** No AppCompat/Compose — APK size (~2.7 MB) is a feature.
2. **Icons are line icons** from Lucide via `tools/lucide2vd.py` (add names to its ICONS
   map, rerun). Never emoji in UI; `Kit.glyph` maps old emoji messages to icons.
3. **All prompts/toasts go through the Island:** `island.ask` / `island.flash`. Never use
   Android `Toast` or AlertDialogs for in-app messages.
4. **Springs on 0..1 values must be scaled ×1000** — DynamicAnimation stops below ~1 unit
   of change, so a raw 0..1 spring jumps straight to the end.
5. **The `+` drop button:** water-drop of the pill (`dropT` spring, 0 = inside pill,
   1 = beside it); `Island.dispatchDraw` draws a metaball neck clipped out of both
   insides. A panel opening swallows it (fast retract); closing waits for the pill shape
   (`dripWhenPill`) before dripping. It re-drips on landing on a home tab (`setHomeKey`).
6. **Home is minimal.** Clock + date only by default; new home widgets are opt-in.
7. **Bottom-bar settle is automatic, don't fight it:** `updateLift()` insets web content
   by the detected bar height × webView.scale; the pill itself never jumps. Per-site
   override lives in `Prefs.liftFor` ("lift"/"nolift"), toggled from quick actions.
   Don't re-add ancestor-climbing bar detection — it over-lifted (see AGENTS.md).
8. **Keyboard focus is handled generically** (`focus.js`): script focus gets `inputmode=none` until the user touches/types; don't add per-site focus hacks without reading AGENTS.md's keyboard-focus note — `updateLift()` freezes the settle inset while the IME is open.
9. **Tabs & memory:** at most 5 live WebViews (3 if memoryClass < 256, 2 on low-RAM); LRU tabs sleep via `saveState`/`restoreState`. Current tab and the media tab never sleep. `onTrimMemory`: BACKGROUND/MODERATE/COMPLETE → keep 1; RUNNING_LOW/CRITICAL → keep 2 (UI_HIDDEN = 20 is not memory pressure).

## Where things live

- `ui/Island.kt` — the pill (faces: IDLE, MINI, MEDIA, DOWNLOAD, FLASH, ASK, FIND, ADDRESS, SHIELD), gestures, `( )` brackets, loading border.
- `ui/Wallet.kt` — Samsung-Wallet-style stacked tab cards (swipe up; tap to lift, swipe sideways to close).
- `ui/Motion.kt` — `View.spring()` + `Haptics`.
- `ui/Kit.kt` — shared kit (icons, `OSwitch`, `Sheet` bottom sheets, `Kit.glyph`).
- `ui/SettingsActivity.kt`, `ui/ListActivity.kt` — One UI style screens.
- Quick actions = `Face.ACTIONS` grid (hold the pill), built from `BrowserActivity.actions()`.
- Default theme: minimal white (Settings → Appearance: island style + accent). Slim solid (no glass) bottom capsule; no side buttons (Android edge swipe = back); the pill shrinks to a tiny capsule while reading and morphs for media/download/permission/find/flash.
- Prototype reference: `~/artifacts/general/ember-island-prototype.html`.

## Review checklist (apply before calling UI work done)

Adapted from the generic five-axis review (correctness, readability, architecture, security, performance) plus Orion motion rules:

1. Does it follow the pill/card language and reuse `Kit` pieces instead of inventing new ones?
2. Any emoji, stock Material widget, or Compose/AppCompat sneaked in? Remove it.
3. Are 0..1 springs ×1000-scaled, interruptible, and frequency-appropriate? Motion on a 100+/day action is a finding; delete it first, shrink it second (Emil Kowalski's remedial hierarchy).
4. Does the change break the `+` drop lifecycle (panel swallow / `dripWhenPill` / `setHomeKey` re-drip)?
5. Does it jump the pill (bottom settle) or fight the IME freeze? The pill never jumps; content insets instead.
6. Verified **on device** (screenshot via rish, see osiris-build skill) — never judge layout from code alone.

## Don't use for

- Web page content, injected JS, or adblock behaviour → `webview-adblock` skill.
- Build/release problems → `osiris-build` skill.
- Generic web design advice (Tailwind, shadcn, CSS easing tables) — it does not transfer to Android Views/DynamicAnimation.
