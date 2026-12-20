// Orion reader view. Run with evaluateJavascript; returns true if it found an article.
// Finds the block with the most paragraph text, cleans a copy of it and replaces the page with
// it. Built with DOM calls and a constructed stylesheet (no innerHTML, no <style>), so strict
// CSP / Trusted Types sites work too. Leaving reader view = reloading the page.
(function () {
  if (!document.body) return false;

  // ---- find the article: score the parents of paragraphs
  var scores = new Map();
  document.body.querySelectorAll('p, pre, blockquote, li').forEach(function (p) {
    var text = (p.textContent || '').trim();
    if (text.length < 40) return;
    var s = 1 + Math.min(text.length / 100, 3) + text.split(',').length * 0.1;
    if (p.tagName === 'LI') s *= 0.4;
    var a = p.parentElement, b = a && a.parentElement;
    if (a) scores.set(a, (scores.get(a) || 0) + s);
    if (b) scores.set(b, (scores.get(b) || 0) + s / 2);
  });
  var best = null, bestScore = 0;
  scores.forEach(function (v, el) {
    var hint = ((typeof el.className === 'string' ? el.className : '') + ' ' + el.id).toLowerCase();
    if (/comment|footer|sidebar|related|promo|share|nav|menu|advert|sponsor/.test(hint)) v *= 0.3;
    if (/article|content|post|entry|main|story|body|text/.test(hint)) v *= 1.3;
    if (el.tagName === 'ARTICLE' || el.tagName === 'MAIN') v *= 1.5;
    if (v > bestScore) { bestScore = v; best = el; }
  });
  if (!best || bestScore < 6) return false;

  // Many sites split one article into several blocks (between images / ads): move up to the
  // parent while it holds clearly more paragraph text and isn't mostly links.
  function paraText(el) {
    var n = 0;
    el.querySelectorAll('p, pre, blockquote').forEach(function (p) {
      var t = (p.textContent || '').trim().length;
      if (t >= 40) n += t;
    });
    return n;
  }
  function linkDensity(el) {
    var all = (el.textContent || '').length || 1, links = 0;
    el.querySelectorAll('a').forEach(function (a) { links += (a.textContent || '').length; });
    return links / all;
  }
  var own = paraText(best);
  while (best.parentElement && best.parentElement !== document.body) {
    var up = best.parentElement, upText = paraText(up);
    if (upText < own * 1.3 || linkDensity(up) > 0.4) break;
    best = up; own = upText;
  }

  function meta(sel) { var m = document.querySelector(sel); return m && m.content ? m.content.trim() : ''; }
  var title = meta('meta[property="og:title"]') || document.title || '';
  // "Story – Site name": prefer the page's own heading when the title starts with it
  var pageH1 = document.querySelector('h1');
  var h1t = pageH1 ? (pageH1.textContent || '').trim() : '';
  if (h1t.length > 3 && title.indexOf(h1t) === 0) title = h1t;
  var site = meta('meta[property="og:site_name"]') || location.hostname.replace(/^www\./, '');
  var author = meta('meta[name="author"]');
  var lead = meta('meta[property="og:image"]');

  // ---- clean a copy
  var art = best.cloneNode(true);
  art.querySelectorAll('img').forEach(function (img) {
    var lazy = img.getAttribute('data-src') || img.getAttribute('data-lazy-src') || img.getAttribute('data-original');
    if (lazy) img.setAttribute('src', lazy);
    var ls = img.getAttribute('data-srcset');
    if (ls) img.setAttribute('srcset', ls);
  });
  art.querySelectorAll('details').forEach(function (d) { d.setAttribute('open', ''); });
  art.querySelectorAll('[hidden="until-found"]').forEach(function (e) { e.removeAttribute('hidden'); });
  art.querySelectorAll('script,style,link,noscript,iframe,form,button,input,select,textarea,nav,aside,footer,svg,canvas,object,embed,dialog,[aria-hidden="true"],[hidden]')
    .forEach(function (e) { e.remove(); });
  art.querySelectorAll('div,section,ul,header').forEach(function (e) {
    var hint = ((typeof e.className === 'string' ? e.className : '') + ' ' + e.id).toLowerCase();
    if (/share|social|related|promo|newsletter|subscribe|comment|advert|sponsor|recommend|byline|author-bio|toolbar/.test(hint)) e.remove();
  });
  var KEEP = /^(href|src|srcset|alt|title|colspan|rowspan|start|type|open)$/;
  [art].concat(Array.prototype.slice.call(art.querySelectorAll('*'))).forEach(function (e) {
    for (var i = e.attributes.length - 1; i >= 0; i--) if (!KEEP.test(e.attributes[i].name)) e.removeAttribute(e.attributes[i].name);
  });
  art.querySelectorAll('[href]').forEach(function (e) {
    try {
      var u = new URL(e.getAttribute('href'), location.href);
      if (u.protocol === 'http:' || u.protocol === 'https:' || u.protocol === 'mailto:') e.setAttribute('href', u.href);
      else e.removeAttribute('href');
    } catch (_) { e.removeAttribute('href'); }
  });
  art.querySelectorAll('[src]').forEach(function (e) {
    try {
      var u = new URL(e.getAttribute('src'), location.href);
      if (u.protocol === 'http:' || u.protocol === 'https:') e.setAttribute('src', u.href);
      else e.removeAttribute('src');
    } catch (_) { e.removeAttribute('src'); }
  });

  // Drop blocks left empty (icons, buttons removed above).
  function empty(e) { return !(e.textContent || '').trim() && !e.querySelector('img,picture,video,figure,table,pre'); }
  for (var pass = 0; pass < 3; pass++)
    art.querySelectorAll('li,p,span,div,section,ul,ol,figure,a').forEach(function (e) { if (e !== art && e.tagName !== 'IMG' && empty(e)) e.remove(); });

  // Trim the tail: after the last real paragraph, anything that is only short bits (comment
  // counts, "follow this author", tag lists) goes, unless it has pictures.
  var ps = Array.prototype.filter.call(art.querySelectorAll('p'), function (p) { return (p.textContent || '').trim().length >= 80; });
  var lastP = ps[ps.length - 1];
  if (lastP) {
    var tail = document.createRange();
    tail.setStartAfter(lastP);
    tail.setEnd(art, art.childNodes.length);
    var frag = tail.cloneContents();
    if ((frag.textContent || '').trim().length < 400 && !frag.querySelector('img,picture,video,table,pre')) tail.deleteContents();
  }
  for (var pass2 = 0; pass2 < 2; pass2++)
    art.querySelectorAll('li,p,span,div,section,ul,ol').forEach(function (e) { if (empty(e)) e.remove(); });
  // drop the article's own copy of the title
  var h1 = art.querySelector('h1');
  if (h1 && title && h1.textContent.trim() && title.indexOf(h1.textContent.trim()) === 0) h1.remove();

  var words = (art.textContent || '').split(/\s+/).length;
  var mins = Math.max(1, Math.round(words / 230));

  // ---- replace the page
  try { window.stop(); } catch (e) {}
  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text) e.textContent = text;
    return e;
  }
  var root = document.documentElement;
  for (var i = root.attributes.length - 1; i >= 0; i--) root.removeAttribute(root.attributes[i].name);
  while (root.firstChild) root.removeChild(root.firstChild);
  var head = el('head'), body = el('body');
  var vp = el('meta'); vp.name = 'viewport'; vp.content = 'width=device-width,initial-scale=1';
  var te = el('title', null, title);
  head.appendChild(vp); head.appendChild(te);
  var main = el('main');
  main.appendChild(el('p', 'site', site));
  main.appendChild(el('h1', null, title));
  main.appendChild(el('p', 'meta', (author ? author + ' · ' : '') + mins + ' min read'));
  if (lead && !art.querySelector('img')) { var li = el('img', 'lead'); li.src = lead; li.alt = ''; main.appendChild(li); }
  var article = el('article');
  article.appendChild(document.importNode(art, true));
  main.appendChild(article);
  body.appendChild(main);
  root.appendChild(head); root.appendChild(body);

  var theme = (window.__emberReaderTheme || '').toLowerCase();
  var paletteCss = theme === 'black'
    ? ':root{color-scheme:dark;--bg:#000;--ink:#F5F5F7;--soft:#98989F;--line:#2C2C2E;--link:#7AA7FF}'
    : theme === 'white'
      ? ':root{color-scheme:light;--bg:#F4F4F6;--ink:#111113;--soft:#5E5E66;--line:#DEDEE2;--link:#1F5CE0}'
      : theme === 'paper'
        ? ':root{color-scheme:light;--bg:#F3EBD7;--ink:#1F1A12;--soft:#5C5346;--line:#E0D3B6;--link:#6B380E}'
        : ':root{color-scheme:light dark;--bg:#F3EBD7;--ink:#1F1A12;--soft:#6B5F4B;--line:#E0D3B6;--link:#8A4B16}@media (prefers-color-scheme:dark){:root{--bg:#1B1813;--ink:#E9DFC8;--soft:#A59A85;--line:#2E2920;--link:#E0A46A}}';
  var css = paletteCss +
    'html{background:var(--bg);background-image:' + (theme === 'paper' || !theme ? 'radial-gradient(ellipse at center,transparent 60%,rgba(90,65,32,.10))' : 'none') + '}body{margin:0;background:transparent;color:var(--ink);font:19px/1.65 Georgia,"Noto Serif",serif;-webkit-text-size-adjust:100%}' +
    'main{max-width:680px;margin:0 auto;padding:40px 22px 140px}' +
    '.site{font:600 13px/1.4 system-ui,sans-serif;letter-spacing:.06em;text-transform:uppercase;color:var(--soft);margin:0 0 14px}' +
    'h1{font:700 30px/1.2 Georgia,"Noto Serif",serif;letter-spacing:-.01em;margin:0 0 12px}' +
    '.meta{font:14px/1.4 system-ui,sans-serif;color:var(--soft);margin:0 0 28px;padding-bottom:22px;border-bottom:1px solid var(--line)}' +
    'article h1,article h2,article h3,article h4,article h5,article h6{font-family:Georgia,"Noto Serif",serif;line-height:1.3;margin:1.6em 0 .5em}' +
    'article p{margin:0 0 1.1em}article a{color:var(--link)}' +
    'img,video,figure{max-width:100%;height:auto;border-radius:10px}figure{margin:1.4em 0}' +
    'figcaption{font:14px/1.4 system-ui,sans-serif;color:var(--soft);margin-top:6px}' +
    '.lead{width:100%;margin:0 0 24px}' +
    'blockquote{margin:1.2em 0;padding-left:16px;border-left:3px solid var(--line);color:var(--soft)}' +
    'pre,code{font:15px/1.5 ui-monospace,monospace;background:rgba(127,127,127,.12);border-radius:6px}pre{padding:12px;overflow:auto}' +
    'table{border-collapse:collapse;width:100%;font-size:16px}td,th{border:1px solid var(--line);padding:6px}';
  try {
    var sheet = new CSSStyleSheet();
    sheet.replaceSync(css);
    document.adoptedStyleSheets = [sheet];
  } catch (e) {
    var st = document.createElement('style');
    st.textContent = css;
    head.appendChild(st);
  }
  scrollTo(0, 0);
  return true;
})();
