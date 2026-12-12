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

  // Background play: pages that pause when they think nobody's looking (YouTube) keep playing.
  try {
    if (bridge.bg && bridge.bg()) {
      Object.defineProperty(Document.prototype, 'hidden', { get: function () { return false; }, configurable: true });
      Object.defineProperty(Document.prototype, 'visibilityState', { get: function () { return 'visible'; }, configurable: true });
      document.addEventListener('visibilitychange', function (e) { e.stopImmediatePropagation(); }, true);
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

  function toggle() {
    var playing = all().filter(function (m) { return !m.paused && !m.ended; });
    if (playing.length) playing.forEach(function (m) { m.pause(); });
    else { var m = last || all()[0]; if (m) m.play(); }
  }
  function act(a) {
    if (handlers[a]) { try { handlers[a]({ action: a }); return; } catch (_) {} }
    var m = last || all()[0];
    if (!m) return;
    if (a === 'play') m.play(); else if (a === 'pause') m.pause();
    else if (a === 'nexttrack') m.currentTime = Math.min((m.duration || 1e9), m.currentTime + 10);
    else if (a === 'previoustrack') m.currentTime = Math.max(0, m.currentTime - 10);
  }

  // The video fills the window for the popup (picture-in-picture), and goes back after.
  var popped = null, oldCss = '';
  function pop(on) {
    if (on) {
      var v = last instanceof HTMLVideoElement ? last : all().filter(function (x) { return x instanceof HTMLVideoElement && !x.paused; })[0];
      if (!v) return;
      popped = v; oldCss = v.style.cssText;
      v.style.cssText += ';position:fixed!important;left:0!important;top:0!important;width:100vw!important;height:100vh!important;' +
        'max-width:none!important;max-height:none!important;z-index:2147483647!important;background:#000!important;object-fit:contain!important;transform:none!important';
    } else if (popped) { popped.style.cssText = oldCss; popped = null; }
  }
  try {
    Object.defineProperty(window, __emberToggleKey, { value: toggle });
    Object.defineProperty(window, __emberToggleKey + 'a', { value: act });
    Object.defineProperty(window, __emberToggleKey + 'p', { value: pop });
  } catch (e) {}
})();
