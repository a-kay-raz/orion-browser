package app.ember.browser.ext

/**
 * Pure-Kotlin generator for the Tier 2 WebExtension `chrome.*` / `browser.*` API shim
 * and per-extension content-script injection bundle.
 */
object WebExtShim {

    data class ScriptEntry(
        val matches: List<String>,
        val excludeMatches: List<String>,
        val allFrames: Boolean,
        val runAt: String,
        val cssBodies: List<String>,
        val jsBodies: List<String>,
    )

    /** Escape a string as a JS string literal (without surrounding quotes). */
    fun jsEsc(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                '<' -> sb.append("\\u003C")
                else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.toString()
    }

    // Convert a WebExtension match pattern (e.g. "*://*.example.com/*" or "<all_urls>") into a JS RegExp literal.
    fun matchPatternToJsRegex(pattern: String): String {
        val p = pattern.trim()
        if (p == "<all_urls>" || p == "*") return "/^https?:\\/\\//i"
        val schemeIdx = p.indexOf("://")
        if (schemeIdx <= 0) return "/^(?!)$/"
        val scheme = p.substring(0, schemeIdx)
        val rest = p.substring(schemeIdx + 3)
        val slashIdx = rest.indexOf('/')
        val host = if (slashIdx < 0) rest else rest.substring(0, slashIdx)
        val path = if (slashIdx < 0) "/*" else rest.substring(slashIdx)

        val schemeRx = when (scheme) {
            "*" -> "https?"
            "http" -> "http"
            "https" -> "https"
            else -> return "/^(?!)$/"
        }
        val hostRx = when {
            host == "*" -> "[^/]+"
            host.startsWith("*.") -> "(?:[^/]+\\.)?" + escapeRegexForJs(host.substring(2))
            else -> escapeRegexForJs(host)
        }
        val pathRx = escapeRegexForJs(path).replace("\\*", ".*")
        return "/^$schemeRx:\\/\\/$hostRx(?::\\d+)?$pathRx$/i"
    }

