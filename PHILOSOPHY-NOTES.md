# OSIRIS — philosophy notes (from code @ 99f70e8, main)

Clone: `/home/gourav/osiris-browser` · package still `app.ember.browser` (Ember→Orion→OSIRIS)
3 MB bet, no accounts/sync: System WebView engine + Rust adblock + userscript/WebExt host,
all inside ONE bottom pill. No toolbar. Plain Views (no Compose/AppCompat), minSdk 26.

## 1. System WebView engine
- `BrowserActivity.ensureWebView()` (:1300): one `WebView` per live tab, `WebViewClient` (`Client`)
  + `WebChromeClient` (`Chrome`). Settings: JS+DOM on, zoom on (no on-screen controls),
  multi-windows on but `javaScriptCanOpenWindowsAutomatically=false` (popup policy enforced in
  `onCreateWindow`), `allowFileAccess/ContentAccess=false`, mixed-content COMPATIBILITY.
- Feature-gated via `androidx.webkit:1.18.0` `WebViewFeature.isFeatureSupported(...)` everywhere:
  DOCUMENT_START_SCRIPT, MULTI_PROFILE (incognito profile, deleted when last incognito closes;
  fallback LOAD_NO_CACHE), USER_AGENT_METADATA/Client Hints, WEB_AUTHENTICATION (passkeys, only
  if CREDENTIAL_MANAGER_SET_ORIGIN granted — else WebView crashes), ALGORITHMIC_DARKENING.
- Memory: max 5 live WebViews (3 if memoryClass<256, 2 low-RAM); LRU tabs `saveState(Bundle)`→
  destroy→`restoreState` on wake; current+media never sleep (:1199-1228). `onRenderProcessGone` recreates.
- `PageScripts.main`: single document-start script (cosmetic+media+scroll+focus in a closure).
  Bridges (`addJavascriptInterface`) get RANDOM per-launch names and are deleted from `window`
  before page scripts run — sites/ad-iframes can't detect/call them (exceptions: download bridge
  token-gated, `__emberHome` only on file:///android_asset). Fallback: evaluateJavascript on commit.
