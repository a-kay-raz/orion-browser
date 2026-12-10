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
    if (e.type === 'play' || e.type === 'playing') { last = m; bridge.state(true, title()); setTimeout(sendArt, 800); watch(); }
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
  try { Object.defineProperty(window, __emberToggleKey, { value: toggle }); } catch (e) {}
})();
