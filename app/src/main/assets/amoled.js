// Dark pages: pure black AMOLED webpages, done properly.
// Layer 1 (instant, document-start): a constructed stylesheet — page background #000,
// color-scheme dark, sane defaults for text/links/forms/code/tables/dialogs. A site's
// CSP can't refuse a constructed stylesheet.
// Layer 2 (JS recolour): walks elements and fixes computed colours in place —
//   neutral light surfaces -> #000 / #0A0A0A / #121212 (AMOLED steps),
//   coloured surfaces (buttons, badges, banners) -> same hue, darkened, NOT flattened,
//   light gradients -> stops darkened (photo/sprite background-images untouched),
//   dark text -> light (hue kept), then a WCAG contrast-ratio check against the
//   effective background so coloured-on-coloured text stays readable,
//   light borders -> subtle dark, shadows removed, black SVG fills/strokes -> light.
// Already-dark sites are not double-darkened: dark coloured surfaces and light text are
// left alone, only neutral greys are pushed to pure black. No invert filter; images get
// a whisper of dimming only (brightness .94, site filters still win), video untouched.
// Runs in every frame (document-start registration), so cross-origin iframes get their
// own copy; canvas contents themselves can't change. Live toggle OFF restores the exact
// original inline styles (or the site's latest, if it changed them while we were on).
// The app fills in __AMOLED_NAME__ (random per-launch window key) and __AMOLED_ON__.
(function(){
  if (location.protocol === 'file:') return;
  if (window['__AMOLED_NAME__']) { window['__AMOLED_NAME__'](__AMOLED_ON__); return; }

  var CSS =
    'html{background:#000!important;color-scheme:dark!important}' +
    'html,body{background-color:#000!important;color:#E8E8E8!important}' +
    'body{color:#E8E8E8}' +
    'a{color:#8AB4F8}a:visited{color:#C58AF9}a:hover{color:#AECBFA}' +
    ':focus-visible{outline:2px solid #8AB4F8!important;outline-offset:1px}' +
    // buttons are left to the JS layer: a coloured primary button keeps its colour
    // (darkened, hue kept) instead of being flattened to #121212 here
    'input,textarea,select{background-color:#121212!important;color:#F2F2F2!important;border-color:#2B2B2B!important}' +
    'input,progress,meter{accent-color:#8AB4F8!important}' +
    'input::placeholder,textarea::placeholder{color:#9A9A9A!important;opacity:1!important}' +
    '[disabled],[aria-disabled="true"]{color:#6E6E6E!important}' +
    'pre,code,kbd,samp{background-color:#0A0A0A!important;color:#E8E8E8!important}' +
    'kbd{border-color:#333!important}' +
    'mark{background-color:#5A4A00!important;color:#FFE082!important}' +
    'th{background-color:#0A0A0A!important}td,th{border-color:#242424!important}' +
    'hr{border-color:#2B2B2B!important;background-color:#2B2B2B!important}' +
    'blockquote{border-left-color:#333!important;color:#CFCFCF}' +
    'dialog,[popover]{background-color:#0A0A0A!important;color:#E8E8E8!important;border-color:#2B2B2B!important}' +
    '::backdrop{background:rgba(0,0,0,.72)!important}' +
    'details,summary{border-color:#242424!important}' +
    'iframe{border-color:#242424!important}' +
    '[class*="skeleton" i],[class*="shimmer" i]{background-color:#111!important;background-image:none!important}' +
    '::selection{background:#2F4A7A!important;color:#FFF!important}' +
    '::-webkit-scrollbar{background:#000!important}::-webkit-scrollbar-thumb{background:#2E2E2E!important;border-radius:8px}' +
    // a whisper of dimming so white product shots don't glare on black; any site
    // filter (class selector) outranks this bare element rule and wins
    'img{filter:brightness(.94)}' +
    'img,canvas,picture,iframe,embed,object{background-color:transparent!important}' +
    'video{background-color:#000!important}:fullscreen{background-color:#000!important}' +
    'svg{background-color:transparent!important}';

  var sheet = null, styleEl = null, observer = null, on = false;
  var touched = [], originals = (typeof WeakMap !== 'undefined') ? new WeakMap() : null;
  var written = (typeof WeakMap !== 'undefined') ? new WeakMap() : null;  // last style attr we wrote
  var setProps = (typeof WeakMap !== 'undefined') ? new WeakMap() : null; // props we overrode, per element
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
  // WCAG relative luminance (linearised sRGB) — for contrast ratios, not thresholds
  function rel(c){
    function f(v){ v /= 255; return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4); }
    return 0.2126*f(c.r) + 0.7152*f(c.g) + 0.0722*f(c.b);
  }
  function contrast(a, b){
    var x = rel(a), y = rel(b);
    return (Math.max(x,y) + 0.05) / (Math.min(x,y) + 0.05);
  }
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
  function mix(c, t, k){ return { r:c.r+(t.r-c.r)*k, g:c.g+(t.g-c.g)*k, b:c.b+(t.b-c.b)*k }; }
  var BLACK = { r:0, g:0, b:0 }, WHITE = { r:255, g:255, b:255 };

  var SKIP = { IMG:1, VIDEO:1, CANVAS:1, PICTURE:1, IFRAME:1, EMBED:1, OBJECT:1,
               SOURCE:1, TRACK:1, SCRIPT:1, STYLE:1, LINK:1, META:1, BR:1, WBR:1, AREA:1, MAP:1 };
  var CARD = /card|panel|modal|dialog|menu|dropdown|toolbar|header|footer|sheet|popover|toast|banner|box|tile|item|row|cookie|consent|gdpr|skeleton|shimmer/i;
  // surfaces whose dark step is deliberate (CSS layer or a previous pass): keep, don't flatten to #000
  var KEEP = { INPUT:1, TEXTAREA:1, SELECT:1, BUTTON:1, PRE:1, CODE:1, KBD:1, SAMP:1, DIALOG:1 };

  function remember(el){
    if (originals && !originals.has(el)) { originals.set(el, el.getAttribute('style')); touched.push(el); }
  }
  function set(el, prop, val){
    remember(el);
    try { el.style.setProperty(prop, val, 'important'); } catch(e){ return; }
    if (setProps) {
      var ps = setProps.get(el) || [];
      if (ps.indexOf(prop) < 0) { ps.push(prop); setProps.set(el, ps); }
    }
    if (written) written.set(el, el.getAttribute('style'));
  }

  // What a background colour becomes on black, or null if it already reads fine.
  function darkBg(c, card){
    var l = lum(c), s = sat(c);
    if (c.r === c.g && c.g === c.b && (c.r === 0 || c.r === 10 || c.r === 18)) return null; // our own steps
    if (s > 0.28 && l > 0.03) return l > 0.22 ? toLum(c, 0.17) : null;  // coloured: hue kept, darkened if bright
    if (l > 0.5) return card ? { r:10, g:10, b:10 } : BLACK;            // light neutral
    if (l > 0.09) return { r:10, g:10, b:10 };                           // mid grey -> near black
    if (l > 0.004) return BLACK;                                          // dark grey -> pure black
    return null;
  }

  // Light gradients (hero washes, skeleton shimmers, button sheens): darken the stops.
  // Anything with a url() layer is a photo/sprite — left exactly as-is.
  function fixGradient(el, cs){
    var bi = cs.backgroundImage;
    if (!bi || bi === 'none' || bi.indexOf('gradient') < 0 || bi.indexOf('url(') >= 0) return;
    var changed = false;
    var out = bi.replace(/rgba?\([^)]+\)/g, function(m){
      var c = parse(m);
      if (!c || c.a < 0.05 || lum(c) <= 0.35) return m;
      changed = true;
      var d = darkBg(c, false) || BLACK;
      return rgba(d, c.a);
    });
    if (changed) set(el, 'background-image', out);
  }

  // Inline SVG: black fills/strokes vanish on black. currentColor follows the colour
  // fix; explicit dark paint becomes light, coloured paint is left alone.
  function fixSvg(el, cs){
    var fill = parse(cs.fill);
    if (fill && fill.a > 0.05 && sat(fill) <= 0.28 && lum(fill) < 0.35) set(el, 'fill', '#E8E8E8');
    var stroke = parse(cs.stroke);
    if (stroke && stroke.a > 0.05 && sat(stroke) <= 0.28 && lum(stroke) < 0.35) set(el, 'stroke', '#E8E8E8');
  }

  function hasText(el){
    for (var i = 0; i < el.childNodes.length; i++) {
      var n = el.childNodes[i];
      if (n.nodeType === 3 && n.nodeValue && n.nodeValue.trim()) return true;
    }
    return false;
  }
  // The background the text actually sits on, after our darkening (page is #000).
  function effectiveBg(el, own){
    if (own && own.a > 0.5) return own;
    var n = el.parentElement, hops = 0;
    while (n && hops++ < 8) {
      try {
        var c = parse(getComputedStyle(n).backgroundColor);
        if (c && c.a > 0.5) return darkBg(c, true) || c;
      } catch(e){ break; }
      n = n.parentElement;
    }
    return BLACK;
  }

  function fix(el){
    if (!el || el.nodeType !== 1) return;
    var cs;
    try { cs = getComputedStyle(el); } catch(e){ return; }
    if (!cs) return;
    if (typeof SVGElement !== 'undefined' && el instanceof SVGElement) { fixSvg(el, cs); return; }
    if (SKIP[el.tagName]) return;

    // mask icons: the background IS the ink — a dark one must go light, not black
    var mask = cs.webkitMaskImage || cs.maskImage;
    if (mask && mask !== 'none') {
      var mb = parse(cs.backgroundColor);
      if (mb && mb.a > 0.05 && sat(mb) <= 0.28 && lum(mb) < 0.5) set(el, 'background-color', '#E8E8E8');
      if (el.shadowRoot) enqueue(el.shadowRoot);
      return;
    }

    // ---- background
    var bg = parse(cs.backgroundColor), effBg = null;
    if (bg && bg.a > 0.05) {
      var cls = (typeof el.className === 'string') ? el.className : '';
      var card = CARD.test(cls) || el.tagName === 'HEADER' || el.tagName === 'FOOTER' ||
                 el.tagName === 'NAV' || cs.position === 'fixed' || cs.position === 'sticky';
      var dark = (KEEP[el.tagName] && lum(bg) < 0.15) ? null : darkBg(bg, card);
      if (dark) { set(el, 'background-color', rgba(dark, bg.a)); effBg = { r:dark.r, g:dark.g, b:dark.b, a:bg.a }; }
      else effBg = bg;
    }
    fixGradient(el, cs);

    // ---- text
    var fg = parse(cs.color);
    if (fg && fg.a > 0.05) {
      var disabled = el.disabled || el.getAttribute('aria-disabled') === 'true';
      if (disabled) {
        if (lum(fg) < 0.3) set(el, 'color', 'rgba(110,110,110,' + fg.a + ')'); // muted, still distinguishable
      } else {
        var fl = lum(fg), fs = sat(fg), out = null;
        if (fl < 0.35) {
          if (fs > 0.3) out = toLum(fg, 0.62);                          // coloured text: hue kept, lifted
          else if (fl < 0.16) out = { r:232, g:232, b:232 };           // primary text
          else out = { r:168, g:168, b:168 };                          // secondary/muted, still readable
        }
        // coloured-on-coloured (badge text, banner copy): enforce a readable ratio
        if (hasText(el) || el.tagName === 'BUTTON' || el.tagName === 'A' || el.tagName === 'INPUT') {
          var bgc = effectiveBg(el, effBg), cur = out || fg;
          if (contrast(cur, bgc) < 4.5) {
            var toward = contrast(WHITE, bgc) >= contrast(BLACK, bgc) ? WHITE : BLACK;
            for (var i = 0; i < 6 && contrast(cur, bgc) < 4.5; i++) cur = mix(cur, toward, 0.35);
            out = cur;
          }
        }
        if (out) set(el, 'color', rgba(out, fg.a));
      }
    }

    // ---- borders: light neutral -> subtle; coloured kept (darkened if bright)
    var bc = parse(cs.borderTopColor);
    if (bc && bc.a > 0.05 && cs.borderTopWidth !== '0px') {
      var bcl = lum(bc);
      if (sat(bc) <= 0.28 && bcl > 0.12) set(el, 'border-color', 'rgba(43,43,43,' + bc.a + ')');
      else if (sat(bc) > 0.28 && bcl > 0.4) set(el, 'border-color', rgba(toLum(bc, 0.3), bc.a));
    }

    // ---- shadows read as grey smears on black; focus outline is left alone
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
      // time-boxed chunk: ~8ms of work per frame keeps scrolling smooth on big DOMs
      var start = (window.performance && performance.now) ? performance.now() : Date.now();
      var n = 0;
      while (queue.length && n < 600) {
        fix(queue.shift()); n++;
        if ((n & 31) === 0 && ((window.performance && performance.now) ? performance.now() : Date.now()) - start > 8) break;
      }
      if (queue.length) schedule();
    };
    if (window.requestAnimationFrame) requestAnimationFrame(step); else setTimeout(step, 16);
  }

  // The site changed an inline style we had overridden: its new style (minus our
  // overrides) becomes the restore point, then the element is recoloured afresh.
  function externalStyle(el){
    if (written && written.get(el) === el.getAttribute('style')) return false; // our own write
    if (originals && originals.has(el)) {
      var keep = el.cloneNode(false), ps = (setProps && setProps.get(el)) || [];
      for (var i = 0; i < ps.length; i++) { try { keep.style.removeProperty(ps[i]); } catch(e){} }
      originals.set(el, keep.getAttribute('style'));
      if (setProps) setProps.delete(el);
      if (written) written.delete(el);
    }
    return true;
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
              if (m.attributeName === 'style' && !externalStyle(m.target)) continue; // our write: no loop
              if (queued) queued.delete(m.target);
              queue.push(m.target);
            }
          }
          schedule();
        });
        observer.observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['class', 'style'] });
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
    if (written) written = new WeakMap();
    if (setProps) setProps = new WeakMap();
    if (queued) queued = new WeakSet();
  }

  try { Object.defineProperty(window, '__AMOLED_NAME__', { value: function(v){ if (v) apply(); else remove(); } }); } catch(e){}
  if (__AMOLED_ON__) apply();
})();
