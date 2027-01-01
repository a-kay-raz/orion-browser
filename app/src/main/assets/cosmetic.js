// Orion cosmetic filtering. Runs at document start in every frame, inside the page-script
// wrapper (PageScripts.kt), which hands it the native bridge as `__emberAb` and removes the
// bridge from `window` so pages can't see or call it.
//
// 1. Hide rules for this page (CSS, one rule per selector).
// 2. Scriptlets (`##+js(...)`): injected as an inline <script>. If the page's CSP or Trusted
//    Types refuse that, the app is told and injects them itself from then on.
// 3. Procedural rules (`:has-text()`, `:upward()`, `:xpath()`, `:remove()`, ...).
// 4. Generic class / id rules for names that appear in the DOM, asked for in batches.
(function () {
  'use strict';
  var ab = __emberAb;
  if (!ab || !/^https?:/.test(location.href)) return;

  var res;
  try { res = JSON.parse(ab.cosmetic(location.href, window === window.top)); } catch (e) { return; }
  if (!res || !res.hide) return;

  // ---------------------------------------------------------------- 1. hide rules
  var style = document.createElement('style');
  var sheet = null;
  var pending = [];
  var added = Object.create(null);

  function attach() {
    var root = document.head || document.documentElement;
    if (!root) return false;
    if (!style.isConnected) root.appendChild(style);
    sheet = style.sheet;
    return !!sheet;
  }

  function hide(selectors) {
    for (var i = 0; i < selectors.length; i++) {
      var s = selectors[i];
      if (added[s]) continue;
      added[s] = 1;
      pending.push(s);
    }
    flush();
  }

  function flush() {
    if (!pending.length || (!sheet && !attach())) return;
    var list = pending; pending = [];
    for (var i = 0; i < list.length; i++) {
      // One rule per selector so a single invalid selector can't break the rest.
      try { sheet.insertRule(list[i] + '{display:none!important}', sheet.cssRules.length); } catch (e) {}
    }
  }

  hide(res.hide);

  // ---------------------------------------------------------------- 2. scriptlets
  var scriptRan = false;
  function injectScriptlets() {
    if (scriptRan || !res.script) return;
    var root = document.head || document.documentElement;
    if (!root) return;
    scriptRan = true;
    var key = '_' + Math.random().toString(36).slice(2);
    var ran = false;
    try {
      var sc = document.createElement('script');
      sc.textContent = 'window["' + key + '"]=1;(function(){const scriptletGlobals={};' + res.script + '\n})();';
      root.appendChild(sc);
      sc.remove();
      ran = window[key] === 1;
      delete window[key];
    } catch (e) {}
    if (!ran) { try { ab.cspBlocked(location.href); } catch (e) {} }
  }
  injectScriptlets();

  // ---------------------------------------------------------------- 3. procedural rules
  var procedural = [];
  (res.procedural || []).forEach(function (j) { try { procedural.push(JSON.parse(j)); } catch (e) {} });

  function pattern(arg) {
    var m = /^\/(.*)\/([imsu]*)$/.exec(arg);
    if (m) { try { var re = new RegExp(m[1], m[2]); return function (s) { return re.test(s); }; } catch (e) { return function () { return false; }; } }
    return function (s) { return s.indexOf(arg) !== -1; };
  }

  function nameValue(arg) { // `"name"="value"`, `name=value`, either side may be /regex/
    var m = /^\s*"?([^"=]+?)"?\s*(?:=\s*"?(.*?)"?\s*)?$/.exec(arg) || [];
    return [pattern(m[1] || ''), m[2] === undefined ? null : pattern(m[2])];
  }

  function splitSelectors(sel) {
    var out = [], cur = '', depth = 0, br = 0, q = '';
    for (var i = 0; i < sel.length; i++) {
      var c = sel[i];
      if (q) { cur += c; if (c === '\\' && i + 1 < sel.length) cur += sel[++i]; else if (c === q) q = ''; continue; }
      if (c === '"' || c === "'") { q = c; cur += c; continue; }
      if (c === '(') depth++; else if (c === ')' && depth > 0) depth--;
      else if (c === '[') br++; else if (c === ']' && br > 0) br--;
      if (c === ',' && !depth && !br) { if (cur.trim()) out.push(cur); cur = ''; }
      else cur += c;
    }
    if (cur.trim()) out.push(cur);
    return out;
  }

  function relative(nodes, sel) {
    var out = [];
    var mark = 'data-o' + Math.random().toString(36).slice(2, 8);
    var parts = splitSelectors(sel);
    nodes.forEach(function (n) {
      var root = n.parentElement || document;
      n.setAttribute(mark, '');
      var q = parts.map(function (p) { return '[' + mark + ']' + (/^\s*[>+~]/.test(p) ? p : ' ' + p); }).join(',');
      try { out.push.apply(out, root.querySelectorAll(q)); } catch (e) {}
      n.removeAttribute(mark);
    });
    return out;
  }

  var OPS = {
    'has-text': function (n, a) { var p = a.p || (a.p = pattern(a.arg)); return p(n.textContent || ''); },
    'min-text-length': function (n, a) { return (n.textContent || '').length >= +a.arg; },
    'matches-attr': function (n, a) {
      var nv = a.nv || (a.nv = nameValue(a.arg));
      for (var i = 0; i < n.attributes.length; i++) {
        var at = n.attributes[i];
        if (nv[0](at.name) && (nv[1] === null || nv[1](at.value))) return true;
      }
      return false;
    },
  };

  function matchesCss(pseudo) {
    return function (n, a) {
      var nv = a.cv || (a.cv = (function () {
        var i = a.arg.indexOf(':');
        return [a.arg.slice(0, i).trim(), pattern(a.arg.slice(i + 1).trim())];
      })());
      return nv[1](getComputedStyle(n, pseudo).getPropertyValue(nv[0]));
    };
  }
  OPS['matches-css'] = matchesCss(null);
  OPS['matches-css-before'] = matchesCss('::before');
  OPS['matches-css-after'] = matchesCss('::after');

  function select(ops) {
    var nodes = null;
    for (var i = 0; i < ops.length; i++) {
      var op = ops[i], t = op.type;
      if (t === 'matches-path') {
        if (!pattern(op.arg)(location.pathname + location.search)) return [];
        continue;
      }
      if (t === 'css-selector') {
        try { nodes = nodes === null ? Array.prototype.slice.call(document.querySelectorAll(op.arg)) : relative(nodes, op.arg); }
        catch (e) { return []; }
      } else if (t === 'upward') {
        if (nodes === null) return [];
        var levels = /^\d+$/.test(op.arg) ? +op.arg : 0;
        nodes = nodes.map(function (n) {
          if (levels) { for (var k = 0; n && k < levels; k++) n = n.parentElement; return n; }
          try { return n.parentElement && n.parentElement.closest(op.arg); } catch (e) { return null; }
        }).filter(Boolean);
      } else if (t === 'xpath') {
        var out = [];
        (nodes === null ? [document] : nodes).forEach(function (ctx) {
          try {
            var r = document.evaluate(op.arg, ctx, null, XPathResult.ORDERED_NODE_SNAPSHOT_TYPE, null);
            for (var k = 0; k < r.snapshotLength; k++) if (r.snapshotItem(k).nodeType === 1) out.push(r.snapshotItem(k));
          } catch (e) {}
        });
        nodes = out;
      } else if (OPS[t]) {
        if (nodes === null) nodes = Array.prototype.slice.call(document.querySelectorAll('body *'));
        nodes = nodes.filter(function (n) { return OPS[t](n, op); });
      } else {
        return []; // unknown operator: do nothing rather than guess
      }
      if (!nodes.length) return nodes;
    }
    return nodes || [];
  }

  function act(n, action) {
    var t = action && action.type;
    if (!t) n.style.setProperty('display', 'none', 'important');
    else if (t === 'remove') n.remove();
    else if (t === 'style') {
      var parts = action.arg.split(';');
      for (var i = 0; i < parts.length; i++) {
        var decl = parts[i].trim();
        var col = decl.indexOf(':');
        if (col <= 0) continue;
        var prop = decl.slice(0, col).trim();
        var raw = decl.slice(col + 1).trim();
        var imp = /\s*!important\s*$/i.test(raw);
        var val = imp ? raw.replace(/\s*!important\s*$/i, '').trim() : raw;
        var prio = imp ? 'important' : '';
        if (n.style.getPropertyValue(prop) !== val || n.style.getPropertyPriority(prop) !== prio) {
          n.style.setProperty(prop, val, prio);
        }
      }
    }
    else if (t === 'remove-attr') action.arg.split('|').forEach(function (a) { n.removeAttribute(a.trim()); });
    else if (t === 'remove-class') action.arg.split('|').forEach(function (c) { n.classList.remove(c.trim()); });
  }

  var procTimer = 0, procLast = 0, lastScroll = 0, procDeferSince = 0;
  function runProcedural() {
    procTimer = 0;
    // Procedural rules re-scan the document (querySelectorAll + textContent
    // checks). Firing that mid-fling is a scroll hitch; wait for the scroll
    // to settle, but never longer than ~1.2s so ads do not linger.
    var now = Date.now();
    if (now - lastScroll < 180) {
      if (!procDeferSince) procDeferSince = now;
      if (now - procDeferSince < 1200) { procTimer = setTimeout(runProcedural, 200); return; }
    }
    procDeferSince = 0; procLast = now;
    for (var i = 0; i < procedural.length; i++) {
      var f = procedural[i];
      try { select(f.selector).forEach(function (n) { act(n, f.action); }); } catch (e) {}
    }
  }
  function scheduleProcedural() {
    // at most every 450 ms while the page keeps changing
    if (procedural.length && !procTimer) procTimer = setTimeout(runProcedural, Math.max(30, 450 - (Date.now() - procLast)));
  }

  // ---------------------------------------------------------------- 4. generic class / id rules
  var generic = !res.generichide;
  var exceptions = JSON.stringify(res.exceptions || []);
  var seenC = Object.create(null), seenI = Object.create(null);
  var newC = [], newI = [];
  var queue = [];
  var timer = 0;

  function collect(el) {
    if (el.nodeType !== 1) return;
    if (el.id && !seenI[el.id]) { seenI[el.id] = 1; newI.push(el.id); }
    var cl = el.classList;
    if (cl) for (var i = 0; i < cl.length; i++) {
      var c = cl[i];
      if (!seenC[c]) { seenC[c] = 1; newC.push(c); }
    }
  }

  function scan(root) {
    if (root.nodeType !== 1) return;
    collect(root);
    var all = root.querySelectorAll('[id],[class]');
    for (var i = 0; i < all.length; i++) collect(all[i]);
  }

  function ask() {
    timer = 0;
    // Same settle rule as procedural: scanning every added subtree and
    // inserting hide rules forces style recalc; not during a fling.
    var now = Date.now();
    if (now - lastScroll < 180) {
      if (!askDeferSince) askDeferSince = now;
      if (now - askDeferSince < 1200) { timer = setTimeout(ask, 200); return; }
    }
    askDeferSince = 0;
    // Scan added subtrees here, in one batch, not inside the observer callback.
    var q = queue; queue = [];
    for (var i = 0; i < q.length; i++) if (q[i].isConnected) scan(q[i]);
    if (!newC.length && !newI.length) return;
    var c = newC, d = newI; newC = []; newI = [];
    try { hide(JSON.parse(ab.generic(location.href, JSON.stringify(c), JSON.stringify(d), exceptions))); } catch (e) {}
  }

  var firstAsk = true;
  var askDeferSince = 0;
  function schedule() {
    if (!generic || timer) return;
    var delay = firstAsk ? 80 : (Date.now() - lastScroll < 180 ? 320 : 220);
    firstAsk = false;
    timer = setTimeout(ask, delay);
  }

  var mo = new MutationObserver(function (muts) {
    for (var m = 0; m < muts.length; m++) {
      var mu = muts[m];
      if (mu.type === 'attributes') { if (generic) collect(mu.target); }
      else if (generic) for (var n = 0; n < mu.addedNodes.length; n++) {
        var node = mu.addedNodes[n];
        if (node.nodeType === 1) queue.push(node);
      }
    }
    if (!style.isConnected) attach();
    flush();
    schedule();
    scheduleProcedural();
  });

  function start() {
    injectScriptlets();
    attach(); flush();
    if (generic && document.documentElement) queue.push(document.documentElement);
    schedule();
    scheduleProcedural();
    if (!generic && !procedural.length) {
      // only the stylesheet to keep alive
      mo.observe(document.documentElement, { childList: true });
      return;
    }
    addEventListener('scroll', function () { lastScroll = Date.now(); }, { capture: true, passive: true });
    var opts = { childList: true, subtree: true };
    if (generic) { opts.attributes = true; opts.attributeFilter = ['class', 'id']; }
    mo.observe(document.documentElement, opts);
  }

  if (document.documentElement) start();
  else document.addEventListener('readystatechange', start, { once: true });
  if (procedural.length) document.addEventListener('DOMContentLoaded', runProcedural, { once: true });
})();
