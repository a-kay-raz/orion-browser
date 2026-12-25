// Orion media watcher: tells the island when the page plays or pauses audio/video,
// reports timeline position/duration for the notification seekbar, and lets the
// island / lock screen toggle, skip, and seek playback. Top frame only.
// Runs inside the page-script wrapper (PageScripts.kt): `__emberMedia` is the private bridge,
// `__emberToggleKey` the hidden name the app calls to play / pause.
(function () {
  'use strict';
  if (window.top !== window) return;
  var bridge = __emberMedia;
  if (!bridge) return;
  var last = null;

  // Background play: only spoof visibility/focus while media is actively playing or popped out.
  // Capture listeners live on `window` so they fire before any `document` listener.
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
      ['visibilitychange', 'webkitvisibilitychange'].forEach(function (t) {
        window.addEventListener(t, function (e) { if (activeMedia()) e.stopImmediatePropagation(); }, true);
      });
      ['blur', 'pagehide', 'freeze'].forEach(function (t) {
        window.addEventListener(t, function (e) { if (activeMedia() && (e.target === window || e.target === document)) e.stopImmediatePropagation(); }, true);
      });
    }
  } catch (_) {}

  // Remember the page's own next / previous / play / pause / seekto handlers for the notification controls.
  var handlers = {};
  try {
    var ms0 = navigator.mediaSession, set0 = ms0.setActionHandler.bind(ms0);
    ms0.setActionHandler = function (a, h) { handlers[a] = h; return set0(a, h); };
  } catch (_) {}

  function all() { return Array.prototype.slice.call(document.querySelectorAll('video,audio')); }
  function anyPlaying() { return all().some(function (m) { return !m.paused && !m.ended && !m.muted; }); }
  function activeEl() {
    var playing = all().filter(function (m) { return !m.paused && !m.ended && !m.muted; });
    return playing[0] || last || all()[0] || null;
  }
  function title() {
    var t = document.title || location.hostname;
    var ms = navigator.mediaSession && navigator.mediaSession.metadata;
    if (ms && ms.title) t = ms.title;
    return t;
  }

  var lastPosMs = -1, lastDurMs = -1, lastRate = -1, lastSentAt = 0;
  function sendProgress(force, el) {
    try {
      if (!bridge.progress) return;
      var m = el || activeEl();
      if (!m) return;
      var rawDur = m.duration;
      var durMs = (typeof rawDur === 'number' && isFinite(rawDur) && rawDur > 0) ? Math.round(rawDur * 1000) : 0;
      var rawPos = m.currentTime;
      var posMs = (typeof rawPos === 'number' && isFinite(rawPos) && rawPos >= 0) ? Math.round(rawPos * 1000) : 0;
      if (durMs > 0 && posMs > durMs) posMs = durMs;
      var rate = (typeof m.playbackRate === 'number' && isFinite(m.playbackRate) && m.playbackRate > 0) ? m.playbackRate : 1;
      var now = Date.now();
      var expected = (lastPosMs >= 0 && lastSentAt > 0 && !m.paused) ? lastPosMs + (now - lastSentAt) * lastRate : lastPosMs;
      if (!force && durMs === lastDurMs && rate === lastRate && Math.abs(posMs - expected) < 1500) return;
      lastPosMs = posMs; lastDurMs = durMs; lastRate = rate; lastSentAt = now;
      bridge.progress(posMs, durMs, rate);
    } catch (_) {}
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
    // Ignore muted autoplay previews (feeds, hover previews) unless this element is the active track.
    if (m.muted && m !== last) return;
    if (e.type === 'play' || e.type === 'playing') {
      last = m;
      bridge.state(true, title());
      sendProgress(true, m);
      setTimeout(sendArt, 800);
      watch();
      try { if (bridge.video) bridge.video(m instanceof HTMLVideoElement ? m.videoWidth : 0, m instanceof HTMLVideoElement ? m.videoHeight : 0); } catch (_) {}
    } else if (e.type === 'seeked' || e.type === 'loadedmetadata' || e.type === 'durationchange' || e.type === 'ratechange') {
      if (m === last || !m.paused) sendProgress(true, m);
    } else if (!anyPlaying()) {
      sendProgress(true, m);
      bridge.state(false, title());
    }
  }
  // music players change track (and artwork / duration) without a new play event: check while playing
  var timer = 0, lastTitle = '';
  function watch() {
    if (timer) return;
    timer = setInterval(function () {
      if (!anyPlaying()) { clearInterval(timer); timer = 0; return; }
      var t = title();
      if (t !== lastTitle) { lastTitle = t; bridge.state(true, t); sendProgress(true); }
      else sendProgress(false);
      sendArt();
    }, 2000);
  }
  ['play', 'playing', 'pause', 'ended', 'seeked', 'loadedmetadata', 'durationchange', 'ratechange'].forEach(function (t) {
    document.addEventListener(t, onEvent, true);
  });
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
  function act(a, arg) {
    if (a === 'seekto' && typeof arg === 'number' && isFinite(arg)) {
      var target = Math.max(0, arg);
      if (handlers['seekto']) {
        try { mine(function () { handlers['seekto']({ action: 'seekto', seekTime: target, fastSeek: false }); }); setTimeout(function () { sendProgress(true); }, 120); return; } catch (_) {}
      }
      var sm = activeEl();
      if (sm) {
        var max = (typeof sm.duration === 'number' && isFinite(sm.duration) && sm.duration > 0) ? sm.duration : target;
        sm.currentTime = Math.min(max, target);
        sendProgress(true, sm);
      }
      return;
    }
    if (handlers[a]) { try { mine(function () { handlers[a]({ action: a }); }); return; } catch (_) {} }
    var m = activeEl();
    if (!m) return;
    if (a === 'play') m.play(); else if (a === 'pause') mine(function () { m.pause(); });
    else if (a === 'nexttrack') { m.currentTime = Math.min((m.duration || 1e9), m.currentTime + 10); sendProgress(true, m); }
    else if (a === 'previoustrack') { m.currentTime = Math.max(0, m.currentTime - 10); sendProgress(true, m); }
  }

  // The video fills the window for the popup (picture-in-picture), and goes back after.
  var popped = null, oldCss = '', oldRoot = '', home = null;
  function pop(on) {
    if (on) {
      if (popped) return;
      var v = last instanceof HTMLVideoElement ? last : all().filter(function (x) { return x instanceof HTMLVideoElement && !x.paused; })[0];
      if (!v) return;
      popped = v; oldCss = v.style.cssText; hold(true);
      var de = document.documentElement;
      oldRoot = de.style.cssText;
      de.style.cssText += ';visibility:hidden!important;background:#000!important;overflow:hidden!important;margin:0!important;padding:0!important;transform:none!important';
      v.style.cssText += ';visibility:visible!important;opacity:1!important;display:block!important;position:fixed!important;left:0!important;top:0!important;right:0!important;bottom:0!important;width:100%!important;height:100%!important;' +
        'min-width:0!important;min-height:0!important;max-width:none!important;max-height:none!important;border:0!important;border-radius:0!important;padding:0!important;' +
        'z-index:2147483647!important;background:#000!important;object-fit:contain!important;transform:none!important;margin:0!important';
      home = [v.parentNode, v.nextSibling];
      var was = !v.paused;
      de.appendChild(v);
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
