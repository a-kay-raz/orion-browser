// Dark pages: pure black AMOLED webpages. Page surfaces go #000, cards/panels/inputs a step
// above it (#0A0A0A-#121212) so separation survives, text light. Pictures and videos keep
// their colours; no invert filter, so already-dark sites are not double-darkened. Uses a
// constructed stylesheet, which a site's Content-Security-Policy can't refuse. The app fills
// in __AMOLED_NAME__ (a random per-launch window key, like the bridges) and __AMOLED_ON__.
(function(){
  if (location.protocol === 'file:') return;
  if (window['__AMOLED_NAME__']) { window['__AMOLED_NAME__'](__AMOLED_ON__); return; }
  var CSS = 'html{background:#000!important;color-scheme:dark!important}' +
    'html,body{background-color:#000!important;background-image:none!important}' +
    '*,*::before,*::after{color:#E8E8E8!important;background-color:#000!important;' +
    'border-color:#2B2B2B!important;text-shadow:none!important;box-shadow:none!important}' +
    'main,header,footer,nav,section,article,aside{background-image:none!important}' +
    // cards and bars a step above pure black, so they still read as surfaces
    'header,footer,nav,[class*="card" i],[class*="panel" i],[class*="modal" i],[class*="dialog" i],' +
    '[class*="menu" i],[class*="dropdown" i],[class*="toolbar" i],[class*="header" i],[class*="footer" i]' +
    '{background-color:#0A0A0A!important}' +
    'input,textarea,select,button,[role="button"]{background-color:#121212!important;color:#F2F2F2!important}' +
    'a,a *{color:#8AB4F8!important}' +
    // icons drawn as a colour through a mask stay visible as light ink
    '[class*="icon" i]:empty,[class*="icon" i]:empty::before,[class*="icon" i]::before,i:empty,span:empty[style*="mask"]{background-color:#E8E8E8!important}' +
    'img,canvas,picture,iframe,embed,object{background-color:transparent!important}' +
    'video{background-color:#000!important}:fullscreen{background-color:#000!important}' +
    'svg,svg *{background-color:transparent!important}' +
    '::selection{background:#2B2B2B!important;color:#FFF!important}' +
    '::-webkit-scrollbar{background:#000!important}::-webkit-scrollbar-thumb{background:#333!important}';
  var sheet = null, styleEl = null;
  function apply(){
    if (sheet || styleEl) return;
    try { sheet = new CSSStyleSheet(); sheet.replaceSync(CSS);
      document.adoptedStyleSheets = document.adoptedStyleSheets.concat([sheet]); }
    catch(e){ sheet = null; styleEl = document.createElement('style'); styleEl.textContent = CSS;
      (document.head || document.documentElement).appendChild(styleEl); }
  }
  function remove(){
    if (sheet) { document.adoptedStyleSheets = document.adoptedStyleSheets.filter(function(s){ return s !== sheet; }); sheet = null; }
    if (styleEl) { styleEl.remove(); styleEl = null; }
  }
  try { Object.defineProperty(window, '__AMOLED_NAME__', { value: function(on){ if (on) apply(); else remove(); } }); } catch(e){}
  if (__AMOLED_ON__) {
    if (document.documentElement) apply();
    else document.addEventListener('readystatechange', apply, {once: true});
  }
})();