    private fun escapeRegexForJs(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) {
            if (c in "\\^$.|+?()[]{}/") sb.append('\\')
            sb.append(c)
        }
        return sb.toString()
    }

    private fun jsArrayOfStrings(items: List<String>): String =
        items.joinToString(",", "[", "]") { "\"${jsEsc(it)}\"" }

    private fun jsArrayOfRegexes(patterns: List<String>): String =
        patterns.joinToString(",", "[", "]") { matchPatternToJsRegex(it) }

    private fun jsObjectOfStrings(map: Map<String, String>): String =
        map.entries.joinToString(",", "{", "}") { (k, v) -> "\"${jsEsc(k)}\":\"${jsEsc(v)}\"" }

    /**
     * Build the `chrome.*` / `browser.*` API shim for an extension context
     * (content script isolated world, background host, popup, or options page).
     *
     * [contextKind] is `"content"`, `"background"`, `"popup"`, or `"options"`.
     */
    fun buildApiShim(
        bridgeName: String,
        extId: String,
        secret: String,
        manifestJson: String,
        locales: Map<String, String>,
        contextKind: String,
        deleteFromWindow: Boolean = true,
        includeFetchProxy: Boolean = false,
    ): String {
        val origin = "https://$extId${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}"
        val bEsc = jsEsc(bridgeName)
        val idEsc = jsEsc(extId)
        val secEsc = jsEsc(secret)
        val origEsc = jsEsc(origin)
        val ctxEsc = jsEsc(contextKind)
        val locObj = jsObjectOfStrings(locales)

        return """
(function(){
  if (globalThis.__osirisWxReady) return;
  Object.defineProperty(globalThis, '__osirisWxReady', { value: true, configurable: false });
  const _B = globalThis["$bEsc"];
  ${if (deleteFromWindow) "try { delete globalThis[\"$bEsc\"]; } catch(_) {}" else ""}
  if (!_B) return;

  const _SEC = "$secEsc";
  const _ID = "$idEsc";
  const _ORIGIN = "$origEsc";
  const _CTX = "$ctxEsc";
  const _MANIFEST = (function(){ try { return JSON.parse("${jsEsc(manifestJson)}"); } catch(_) { return {}; } })();
  const _LOCALES = $locObj;
  const _FK = Math.random().toString(36).slice(2) + Date.now().toString(36);
  let _seq = 1;
  const _pending = new Map();
  const _ports = new Map();

  function _makeEvent() {
    const ls = new Set();
    return {
      addListener(fn) { if (typeof fn === 'function') ls.add(fn); },
      removeListener(fn) { ls.delete(fn); },
      hasListener(fn) { return ls.has(fn); },
      hasListeners() { return ls.size > 0; },
      _fire(...args) {
        let keepAsync = false;
        for (const fn of Array.from(ls)) {
          try {
            const r = fn(...args);
            if (r === true) keepAsync = true;
          } catch (_) {}
        }
        return keepAsync;
      },
      _list() { return Array.from(ls); }
    };
  }

  const _onStorageChanged = _makeEvent();
  const _onMessage = _makeEvent();
  const _onConnect = _makeEvent();

  function _rpc(op, args) {
    return new Promise((resolve, reject) => {
      const id = _seq++;
      _pending.set(id, { resolve, reject });
      try {
        _B.postMessage(JSON.stringify({
          id, sec: _SEC, fk: _FK, ctx: _CTX,
          pageUrl: (typeof location !== 'undefined' && location.href) ? location.href : '',
          op, args: args || {}
        }));
      } catch (e) {
        _pending.delete(id);
        reject(e);
      }
    });
  }

  function _withCb(promise, cb) {
    if (typeof cb === 'function') {
      promise.then(
        val => { _runtime.lastError = undefined; try { cb(val); } catch(_) {} },
        err => { _runtime.lastError = { message: String(err && err.message || err || 'Error') }; try { cb(undefined); } catch(_) {} _runtime.lastError = undefined; }
      );
      return undefined;
    }
    return promise;
  }

  function _makePort(portId, name, sender) {
    const onMsg = _makeEvent();
    const onDisc = _makeEvent();
    let closed = false;
    const port = {
      name: name || '',
      sender: sender || { id: _ID },
      onMessage: onMsg,
      onDisconnect: onDisc,
      postMessage(msg) {
        if (closed) throw new Error('Port is disconnected');
        _rpc('wx.port.post', { portId, msg }).catch(() => {});
      },
      disconnect() {
        if (closed) return;
        closed = true;
        _ports.delete(portId);
        _rpc('wx.port.disconnect', { portId }).catch(() => {});
      }
    };
    _ports.set(portId, port);
    return port;
  }

  _B.onmessage = function(ev) {
    let m;
    try { m = JSON.parse(ev.data); } catch(_) { return; }
    if (!m) return;
    if (m.replyId && _pending.has(m.replyId)) {
      const p = _pending.get(m.replyId);
      _pending.delete(m.replyId);
      if (m.err) p.reject(new Error(m.err));
      else p.resolve(m.res);
      return;
    }
    if (m.sec !== _SEC) return;
    if (m.push === 'wx.storage.changed') {
      _onStorageChanged._fire(m.changes || {}, m.area || 'local');
    } else if (m.push === 'wx.runtime.message') {
      const msgId = m.msgId;
      let replied = false;
      const sendResponse = (resp) => {
        if (replied) return;
        replied = true;
        _rpc('wx.runtime.reply', { msgId, resp }).catch(() => {});
      };
      let asyncFlag = false;
      for (const fn of _onMessage._list()) {
        try {
          const r = fn(m.msg, m.sender || { id: _ID }, sendResponse);
          if (r === true) asyncFlag = true;
          else if (r && typeof r.then === 'function') {
            asyncFlag = true;
            r.then(val => sendResponse(val), () => sendResponse(undefined));
          }
        } catch (_) {}
      }
      if (!asyncFlag && !replied) {
        _rpc('wx.runtime.noReply', { msgId }).catch(() => {});
      }
    } else if (m.push === 'wx.port.connect') {
      const port = _makePort(m.portId, m.name, m.sender);
      _onConnect._fire(port);
    } else if (m.push === 'wx.port.message') {
      const port = _ports.get(m.portId);
      if (port) port.onMessage._fire(m.msg, port);
    } else if (m.push === 'wx.port.disconnect') {
      const port = _ports.get(m.portId);
      if (port) {
        _ports.delete(m.portId);
        port.onDisconnect._fire(port);
      }
    }
  };

  function _makeStorageArea(area) {
    return {
      get(keys, cb) {
        if (typeof keys === 'function') { cb = keys; keys = null; }
        let reqKeys = null, defaults = null;
        if (typeof keys === 'string') reqKeys = [keys];
        else if (Array.isArray(keys)) reqKeys = keys;
        else if (keys && typeof keys === 'object') { reqKeys = Object.keys(keys); defaults = keys; }
        const p = _rpc('wx.storage.get', { area, keys: reqKeys }).then(data => {
          const out = Object.assign({}, defaults || {}, data || {});
          return out;
        });
        return _withCb(p, cb);
      },
      set(items, cb) {
        const p = _rpc('wx.storage.set', { area, items: items || {} }).then(() => undefined);
        return _withCb(p, cb);
      },
      remove(keys, cb) {
        const arr = typeof keys === 'string' ? [keys] : (Array.isArray(keys) ? keys : []);
        const p = _rpc('wx.storage.remove', { area, keys: arr }).then(() => undefined);
        return _withCb(p, cb);
      },
      clear(cb) {
        const p = _rpc('wx.storage.clear', { area }).then(() => undefined);
        return _withCb(p, cb);
      }
    };
  }

  function _getURL(path) {
    const clean = String(path || '').replace(/^\/+/, '');
    return _ORIGIN + '/' + clean;
  }

  const _runtime = {
    id: _ID,
    lastError: undefined,
    getURL: _getURL,
    getManifest() { return JSON.parse(JSON.stringify(_MANIFEST)); },
    sendMessage(extIdOrMsg, msgOrCb, optsOrCb, maybeCb) {
      let msg = extIdOrMsg, cb = msgOrCb;
      if (typeof extIdOrMsg === 'string' && extIdOrMsg === _ID) {
        msg = msgOrCb;
        cb = typeof optsOrCb === 'function' ? optsOrCb : maybeCb;
      } else if (typeof msgOrCb !== 'function' && typeof optsOrCb === 'function') {
        cb = optsOrCb;
      }
      const p = _rpc('wx.runtime.sendMessage', { msg });
      return _withCb(p, typeof cb === 'function' ? cb : undefined);
    },
    connect(extIdOrInfo, maybeInfo) {
      const info = (typeof extIdOrInfo === 'string' ? maybeInfo : extIdOrInfo) || {};
      const portId = _FK + ':' + (_seq++);
      const port = _makePort(portId, info.name || '', { id: _ID });
      _rpc('wx.port.connect', { portId, name: info.name || '' }).catch(() => {});
      return port;
    },
    onMessage: _onMessage,
    onConnect: _onConnect,
    onInstalled: _makeEvent(),
    onStartup: _makeEvent()
  };

  const _i18n = {
    getMessage(name, subs) {
      if (!name) return '';
      let v = _LOCALES[name];
      if (v === undefined) {
        const low = String(name).toLowerCase();
        for (const k in _LOCALES) { if (k.toLowerCase() === low) { v = _LOCALES[k]; break; } }
      }
      if (v === undefined) return '';
      if (subs !== undefined) {
        const arr = Array.isArray(subs) ? subs : [subs];
        for (let i = 0; i < arr.length; i++) {
          v = v.replace(new RegExp('\\$' + (i + 1), 'g'), String(arr[i]));
        }
      }
      return v;
    },
    getUILanguage() { return (typeof navigator !== 'undefined' && navigator.language) || 'en-US'; }
  };

  const _tabs = {
    query(queryInfo, cb) {
      if (typeof queryInfo === 'function') { cb = queryInfo; queryInfo = {}; }
      return _withCb(_rpc('wx.tabs.query', queryInfo || {}), cb);
    },
    create(createProps, cb) {
      return _withCb(_rpc('wx.tabs.create', createProps || {}), cb);
    },
    sendMessage(tabId, msg, optsOrCb, maybeCb) {
      const cb = typeof optsOrCb === 'function' ? optsOrCb : maybeCb;
      return _withCb(_rpc('wx.tabs.sendMessage', { tabId, msg }), cb);
    },
    onUpdated: _makeEvent(),
    onActivated: _makeEvent(),
    onRemoved: _makeEvent()
  };

  const _action = {
    setBadgeText(details, cb) { return _withCb(_rpc('wx.action.setBadgeText', details || {}), cb); },
    setBadgeBackgroundColor(details, cb) { return _withCb(Promise.resolve(), cb); },
    setTitle(details, cb) { return _withCb(_rpc('wx.action.setTitle', details || {}), cb); },
    setIcon(details, cb) { return _withCb(Promise.resolve(), cb); },
    onClicked: _makeEvent()
  };

  const _api = {
    runtime: _runtime,
    storage: {
      local: _makeStorageArea('local'),
      sync: _makeStorageArea('sync'),
      session: _makeStorageArea('session'),
      onChanged: _onStorageChanged
    },
    tabs: _tabs,
    action: _action,
    browserAction: _action,
    i18n: _i18n,
    extension: { getURL: _getURL }
  };

  globalThis.chrome = _api;
  globalThis.browser = _api;
  ${if (includeFetchProxy) """
  // Service-worker / extension-page helpers: CORS-free fetch() via Kotlin host + sync importScripts()
  if (typeof globalThis.importScripts !== 'function') {
    globalThis.importScripts = function(...urls) {
      for (const u of urls) {
        const abs = new URL(String(u), _ORIGIN + '/').href;
        if (!abs.startsWith(_ORIGIN + '/')) throw new Error('importScripts blocked cross-origin: ' + abs);
        const xhr = new XMLHttpRequest();
        xhr.open('GET', abs, false);
        xhr.send(null);
        if (xhr.status < 200 || xhr.status >= 300) throw new Error('importScripts failed: ' + xhr.status);
        (0, eval)(xhr.responseText);
      }
    };
  }
  const _origFetch = globalThis.fetch ? globalThis.fetch.bind(globalThis) : null;
  globalThis.fetch = function(input, init) {
    const reqUrl = typeof input === 'string' ? input : (input && input.url ? input.url : String(input));
    let absUrl = reqUrl;
    try { absUrl = new URL(reqUrl, location.href).href; } catch(_) {}
    if (!_origFetch || (absUrl.startsWith('http') && !absUrl.startsWith(_ORIGIN + '/'))) {
      const opts = init || {};
      const hdrs = {};
      if (opts.headers) {
        if (typeof Headers !== 'undefined' && opts.headers instanceof Headers) {
          opts.headers.forEach((v, k) => { hdrs[k] = v; });
        } else if (Array.isArray(opts.headers)) {
          for (const pair of opts.headers) if (pair && pair.length >= 2) hdrs[pair[0]] = pair[1];
        } else {
          Object.assign(hdrs, opts.headers);
        }
      }
      const bodyStr = opts.body != null ? String(opts.body) : null;
      return _rpc('wx.http.fetch', {
        url: absUrl,
        method: (opts.method || 'GET').toUpperCase(),
        headers: hdrs,
        body: bodyStr
      }).then(res => {
        const bin = atob(res.bodyBase64 || '');
        const bytes = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
        return new Response(bytes, { status: res.status || 200, statusText: res.statusText || '', headers: res.headers || {} });
      });
    }
    return _origFetch(input, init);
  };
  """ else ""}

  // Register frame with Kotlin host so push events (storage.onChanged / runtime.onMessage) reach us.
  _rpc('hello', { url: (typeof location !== 'undefined' && location.href) ? location.href : '' }).catch(() => {});
})();
""".trimIndent()
    }

    /**
     * Build a complete document-start JS bundle for an extension's content scripts in its isolated world.
     */
    fun buildContentScriptBundle(
        bridgeName: String,
        extId: String,
        secret: String,
        manifestJson: String,
        locales: Map<String, String>,
        entries: List<ScriptEntry>,
        includeApiShim: Boolean = true,
    ): String {
        val sb = StringBuilder(4096)
        if (includeApiShim) {
            sb.append(
                buildApiShim(
                    bridgeName = bridgeName,
                    extId = extId,
                    secret = secret,
                    manifestJson = manifestJson,
                    locales = locales,
                    contextKind = "content",
                    deleteFromWindow = true,
                ),
            ).append('\n')
        }
        sb.append("(function(){\n")
        sb.append("  const _url = (typeof location !== 'undefined' && location.href) ? location.href : '';\n")
        sb.append("  const _isTop = (function(){ try { return window === window.top; } catch(_) { return false; } })();\n")
        sb.append("  function _injectCss(css){\n")
        sb.append("    const add = () => {\n")
        sb.append("      const st = document.createElement('style');\n")
        sb.append("      st.setAttribute('data-osiris-wx', '${jsEsc(extId)}');\n")
        sb.append("      st.textContent = css;\n")
        sb.append("      (document.head || document.documentElement).appendChild(st);\n")
        sb.append("    };\n")
        sb.append("    if (document.documentElement) add(); else document.addEventListener('DOMContentLoaded', add, { once: true });\n")
        sb.append("  }\n")
        sb.append("  function _runAt(when, fn){\n")
        sb.append("    if (when === 'document_start') { fn(); return; }\n")
        sb.append("    if (when === 'document_end') {\n")
        sb.append("      if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', fn, { once: true }); else fn();\n")
        sb.append("      return;\n")
        sb.append("    }\n")
        sb.append("    if (document.readyState === 'complete') setTimeout(fn, 0);\n")
        sb.append("    else window.addEventListener('load', () => setTimeout(fn, 0), { once: true });\n")
        sb.append("  }\n")
        for (e in entries) {
            sb.append("  (function(){\n")
            if (!e.allFrames) sb.append("    if (!_isTop) return;\n")
            sb.append("    const _inc = ").append(jsArrayOfRegexes(e.matches)).append(";\n")
            sb.append("    if (!_inc.some(r => r.test(_url))) return;\n")
            if (e.excludeMatches.isNotEmpty()) {
                sb.append("    const _exc = ").append(jsArrayOfRegexes(e.excludeMatches)).append(";\n")
                sb.append("    if (_exc.some(r => r.test(_url))) return;\n")
            }
            for (css in e.cssBodies) {
                sb.append("    _runAt('").append(e.runAt).append("', () => _injectCss(\"").append(jsEsc(css)).append("\"));\n")
            }
            if (e.jsBodies.isNotEmpty()) {
                sb.append("    _runAt('").append(e.runAt).append("', () => {\n")
                sb.append("      try {\n")
                e.jsBodies.forEachIndexed { idx, js ->
                    if (idx > 0) sb.append("\n;\n")
                    sb.append(js)
                }
                sb.append("\n      } catch(_e) { console.error('[osiris-wx]', _e); }\n")
                sb.append("    });\n")
            }
            sb.append("  })();\n")
        }
        sb.append("})();\n")
        return sb.toString()
    }
}