- HTTPS-first in `shouldOverrideUrlLoading` (:1980): http→https upgrade; https→http redirect or
  SSL/connect error ⇒ remember host http-only (`Prefs`), other failure ⇒ http this session only.
  Non-web schemes ⇒ `leaveForApp()` (intent:// etc). Back-bounce redirect pages skipped (:1975).

## 2. Extensions support (3 tiers, one host: ext/Extensions.kt 2189 LOC)
- Tier 1 userscripts `.user.js`: @match/@include/@exclude/@grant parsing (ExtMeta), GM_* shim
  (storage sync-cached, GM_addStyle, menu commands, GM_xmlhttpRequest, download/notify/clipboard/
  openInTab). Isolated world per ext (`getExecutionWorld("osiris_ext_<id>")` + WebMessageListener
  bridge) preferred; sealed PAGE_WORLD fallback for `@grant none`. SPA-route re-matching.
- Tier 1 userstyles `.user.css`: @-moz-document unwrapping, @var substitution, Stylus compiled
  OFFLINE in an air-gapped WebView (`UserCss.compileStylusBlocking`, assets/ext/stylus-renderer).
- Tier 2 WebExtensions MV2/MV3 `.crx/.xpi/.zip`: WebExtPkg strips CRX2/3 headers, zip-slip/bomb
  limits (25MB/1000 files/8MB), parses manifest+_locales, INSTALL-TIME compat gate — hard-rejects
  webRequestBlocking/nativeMessaging/proxy/debugger/cookies/identity/offscreen/devtools_page/
  chrome_url_overrides; warns on partial (alarms/contextMenus/scripting/...).
  WebExtShim generates chrome.*/browser.* (storage local/sync/session+onChanged, runtime
  sendMessage/connect ports, tabs query/create/sendMessage, action badge/title, i18n, alarms,
  commands, contextMenus, scripting...). WebExtBgHost: hidden WebView per ext runs MV3
  service_worker-as-window / MV2 scripts/page, 5-min idle sleep, crash backoff ×3.
  Popups via `Peek(popupMode=true)`. DNR (WebExtDnr, pure-Kotlin): block/allow/redirect(extensionPath
  +url)/upgradeScheme, priority + MV3 tie-break allow>redirect>block; modifyHeaders UNSUPPORTED
  (awaits androidx.webkit header-interceptor). Stores: GreasyFork/UserStyles/OpenUserJS/GitHub +
  AMO (.xpi) + CWS (clients2 CRX3) — ExtStoreParser/ExtStoreScreen.
- Security boundary: virtual origin `https://<id>.ext.osiris.invalid/` served in `shouldInterceptRequest`
  BEFORE adblock; `ownerExtId` derived only from the Kotlin WebView instance (non-null only on
  bg/popup/options WebViews, null on tabs ⇒ page contexts get only `web_accessible_resources`).
  GM_xhr / wx.fetch: @connect/host_permissions enforced EVERY redirect hop, credentials stripped
  cross-origin, DNS pinned to verified public IPs (SSRF), exec only on main thread via replyProxy.

## 3. Adblock + redirect block
- Rust: `rust/adblock-jni` = Brave adblock-rust 0.13 (default-features off: no single-thread ⇒
  Engine:Sync, compile-time assert) via JNI opaque jlong handles. Lists (Adblock.kt:40):
  EasyList, EasyPrivacy, Peter Lowe, 5 uBO lists (trusted=PermissionMask bit1 ⇒ trusted-* scriptlets
  only from them), + cookie lists iff hideCookieBanners. ETag/304 cached, compiled engine serialized
  to `filesDir/adblock/engine-v4.dat` (ENGINE_FORMAT bump = rebuild), resources re-added after
  every deserialize (adblock-rust doesn't serialize them).
- Network: `shouldInterceptRequest` order = Extensions.intercept (virtual origin) →
  DNR interceptDnr → Adblock.intercept. Main-frame NEVER blocked. Blocked ⇒ empty 200 text/plain
  + `Access-Control-Allow-Origin:*` (uBO-style harmless failure); `$redirect=` ⇒ native returns
  `data:` stub served as-is so pages expecting the script don't break. Resource TYPE isn't reported
  by WebView ⇒ inferred (Sec-Fetch-Dest > Accept > extension), fragment stripped, per-site opt-out.
- Cosmetic: cosmetic.js at document-start — hide selectors, scriptlets (`##+js`), procedural
  (:has-text/:upward/:xpath/:remove/:style...), batched generic class/id. Strict CSP/Trusted-Types
  refusal ⇒ `cspBlocked` ⇒ origin remembered (Prefs.cspOrigins) ⇒ scriptlets re-registered as the
  APP's own document-start script (CSP-exempt). uBO resources generated by tools/gen-resources.mjs.
- Redirect blocking = 3 separate layers: (a) adblock $redirect stubs above; (b) DNR redirect/
  upgradeScheme — subresources in interceptDnr (local extensionPath served from pkg/, external ⇒
  only via main-frame path), main-frame in shouldOverrideUrlLoading via dnrMainFrameRedirect;
  NOTE DNR `Allow` returns null ⇒ falls through to adblock (allow only wins INSIDE DNR);
  (c) navigation: HTTPS upgrade/downgrade memory, back-bounce skip, popup blocking
  (javaScriptCanOpenWindowsAutomatically=false + onCreateWindow gesture check).

## 4. Design language, animation, UX
- Doctrine (AGENTS.md): One UI 9.5 live pill. ONE control at bottom, no toolbar. Pure-black capsule,
  rounded-square site-colour tile (60dp wide `TILE_W` > height) flush-left, bold white title
  (Unbounded variable weight — `Kit.funky` quantizes to 50s), thin `( )` brackets tinted with the
  NEIGHBOUR tab's colour (affordance = what's on the other side). Line icons only (Lucide→VD),
  never emoji (Kit.glyph maps legacy emoji strings to icons). Inter for UI text (same on all phones).
- Themes (Widgets.kt Palette): BLACK (default, pure black/#1C1C1E big), WHITE (#FFF/#F4F4F6 grey bg),
  PAPER (parchment #EFE4CA, system serif, grain, paper.js darkens sites) — Palette.load() recreates.
  Site colour: page theme-color else stable warm hash. Island fills with site colour while reading.
- Island.kt (1458 LOC): 10 faces IDLE/MINI/MEDIA/DOWNLOAD/FLASH/ASK/FIND/ADDRESS/SHIELD/ACTIONS —
  one capsule morphs (target w/h per face, card springs width+height; big faces SMOOTH damping,
  small BOUNCY). Gestures: tap=address, swipe-down=search, ←/→=tabs, ↑=Wallet tabs, hold=ACTIONS
  grid. `+` button is a liquid metaball drip OFF the pill (`dropT` 0..1 spring ×1000 — DynamicAnimation
  stalls <1 unit), neck drawn in dispatchDraw, snaps→wobble, swallowed by panels, re-drips on home.
  All toasts/prompts go through `island.flash/ask` — no Android Toasts/dialogs in normal flow.
- Motion.kt: EVERYTHING is a spring (`View.spring()`, retargetable keeping velocity, per-view slot
  map). Presets STIFF 520 / SOFT 300, BOUNCY 0.68 / SMOOTH 0.85. Press = scale 0.94-0.95 squish.
  Haptics vocabulary: tick/tap/open/long/confirm/reject/threshold. Non-spring anims use One UI
  `Kit.EASE` PathInterpolator(0.2,0,0,1). Wallet tabs: translation/scale ONLY (no relayout ⇒ all
  springs): deck/focus/spread/gather/saved-shelf states. Panels: blur webContainer (RenderEffect,
  API31+) behind open sheets/faces. Island lifts over site bottom-bars (scroll.js elementsFromPoint).
- Home stays minimal: clock (3 styles, tap cycles) + date; widgets opt-in (Settings). No accounts/sync.
