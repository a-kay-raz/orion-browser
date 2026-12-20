// Orion media watcher: tells the island when the page plays or pauses audio/video,
// and lets the island toggle playback. Top frame only (the island can only control that).
// Runs inside the page-script wrapper (PageScripts.kt): `__emberMedia` is the private bridge,
// `__emberToggleKey` the hidden name the app calls to play / pause.
(function () {
  'use strict';
  if (window.top !== window) return;
  var bridge = __emberMedia;
  if (!bridge) return;
  var last = null;

  // Background play: only spoof visibility/focus while media is actively playing or popped out.
  try {
    if (bridge.bg && bridge.bg()) {
      var origHidden = Object.getOwnPropertyDescriptor(Document.prototype, 'hidden');
      var origVis = Object.getOwnPropertyDescriptor(Document.prototype, 'visibilityState');
      var origWHidden = Object.getOwnPropertyDescriptor(Document.prototype, 'webkitHidden');
      var origWVis = Object.getOwnPropertyDescriptor(Document.prototype, 'webkitVisibilityState');
      var origHasFocus = Document.prototype.hasFocus;
      var activeMedia = function () { return Boolean(popped) || anyPlaying(); };
      Object.defineProperty(Document.prototype, 'hidden', { get: function () { return activeMedia() ? false : (origHidden && origHidden.get ? origHidden.get.call(this) : false); }, configurable: true });
      Object.defineProperty(Document.prototype, 'visibilityState', { get: function () { return activeMedia() ? 'visible' : (origVis && origVis.get ? origVis.get.call(this) : 'visible'); }, configurable: true });
      Object.defineProperty(Document.prototype, 'webkitHidden', { get: function () { return activeMedia() ? false : (origWHidden && origWHidden.get ? origWHidden.get.call(this) : false); }, configurable: true });
      Object.defineProperty(Document.prototype, 'webkitVisibilityState', { get: function () { return activeMedia() ? 'visible' : (origWVis && origWVis.get ? origWVis.get.call(this) : 'visible'); }, configurable: true });
      Document.prototype.hasFocus = function () { return activeMedia() ? true : origHasFocus.call(this); };
      ['visibilitychange', 'webkitvisibilitychange'].forEach(function (t) { document.addEventListener(t, function (e) { if (activeMedia()) e.stopImmediatePropagation(); }, true); });
      ['blur', 'pagehide', 'freeze'].forEach(function (t) { window.addEventListener(t, function (e) { if (activeMedia() && (e.target === window || e.target === document)) e.stopImmediatePropagation(); }, true); });
    }
  } catch (_) {}

  // Remember the page's own next / previous / play / pause handlers for the notification buttons.
  var handlers = {};
  try {
    var ms0 = navigator.mediaSession, set0 = ms0.setActionHandler.bind(ms0);
    ms0.setActionHandler = function (a, h) { handlers[a] = h; return set0(a, h); };
  } catch (_) {}

  function all() { return Array.prototype.slice.call(document.querySelectorAll('video,audio')); }
  function anyPlaying() { return all().some(function (m) { return !m.paused && !m.ended; }); }
  function title() {
    var t = document.title || location.hostname;
    var ms = navigator.mediaSession && navigator.mediaSession.metadata;
    if (ms && ms.title) t = ms.title;
    return t;
  }

  // largest Media Session artwork, for the island's picture tile
  function sendArt() {
    try {
      var md = navigator.mediaSession && navigator.mediaSession.metadata;
      if (!md || !md.artwork || !md.artwork.length || !bridge.art) return;
      var best = md.artwork[md.artwork.length - 1];
      if (best && best.src) bridge.art(new URL(best.src, location.href).href);
    } catch (_) {}
  }

  function onEvent(e) {
    var m = e.target;
    if (!(m instanceof HTMLMediaElement)) return;
    // Ignore muted autoplay previews (feeds, hover previews).
    if (m.muted && (e.type === 'play' || e.type === 'playing')) return;
    if (e.type === 'play' || e.type === 'playing') {
      last = m; bridge.state(true, title()); setTimeout(sendArt, 800); watch();
      try { if (bridge.video) bridge.video(m instanceof HTMLVideoElement ? m.videoWidth : 0, m instanceof HTMLVideoElement ? m.videoHeight : 0); } catch (_) {}
    }
    else if (!anyPlaying()) bridge.state(false, title());
  }
  // music players change track (and artwork) without a new play event: check while playing
  var timer = 0, lastTitle = '';
  function watch() {
    if (timer) return;
    timer = setInterval(function () {
      if (!anyPlaying()) { clearInterval(timer); timer = 0; return; }
      var t = title();
      if (t !== lastTitle) { lastTitle = t; bridge.state(true, t); }
      sendArt();
    }, 2000);
  }
  ['play', 'playing', 'pause', 'ended'].forEach(function (t) { document.addEventListener(t, onEvent, true); });
  // sites like YouTube start muted and you unmute: that's when it really starts playing for you
  document.addEventListener('volumechange', function (e) {
    var m = e.target;
    if (m instanceof HTMLMediaElement && !m.muted && !m.paused && !m.ended) onEvent({ type: 'playing', target: m });
  }, true);

  // While Orion keeps media going (video popped out, or playing with Orion in the background), a
  // pause the page asks for by itself is ignored: some sites pause on purpose when you leave.
  // Orion's own controls (notification, pill) still pause.
  var held = false, ours = false;
  var realPause = HTMLMediaElement.prototype.pause;
  HTMLMediaElement.prototype.pause = function () {
    if (held && !ours && !this.paused && !this.ended) return;
    return realPause.apply(this, arguments);
  };
  function mine(f) { ours = true; try { f(); } finally { ours = false; } }
  // letting go waits a moment: sites fire their queued "you left" pause right as you come back
  var letGo = 0;
  function hold(on) {
    clearTimeout(letGo);
    if (on) held = true; else letGo = setTimeout(function () { held = false; }, 1500);
  }

  function toggle() {
    var playing = all().filter(function (m) { return !m.paused && !m.ended; });
    if (playing.length) mine(function () { playing.forEach(function (m) { m.pause(); }); });
    else { var m = last || all()[0]; if (m) m.play(); }
  }
  function act(a) {
    if (handlers[a]) { try { mine(function () { handlers[a]({ action: a }); }); return; } catch (_) {} }
    var m = last || all()[0];
    if (!m) return;
    if (a === 'play') m.play(); else if (a === 'pause') mine(function () { m.pause(); });
    else if (a === 'nexttrack') m.currentTime = Math.min((m.duration || 1e9), m.currentTime + 10);
    else if (a === 'previoustrack') m.currentTime = Math.max(0, m.currentTime - 10);
  }

  // The video fills the window for the popup (picture-in-picture), and goes back after.
  var popped = null, oldCss = '', oldRoot = '', home = null;
  function pop(on) {
    if (on) {
      if (popped) return;
      var v = last instanceof HTMLVideoElement ? last : all().filter(function (x) { return x instanceof HTMLVideoElement && !x.paused; })[0];
      if (!v) return;
      popped = v; oldCss = v.style.cssText; hold(true);
      // only the video shows: everything else turns invisible (visibility can be switched back on
      // for one child), on black
      var de = document.documentElement;
      oldRoot = de.style.cssText;
      de.style.cssText += ';visibility:hidden!important;background:#000!important;overflow:hidden!important';
      v.style.cssText += ';visibility:visible!important;position:fixed!important;left:0!important;top:0!important;width:100vw!important;height:100vh!important;' +
        'max-width:none!important;max-height:none!important;z-index:2147483647!important;background:#000!important;object-fit:contain!important;transform:none!important;margin:0!important';
      // lift the video out of the page's own (often transformed) boxes to the top of the document,
      // so "fixed" means the whole window; moved in one step, it keeps playing
      home = [v.parentNode, v.nextSibling];
      var was = !v.paused;
      de.appendChild(v);
      // the move (or the site's own player reacting to it) can pause it: keep it going
      if (was) [60, 500].forEach(function (d) { setTimeout(function () { if (popped === v && v.paused) v.play().catch(function () {}); }, d); });
    } else if (popped) {
      var p = popped; popped = null; hold(false);
      var going = !p.paused;
      if (home && home[0]) home[0].insertBefore(p, home[1] && home[1].parentNode === home[0] ? home[1] : null);
      if (going) [60, 500].forEach(function (d) { setTimeout(function () { if (p.paused) p.play().catch(function () {}); }, d); });
      p.style.cssText = oldCss; document.documentElement.style.cssText = oldRoot; home = null;
    }
  }
  try {
    Object.defineProperty(window, __emberToggleKey, { value: toggle });
    Object.defineProperty(window, __emberToggleKey + 'a', { value: act });
    Object.defineProperty(window, __emberToggleKey + 'p', { value: pop });
    Object.defineProperty(window, __emberToggleKey + 'h', { value: hold });
  } catch (e) {}
})();
