// Dark pages: pure black AMOLED webpages, done properly.
// Layer 1 (instant, document-start): a constructed stylesheet — page background #000,
// color-scheme dark, sane defaults for text/links/forms/code/tables. A site's CSP
// can't refuse a constructed stylesheet.
// Layer 2 (JS recolour): walks elements and fixes computed colours in place —
//   neutral light surfaces -> #000 / #0A0A0A / #121212 (AMOLED steps),
//   coloured surfaces (buttons, badges, banners) -> same hue, darkened, NOT flattened,
//   dark text -> light (hue kept), light borders -> subtle dark, shadows softened.
// Already-dark sites are not double-darkened: dark coloured surfaces and light text are
// left alone, only neutral greys are pushed to pure black. Media is never touched and
// there is no invert filter. Runs in every frame (document-start registration), so
// cross-origin iframes get their own copy; canvas contents themselves can't change.
// The app fills in __AMOLED_NAME__ (random per-launch window key) and __AMOLED_ON__.
(function(){
  if (location.protocol === 'file:') return;
  if (window['__AMOLED_NAME__']) { window['__AMOLED_NAME__'](__AMOLED_ON__); return; }

  var CSS =
    'html{background:#000!important;color-scheme:dark!important}' +
    'html,body{background-color:#000!important;color:#E8E8E8!important}' +
    'body{color:#E8E8E8}' +
    'a{color:#8AB4F8}a:visited{color:#C58AF9}' +
    'input,textarea,select{background-color:#121212!important;color:#F2F2F2!important;border-color:#2B2B2B!important}' +
    'input::placeholder,textarea::placeholder{color:#9A9A9A!important;opacity:1!important}' +
    'pre,code,kbd,samp{background-color:#0A0A0A!important;color:#E8E8E8!important}' +
    'th{background-color:#0A0A0A!important}td,th{border-color:#242424!important}' +
    'hr{border-color:#2B2B2B!important;background-color:#2B2B2B!important}' +
    'blockquote{border-left-color:#333!important;color:#CFCFCF}' +
    '::selection{background:#2F4A7A!important;color:#FFF!important}' +
    '::-webkit-scrollbar{background:#000!important}::-webkit-scrollbar-thumb{background:#2E2E2E!important;border-radius:8px}' +
    'img,canvas,picture,iframe,embed,object{background-color:transparent!important}' +
    'video{background-color:#000!important}:fullscreen{background-color:#000!important}' +
    'svg{background-color:transparent!important}';

  var sheet = null, styleEl = null, observer = null, on = false;
  var touched = [], originals = (typeof WeakMap !== 'undefined') ? new WeakMap() : null;
  var queue = [], queued = (typeof WeakSet !== 'undefined') ? new WeakSet() : null, scheduled = false;

  function parse(c){
    if (!c) return null;
    var m = c.match(/rgba?\(([^)]+)\)/);
    if (!m) return null;
    var p = m[1].split(',').map(function(x){ return parseFloat(x); });
    if (p.length < 3 || isNaN(p[0])) return null;
    return { r:p[0], g:p[1], b:p[2], a:(p.length > 3 && !isNaN(p[3])) ? p[3] : 1 };
  }
  function lum(c){ return (0.2126*c.r + 0.7152*c.g + 0.0722*c.b) / 255; }
  function sat(c){
    var mx = Math.max(c.r,c.g,c.b), mn = Math.min(c.r,c.g,c.b);
    return mx === 0 ? 0 : (mx - mn) / mx;
  }
  function rgba(c, a){ return 'rgba(' + Math.round(c.r) + ',' + Math.round(c.g) + ',' + Math.round(c.b) + ',' + a + ')'; }
  // Scale a colour to a target luminance, keeping hue ratios.
  function toLum(c, target){
    var l = lum(c); if (l <= 0.001) return { r:target*255, g:target*255, b:target*255 };
    var k = target / l, mx = Math.max(c.r,c.g,c.b) * k;
    if (mx > 255) k *= 255 / mx;
    return { r:c.r*k, g:c.g*k, b:c.b*k };
  }

  var SKIP = { IMG:1, VIDEO:1, CANVAS:1, PICTURE:1, SVG:1, IFRAME:1, EMBED:1, OBJECT:1,
               SOURCE:1, TRACK:1, SCRIPT:1, STYLE:1, LINK:1, META:1, BR:1, WBR:1, AREA:1, MAP:1 };
  var CARD = /card|panel|modal|dialog|menu|dropdown|toolbar|header|footer|sheet|popover|toast|banner|box|tile|item|row/i;

  function remember(el){
    if (originals && !originals.has(el)) { originals.set(el, el.getAttribute('style')); touched.push(el); }
  }
  function set(el, prop, val){
    remember(el);
    try { el.style.setProperty(prop, val, 'important'); } catch(e){}
  }

  function fix(el){
    if (!el || el.nodeType !== 1 || SKIP[el.tagName]) return;
    var cs;
    try { cs = getComputedStyle(el); } catch(e){ return; }
    if (!cs) return;

    // ---- background
    var bg = parse(cs.backgroundColor);
    if (bg && bg.a > 0.05) {
      var bl = lum(bg), bs = sat(bg);
      if (bs > 0.28 && bl > 0.03) {
        // coloured surface: keep the hue, darken only if it's bright
        if (bl > 0.22) set(el, 'background-color', rgba(toLum(bg, 0.17), bg.a));
      } else if (bl > 0.5) {
        // light neutral: pure black, cards/panels one step up
        var cls = (typeof el.className === 'string') ? el.className : '';
        var card = CARD.test(cls) || el.tagName === 'HEADER' || el.tagName === 'FOOTER' || el.tagName === 'NAV';
        set(el, 'background-color', card ? 'rgba(10,10,10,' + bg.a + ')' : 'rgba(0,0,0,' + bg.a + ')');
      } else if (bl > 0.09) {
        set(el, 'background-color', 'rgba(10,10,10,' + bg.a + ')');   // mid grey -> near black
      } else if (bl > 0.004) {
        set(el, 'background-color', 'rgba(0,0,0,' + bg.a + ')');       // dark grey -> pure black
      }
    }

    // ---- text
    var fg = parse(cs.color);
    if (fg && fg.a > 0.05) {
      var fl = lum(fg), fs = sat(fg);
      if (fl < 0.35) {
        if (fs > 0.3) set(el, 'color', rgba(toLum(fg, 0.62), fg.a));            // coloured text: hue kept, lifted
        else if (fl < 0.16) set(el, 'color', 'rgba(232,232,232,' + fg.a + ')'); // primary text
        else set(el, 'color', 'rgba(168,168,168,' + fg.a + ')');                // secondary/muted, still readable
      }
    }

    // ---- borders: light neutral -> subtle; coloured kept (darkened if bright)
    var bc = parse(cs.borderTopColor);
    if (bc && bc.a > 0.05 && cs.borderTopWidth !== '0px') {
      var bcl = lum(bc);
      if (sat(bc) <= 0.28 && bcl > 0.12) set(el, 'border-color', 'rgba(43,43,43,' + bc.a + ')');
      else if (sat(bc) > 0.28 && bcl > 0.4) set(el, 'border-color', rgba(toLum(bc, 0.3), bc.a));
    }

    // ---- shadows read as grey smears on black; soften, keep focus outline alone
    if (cs.boxShadow && cs.boxShadow !== 'none') set(el, 'box-shadow', 'none');
    if (cs.textShadow && cs.textShadow !== 'none') set(el, 'text-shadow', 'none');

    if (el.shadowRoot) enqueue(el.shadowRoot);
  }

  function enqueue(root){
    if (!root) return;
    var els;
    try { els = root.querySelectorAll ? root.querySelectorAll('*') : []; } catch(e){ return; }
    for (var i = 0; i < els.length; i++) {
      if (queued && queued.has(els[i])) continue;
      if (queued) queued.add(els[i]);
      queue.push(els[i]);
    }
    schedule();
  }
  function schedule(){
    if (scheduled || !on) return;
    scheduled = true;
    var step = function(){
      scheduled = false;
      if (!on) { queue.length = 0; return; }
      var n = Math.min(queue.length, 350);   // chunked: no long task, no scroll jank
      for (var i = 0; i < n; i++) fix(queue.shift());
      if (queue.length) schedule();
    };
    if (window.requestAnimationFrame) requestAnimationFrame(step); else setTimeout(step, 16);
  }

  function apply(){
    if (on) return; on = true;
    try { sheet = new CSSStyleSheet(); sheet.replaceSync(CSS);
      document.adoptedStyleSheets = document.adoptedStyleSheets.concat([sheet]); }
    catch(e){ sheet = null; styleEl = document.createElement('style'); styleEl.textContent = CSS;
      (document.head || document.documentElement).appendChild(styleEl); }
    var start = function(){
      if (!on) return;
      if (document.documentElement) fix(document.documentElement);
      if (document.body) { fix(document.body); enqueue(document.body); }
      if (window.MutationObserver && document.body && !observer) {
        observer = new MutationObserver(function(muts){
          for (var i = 0; i < muts.length; i++) {
            var m = muts[i];
            if (m.type === 'childList') {
              for (var j = 0; j < m.addedNodes.length; j++) {
                var nd = m.addedNodes[j];
                if (nd.nodeType === 1) { if (queued) queued.delete(nd); queue.push(nd); enqueue(nd); }
              }
            } else if (m.type === 'attributes' && m.target.nodeType === 1) {
              if (queued) queued.delete(m.target);
              queue.push(m.target);
            }
          }
          schedule();
        });
        // class changes only: our own inline-style writes must not retrigger us
        observer.observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['class'] });
      }
    };
    if (document.body) start();
    else document.addEventListener('DOMContentLoaded', start, { once: true });
    // late-rendered apps: a couple of extra passes, observer covers the rest
    setTimeout(function(){ if (on && document.body) enqueue(document.body); }, 600);
    setTimeout(function(){ if (on && document.body) enqueue(document.body); }, 2000);
  }

  function remove(){
    on = false;
    if (observer) { observer.disconnect(); observer = null; }
    queue.length = 0;
    if (sheet) { document.adoptedStyleSheets = document.adoptedStyleSheets.filter(function(s){ return s !== sheet; }); sheet = null; }
    if (styleEl) { styleEl.remove(); styleEl = null; }
    for (var i = 0; i < touched.length; i++) {
      var el = touched[i], orig = originals ? originals.get(el) : null;
      try { if (orig == null) el.removeAttribute('style'); else el.setAttribute('style', orig); } catch(e){}
    }
    touched = [];
    if (originals) originals = new WeakMap();
    if (queued) queued = new WeakSet();
  }

  try { Object.defineProperty(window, '__AMOLED_NAME__', { value: function(v){ if (v) apply(); else remove(); } }); } catch(e){}
  if (__AMOLED_ON__) apply();
})();
