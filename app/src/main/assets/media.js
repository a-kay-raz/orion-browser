// Orion media watcher: tells the island when the page plays or pauses audio/video,
// and lets the island toggle playback. Runs in EVERY frame: most players live in an
// iframe, and a top-frame-only watcher meant no island, no PiP and no background play
// for them. Island commands reach the owning frame by polling the bridge (native
// evaluateJavascript only runs in the top frame).
// Runs inside the page-script wrapper (PageScripts.kt): `__emberMedia` is the private bridge,
// `__emberToggleKey` the hidden name the app calls to play / pause.
(function () {
  'use strict';
  var isTop = window.top === window;
  var bridge = __emberMedia;
  if (!bridge) return;
  var last = null;

  // Background play: pages that pause when they think nobody's looking (YouTube) keep playing.
  // The spoof is always installed but gated by bgOn, so flipping the Settings toggle takes
  // effect on pages already open (the app pushes the new value in) instead of needing a reload.
  // While off, every getter answers with the real value.
  var bgOn = false;
  try {
    bgOn = !!(bridge.bg && bridge.bg());
    var real = {};
    ['hidden', 'visibilityState', 'webkitHidden', 'webkitVisibilityState'].forEach(function (p) {
      var d = Object.getOwnPropertyDescriptor(Document.prototype, p);
      if (d && d.get) real[p] = d.get;
    });
    var realFocus = Document.prototype.hasFocus;
    function spoof(p, v) {
      if (!real[p]) return;
      Object.defineProperty(Document.prototype, p, {
        get: function () { return bgOn ? v : real[p].call(this); }, configurable: true
      });
    }
    spoof('hidden', false); spoof('visibilityState', 'visible');
    spoof('webkitHidden', false); spoof('webkitVisibilityState', 'visible');
    Document.prototype.hasFocus = function () { return bgOn ? true : realFocus.call(this); };
    ['visibilitychange', 'webkitvisibilitychange'].forEach(function (t) {
      document.addEventListener(t, function (e) { if (bgOn) e.stopImmediatePropagation(); }, true);
    });
    ['blur', 'pagehide', 'freeze'].forEach(function (t) {
      window.addEventListener(t, function (e) {
        if (bgOn && (e.target === window || e.target === document)) e.stopImmediatePropagation();
      }, true);
    });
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

  function bigEnough(m) {
    if (!(m instanceof HTMLVideoElement)) return true;   // audio has no picture to measure
    var r = m.getBoundingClientRect();
    return r.width >= 160 && r.height >= 90;   // feeds/ads/previews are smaller than a player
  }
  function reportSize(m) {
    try { if (bridge.video) bridge.video(m instanceof HTMLVideoElement ? m.videoWidth : 0, m instanceof HTMLVideoElement ? m.videoHeight : 0); } catch (_) {}
  }
  function onEvent(e) {
    var m = e.target;
    if (!(m instanceof HTMLMediaElement)) return;
    // Ignore muted autoplay previews (feeds, hover previews).
    if (m.muted && (e.type === 'play' || e.type === 'playing')) return;
    if (e.type === 'play' || e.type === 'playing') {
      if (!bigEnough(m)) return;
      last = m; bridge.state(true, title()); setTimeout(sendArt, 800); watch(); pollCmds();
      reportSize(m);
    }
    else {
      if (e.type === 'ended' && last === m) last = null;
      if (!anyPlaying()) bridge.state(false, title());
    }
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
  // videoWidth is often still 0 at 'play' (metadata not in yet): report again when it lands,
  // else PiP never learns the aspect ratio and refuses to pop out.
  ['loadedmetadata', 'canplay', 'resize'].forEach(function (t) {
    document.addEventListener(t, function (e) { if (e.target === last) reportSize(e.target); }, true);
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
    if (on) {
      held = true;
      // The app only holds while it believes media is playing: if the page still managed
      // to pause in the leave transition, start it again (a pause the user asked for
      // clears the app's playing state first, so this never overrides the user).
      if (last && last.paused && !last.ended) last.play().catch(function () {});
    } else letGo = setTimeout(function () { held = false; }, 1500);
  }

  function toggle() {
    var playing = all().filter(function (m) { return !m.paused && !m.ended && bigEnough(m); });
    if (playing.length) mine(function () { playing.forEach(function (m) { m.pause(); }); });
    else if (last) last.play().catch(function () {});
    // no last = the media lives in another frame; never start a random element here
  }
  function act(a) {
    if (a === 'toggle') { toggle(); return; }   // PiP window button
    if (handlers[a]) { try { mine(function () { handlers[a]({ action: a }); }); return; } catch (_) {} }
    var m = last;
    if (!m) return;
    if (a === 'play') m.play().catch(function () {}); else if (a === 'pause') mine(function () { m.pause(); });
    else if (a === 'nexttrack') m.currentTime = Math.min((m.duration || 1e9), m.currentTime + 10);
    else if (a === 'previoustrack') m.currentTime = Math.max(0, m.currentTime - 10);
  }

  // The video fills the window for the popup (picture-in-picture), and goes back after.
  var popped = null, oldCss = '', oldRoot = '', home = null;
  function pop(on) {
    if (!isTop) {
      // An iframe can't fill the window itself; hold playback and ask for fullscreen,
      // which the app shows inside the PiP window. If refused, the page pops as-is.
      hold(on);
      var fv = last instanceof HTMLVideoElement ? last : null;
      if (on && fv && fv.requestFullscreen) fv.requestFullscreen().catch(function () {});
      if (!on && document.fullscreenElement) document.exitFullscreen().catch(function () {});
      return;
    }
    if (on) {
      // YouTube's player owns its <video> (MSE + its own DOM): lifting it out breaks playback
      // for good. Hold it playing and let PiP show the page; the player sits at the top.
      if (/(^|\.)youtube\.com$/.test(location.hostname)) { hold(true); return; }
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
    } else if (/(^|\.)youtube\.com$/.test(location.hostname)) { hold(false); }
    else if (popped) {
      var p = popped; popped = null; hold(false);
      var going = !p.paused;
      if (home && home[0]) home[0].insertBefore(p, home[1] && home[1].parentNode === home[0] ? home[1] : null);
      if (going) [60, 500].forEach(function (d) { setTimeout(function () { if (p.paused) p.play().catch(function () {}); }, d); });
      p.style.cssText = oldCss; document.documentElement.style.cssText = oldRoot; home = null;
    }
  }
  // Island/notification commands for the frame that owns the media. The top frame also
  // gets them directly from native; polling there too would double-toggle, so top skips.
  var pollTimer = 0;
  function pollCmds() {
    if (isTop || pollTimer || !bridge.poll) return;
    pollTimer = setInterval(function () {
      if (!last) { clearInterval(pollTimer); pollTimer = 0; return; }
      var c = '';
      try { c = bridge.poll() || ''; } catch (_) {}
      if (!c) return;
      if (c === 'toggle') toggle();
      else if (c === 'hold1') hold(true);
      else if (c === 'hold0') hold(false);
      else if (c === 'pop1') pop(true);
      else if (c === 'pop0') pop(false);
      else act(c);
    }, 400);
  }
  try {
    Object.defineProperty(window, __emberToggleKey, { value: toggle });
    Object.defineProperty(window, __emberToggleKey + 'a', { value: act });
    Object.defineProperty(window, __emberToggleKey + 'p', { value: pop });
    Object.defineProperty(window, __emberToggleKey + 'h', { value: hold });
    Object.defineProperty(window, __emberToggleKey + 'b', { value: function (on) { bgOn = !!on; } });
  } catch (e) {}
})();
