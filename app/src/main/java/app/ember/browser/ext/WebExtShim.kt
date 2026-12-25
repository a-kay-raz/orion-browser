package app.ember.browser.ext

/**
 * Pure-Kotlin generator for the Tier 2 WebExtension `chrome.*` / `browser.*` API shim
 * and per-extension content-script injection bundle.
 *
 * Host RPC ops (implemented in Extensions.kt) used by the shim JS:
 *  - wx.tabs.action {action, tabId, props}, wx.tabs.capture {tabId, format, quality}
 *  - wx.cookies.get/getAll/set/remove {details}
 *  - wx.downloads.download {options}, search {query}, pause/resume/cancel {id}, erase {query}
 *  - wx.notifications.create {id, options}, clear {id}, getAll
 *  - wx.contextMenus.create {props}, update {id, props}, remove {id}, removeAll
 *  - wx.management.getAll/getSelf/setEnabled {id, enabled}/uninstall {id}/uninstallSelf
 *  - wx.history.search {query}/getVisits {url}/addUrl {url}/deleteUrl/deleteRange/deleteAll
 *  - wx.bookmarks.getTree/getChildren {id}/get {ids}/search {query}/create {bookmark}/
 *    remove {id}/update {id, changes}/move {id, destination}
 *  - wx.topSites.get, wx.sessions.getRecentlyClosed/restore {sessionId}
 *  - wx.alarms.create {name, info}/clear {name}/clearAll/get {name}/getAll
 *  - wx.permissions.remove {perms}
 *  - wx.action.set {kind, details}, wx.action.get {kind, details}, wx.action.openPopup {options}
 *  - wx.runtime.reload/getContexts, wx.sidePanel.open/close/setOptions/getOptions/setPanelBehavior/getPanelBehavior
 *  - wx.action.getUserSettings, wx.dnr.updateStaticRules/getDisabledRuleIds
 *  - wx.offscreen.create {options}/has/close
 *  - wx.userScripts.register {scripts}/get {filter}/unregister {filter}/update {scripts}/
 *    configureWorld {properties}
 *  - wx.search.query {text, disposition}, wx.tts.speak {utterance, options}/stop/getVoices
 *  - wx.webRequest.register {stage, filter, extraInfoSpec}, wx.webRequest.unregister {stage}
 *  - wx.scripting.result {execId, ok, result, error} (reply to wx.scripting.exec push)
 * Pushes handled: wx.storage.changed, wx.runtime.message/installed/startup,
 *  wx.port.connect/message/disconnect, wx.tabs.created/removed/moved/activated/updated,
 *  wx.webNavigation.*, wx.permissions.added/removed, wx.alarms.fire,
 *  wx.contextMenus.clicked/shown/hidden, wx.commands.command, wx.cookies.changed,
 *  wx.downloads.*, wx.notifications.*, wx.action.clicked, wx.dnr.matched,
 *  wx.scripting.exec, wx.bookmarks.*, wx.history.*, wx.management.*, wx.tts.event.
 */
object WebExtShim {

    data class ScriptEntry(
        val matches: List<String>,
        val excludeMatches: List<String>,
        val allFrames: Boolean,
        val runAt: String,
        val cssBodies: List<String>,
        val jsBodies: List<String>,
        val matchAboutBlank: Boolean = false,
        val matchOriginAsFallback: Boolean = false,
        val includeGlobs: List<String> = emptyList(),
        val excludeGlobs: List<String> = emptyList(),
        val inlineCode: List<String> = emptyList(),
        val cssOrigin: String = "author",
        // Registered via chrome.userScripts (USER_SCRIPT world): its
        // runtime messaging routes to onUserScriptMessage/onUserScriptConnect.
        val userScript: Boolean = false,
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

    // Convert a WebExtension match pattern (e.g. "*://*.example.com/*" or "<all_urls>")
    // into a JS RegExp literal. Supports http/https/file/ftp/ws/wss schemes, an optional
    // host port ("example.com:8080" or "example.com:*"), and <all_urls> incl. file/ftp/ws.
    fun matchPatternToJsRegex(pattern: String): String {
        val p = pattern.trim()
        if (p == "<all_urls>" || p == "*") return "/^(?:https?|file|ftp|wss?):\\/\\//i"
        val schemeIdx = p.indexOf("://")
        if (schemeIdx <= 0) return "/^(?!)$/"
        val scheme = p.substring(0, schemeIdx).lowercase()
        val rest = p.substring(schemeIdx + 3)
        val slashIdx = rest.indexOf('/')
        val hostPort = if (slashIdx < 0) rest else rest.substring(0, slashIdx)
        val path = if (slashIdx < 0) "/*" else rest.substring(slashIdx)

        val schemeRx = when (scheme) {
            "*" -> "https?"
            "http", "https", "file", "ftp", "ws", "wss" -> scheme
            else -> return "/^(?!)$/"
        }
        // Split host and port; keep IPv6 literals ([::1]:8080) intact.
        var host = hostPort
        var port: String? = null
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close >= 0 && close + 1 < hostPort.length && hostPort[close + 1] == ':') {
                host = hostPort.substring(0, close + 1)
                port = hostPort.substring(close + 2)
            }
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon >= 0) {
                host = hostPort.substring(0, colon)
                port = hostPort.substring(colon + 1)
            }
        }
        val hostRx = when {
            host == "*" -> "[^/]+"
            host.isEmpty() -> "" // file:///path
            host.startsWith("*.") -> "(?:[^/]+\\.)?" + escapeRegexForJs(host.substring(2))
            else -> escapeRegexForJs(host)
        }
        val portRx = when {
            port == null -> "(?::\\d+)?"
            port == "*" -> "(?::\\d+)?"
            port.all { it.isDigit() } && port.isNotEmpty() -> ":$port"
            else -> return "/^(?!)$/"
        }
        val pathRx = escapeRegexForJs(path).replace("\\*", ".*")
        return "/^$schemeRx:\\/\\/$hostRx$portRx$pathRx$/i"
    }

    private fun escapeRegexForJs(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) {
            if (c in "\\^$.|+?()[]{}/" || c == '*') sb.append('\\')
            sb.append(c)
        }
        return sb.toString()
    }

    // Convert a glob (includeGlobs/excludeGlobs: * = any chars, ? = one char) to a JS RegExp literal.
    fun globToJsRegex(glob: String): String {
        val sb = StringBuilder(glob.length + 8)
        for (c in glob) {
            when (c) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                else -> {
                    if (c in "\\^$.|+()[]{}/") sb.append('\\')
                    sb.append(c)
                }
            }
        }
        return "/^$sb$/i"
    }

    private fun jsArrayOfStrings(items: List<String>): String =
        items.joinToString(",", "[", "]") { "\"${jsEsc(it)}\"" }

    private fun jsArrayOfRegexes(patterns: List<String>): String =
        patterns.joinToString(",", "[", "]") { matchPatternToJsRegex(it) }

    private fun jsArrayOfGlobRegexes(globs: List<String>): String =
        globs.joinToString(",", "[", "]") { globToJsRegex(it) }

    private fun jsObjectOfStrings(map: Map<String, String>): String =
        map.entries.joinToString(",", "{", "}") { (k, v) -> "\"${jsEsc(k)}\":\"${jsEsc(v)}\"" }

    // Replace __MSG_name__ in CSS with the locale message (placeholders part stripped).
    private fun substituteCssMessages(css: String, locales: Map<String, String>): String {
        if (!css.contains("__MSG_")) return css
        val byLower = HashMap<String, String>()
        for ((k, v) in locales) byLower[k.lowercase()] = v.substringBefore('\u0001')
        return Regex("__MSG_([A-Za-z0-9_@]+)__").replace(css) { m ->
            byLower[m.groupValues[1].lowercase()] ?: m.value
        }
    }

    /**
     * Build the `chrome.*` / `browser.*` API shim for an extension context
     * (content script isolated world, background host, popup, or options page).
     *
     * [contextKind] is `"content"`, `"background"`, `"popup"`, or `"options"`.
     * [locales] values may be `"message"` or `"message\u0001{placeholdersJson}"`.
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
  const _FK = (function(){
    try {
      const b = new Uint8Array(12);
      crypto.getRandomValues(b);
      return Array.from(b, x => x.toString(16).padStart(2, '0')).join('');
    } catch (_) {
      return Math.random().toString(36).slice(2) + Date.now().toString(36);
    }
  })();
  const _D = String.fromCharCode(36); // dollar sign, kept out of the Kotlin raw string
  let _seq = 1;
  const _pending = new Map();
  const _ports = new Map();

  // Wake-worthy events buffer until the first listener registers: a module
  // background script's imports are async, so hello reaches the host before
  // onMessage/onAlarm/etc. exist and the push used to vanish.
  function _makeEvent(buffered, onExpire, fireImpl) {
    let buf = !!buffered;
    const ls = new Set();
    const queue = [];
    const ev = {
      addListener(fn) {
        if (typeof fn !== 'function') return;
        const first = ls.size === 0;
        ls.add(fn);
        if (buf && first && queue.length) {
          const pending = queue.splice(0, queue.length);
          for (const item of pending) {
            if (item.timer) clearTimeout(item.timer);
            ev._fire(...item.args);
          }
        }
      },
      removeListener(fn) { ls.delete(fn); },
      hasListener(fn) { return ls.has(fn); },
      hasListeners() { return ls.size > 0; },
      _buffer() { buf = true; },
      _fire(...args) {
        if (buf && ls.size === 0) {
          if (queue.length >= 16) {
            const dropped = queue.shift();
            if (dropped.timer) clearTimeout(dropped.timer);
            if (onExpire) { try { onExpire(...dropped.args); } catch (_) {} }
          }
          const item = { args, timer: null };
          item.timer = setTimeout(() => {
            const i = queue.indexOf(item);
            if (i >= 0) queue.splice(i, 1);
            if (onExpire) { try { onExpire(...args); } catch (_) {} }
          }, 9000);
          queue.push(item);
          return false;
        }
        if (fireImpl) return fireImpl(Array.from(ls), args);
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
    return ev;
  }

  function _rpc(op, args) {
    return new Promise((resolve, reject) => {
      const id = _seq++;
      // Leak guard only: host ops answer or error long before this; a promise
      // must not hang forever if a context dies mid-call.
      const timer = setTimeout(() => {
        if (_pending.delete(id)) reject(new Error('Extension host did not answer ' + op));
      }, 120000);
      _pending.set(id, { resolve, reject, timer });
      try {
        _B.postMessage(JSON.stringify({
          id, sec: _SEC, fk: _FK, ctx: _CTX,
          pageUrl: (typeof location !== 'undefined' && location.href) ? location.href : '',
          op, args: args || {}
        }));
      } catch (e) {
        clearTimeout(timer);
        _pending.delete(id);
        reject(e);
      }
    });
  }

  // Extension pages close themselves: uBO's picker/zapper tap sends its
  // message, then closePopup() — and because our virtual origin is https
  // (not moz-extension://) uBO takes its Chromium branch,
  // window.open('','_self').close(), which WebView ignores for a window no
  // script opened: onCloseWindow never fires and the sheet stayed up with
  // the picker overlay hidden behind it. Route both spellings to the host,
  // which dismisses the sheet; the launch message was posted on this same
  // bridge first, so it is already delivered when the close lands.
  if (_CTX !== 'content' && _CTX !== 'background') {
    try {
      window.close = function() { _rpc('wx.page.close', {}).catch(() => {}); };
      const _origOpen = window.open.bind(window);
      window.open = function(url, target, features) {
        if ((!url || url === '') && target === '_self') return window;
        return _origOpen(url, target, features);
      };
    } catch (_) {}
  }

  // Callback style: runtime.lastError is set only for the duration of the callback.
  function _withCb(promise, cb) {
    if (typeof cb === 'function') {
      promise.then(
        val => { _runtime.lastError = undefined; try { cb(val); } catch(_) {} },
        err => {
          _runtime.lastError = { message: String(err && err.message || err || 'Error') };
          try { cb(undefined); } catch(_) {}
          _runtime.lastError = undefined;
        }
      );
      return undefined;
    }
    return promise;
  }

  function _notSup(name) {
    return Promise.reject(new Error(name + ' is not supported on this browser'));
  }
  // Method that cleanly rejects (or reports lastError to a trailing callback).
  function _rejectMethod(name) {
    return function(...args) {
      const cb = args.length && typeof args[args.length - 1] === 'function' ? args[args.length - 1] : undefined;
      return _withCb(_notSup(name), cb);
    };
  }
  function _resolveMethod(value) {
    return function(...args) {
      const cb = args.length && typeof args[args.length - 1] === 'function' ? args[args.length - 1] : undefined;
      return _withCb(Promise.resolve(typeof value === 'function' ? value() : value), cb);
    };
  }
  // chrome.*.Setting object (proxy/contentSettings/privacy/browserSettings) that rejects cleanly.
  function _makeSetting(name) {
    return {
      get(details, cb) {
        if (typeof details === 'function') cb = details;
        return _withCb(_notSup(name), cb);
      },
      set(details, cb) { return _withCb(_notSup(name), cb); },
      clear(details, cb) {
        if (typeof details === 'function') cb = details;
        return _withCb(_notSup(name), cb);
      },
      onChange: _makeEvent()
    };
  }
  // Namespace whose named methods all reject cleanly; events listed get real event objects.
  function _stubNs(name, methods, events) {
    const out = {};
    for (const m of methods || []) out[m] = _rejectMethod(name + '.' + m);
    for (const e of events || []) out[e] = _makeEvent();
    return out;
  }

  // JS-side match-pattern test (webRequest filters, permissions helpers).
  function _matchPatternTest(pattern, url) {
    try {
      const p = String(pattern || '').trim();
      if (p === '<all_urls>' || p === '*') return /^(?:https?|file|ftp|wss?):\/\//i.test(url);
      const idx = p.indexOf('://');
      if (idx <= 0) return false;
      const scheme = p.substring(0, idx).toLowerCase();
      const rest = p.substring(idx + 3);
      const slash = rest.indexOf('/');
      const hostPort = slash < 0 ? rest : rest.substring(0, slash);
      const path = slash < 0 ? '/*' : rest.substring(slash);
      const esc = s => s.replace(/[\\^$.|+?()[\]{}\/*]/g, '\\' + _D + '&');
      const schemeRx = scheme === '*' ? 'https?' : esc(scheme);
      let host = hostPort, port = null;
      const colon = hostPort.lastIndexOf(':');
      if (colon >= 0 && !hostPort.startsWith('[')) { host = hostPort.substring(0, colon); port = hostPort.substring(colon + 1); }
      let hostRx;
      if (host === '*') hostRx = '[^/]+';
      else if (host === '') hostRx = '';
      else if (host.startsWith('*.')) hostRx = '(?:[^/]+\\.)?' + esc(host.substring(2));
      else hostRx = esc(host);
      const portRx = (port && port !== '*') ? ':' + esc(port) : '(?::\\d+)?';
      const pathRx = esc(path).split('\\*').join('.*');
      return new RegExp('^' + schemeRx + ':\\/\\/' + hostRx + portRx + pathRx + _D, 'i').test(url);
    } catch (_) { return false; }
  }

  function _makePort(portId, name, sender) {
    const onMsg = _makeEvent(true);
    const onDisc = _makeEvent(true);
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
  function _connectPort(name, extra) {
    const portId = _FK + ':' + (_seq++);
    const port = _makePort(portId, name || '', { id: _ID });
    _rpc('wx.port.connect', Object.assign({ portId, name: name || '' }, extra || {})).catch(() => {});
    return port;
  }

  function _getURL(path) {
    const clean = String(path || '').replace(/^\/+/, '');
    return _ORIGIN + '/' + clean;
  }
  function _isTopFrame() {
    try { return typeof window !== 'undefined' && window === window.top; } catch (_) { return false; }
  }

  function _makeMessageEvent() {
    return _makeEvent(true,
    (msg, sender, sendResponse, msgId, state) => {
      // No listener arrived inside the buffer window: tell the host so the
      // sender gets Chrome's "Could not establish connection" instead of null.
      if (state && !state.replied) {
        state.replied = true;
        _rpc('wx.runtime.noReply', { msgId, hadListener: false }).catch(() => {});
      }
    },
    (listeners, args) => {
      const msg = args[0], sender = args[1], sendResponse = args[2];
      const msgId = args[3], state = args[4];
      let asyncFlag = false;
      for (const fn of listeners) {
        try {
          const r = fn(msg, sender, sendResponse);
          if (r === true) asyncFlag = true;
          else if (r && typeof r.then === 'function') {
            asyncFlag = true;
            r.then(val => sendResponse(val), () => sendResponse(undefined));
          }
        } catch (_) {}
      }
      if (!asyncFlag && state && !state.replied) {
        state.replied = true;
        _rpc('wx.runtime.noReply', { msgId, hadListener: true }).catch(() => {});
      }
      return asyncFlag;
    });
  }
  const _onMessage = _makeMessageEvent();
  const _onUserScriptMessage = _makeMessageEvent();
  const _onConnect = _makeEvent(true);
  const _onUserScriptConnect = _makeEvent(true);

  // User-script-world messaging is tagged so the host routes it to
  // runtime.onUserScriptMessage/onUserScriptConnect, never onMessage.
  function _runtimeSendMessage(userScript, args) {
    let msg, cb;
    if (typeof args[0] === 'string') {
      if (args[0] !== _ID) {
        cb = args.find(a => typeof a === 'function');
        return _withCb(
          Promise.reject(new Error('Messaging other extensions is not supported on this browser')), cb);
      }
      msg = args[1];
      cb = args.slice(2).find(a => typeof a === 'function');
    } else {
      msg = args[0];
      cb = args.slice(1).find(a => typeof a === 'function');
    }
    return _withCb(_rpc('wx.runtime.sendMessage', { msg, userScript: !!userScript }), cb);
  }
  function _runtimeConnect(userScript, args) {
    let info = {};
    if (typeof args[0] === 'string') {
      if (args[0] !== _ID) {
        throw new Error('Messaging other extensions is not supported on this browser');
      }
      info = args[1] || {};
    } else {
      info = args[0] || {};
    }
    return _connectPort(info.name || '', userScript ? { userScript: true } : {});
  }
  const _onStorageChanged = _makeEvent();
  const _storageAreaEvents = {
    local: _makeEvent(), sync: _makeEvent(), session: _makeEvent(), managed: _makeEvent()
  };

  const _runtime = {
    id: _ID,
    lastError: undefined,
    ContextType: {
      TAB: 'TAB', POPUP: 'POPUP', BACKGROUND: 'BACKGROUND',
      OFFSCREEN_DOCUMENT: 'OFFSCREEN_DOCUMENT', SIDE_PANEL: 'SIDE_PANEL', DEVTOOLS: 'DEVTOOLS'
    },
    OnInstalledReason: {
      INSTALL: 'install', UPDATE: 'update',
      CHROME_UPDATE: 'chrome_update', SHARED_MODULE_UPDATE: 'shared_module_update'
    },
    OnRestartRequiredReason: { APP_UPDATE: 'app_update', OS_UPDATE: 'os_update', PERIODIC: 'periodic' },
    PlatformOs: { ANDROID: 'android', MAC: 'mac', WIN: 'win', LINUX: 'linux', CROS: 'cros' },
    PlatformArch: { ARM: 'arm', ARM64: 'arm64', X86_32: 'x86-32', X86_64: 'x86-64' },
    RequestUpdateCheckStatus: { THROTTLED: 'throttled', NO_UPDATE: 'no_update', UPDATE_AVAILABLE: 'update_available' },
    getURL: _getURL,
    getManifest() { return JSON.parse(JSON.stringify(_MANIFEST)); },
    setUninstallURL(url, cb) { return _withCb(Promise.resolve(), cb); },
    openOptionsPage(cb) { return _withCb(_rpc('wx.runtime.openOptionsPage', {}).then(() => undefined), cb); },
    getPlatformInfo(cb) {
      return _withCb(Promise.resolve({ os: 'android', arch: 'arm64', nacl_arch: 'arm64' }), cb);
    },
    getBrowserInfo(cb) {
      return _withCb(Promise.resolve({
        name: 'Orion', vendor: 'Orion',
        version: String(_MANIFEST.version || ''), buildID: ''
      }), cb);
    },
    getBackgroundPage(cb) { return _withCb(Promise.resolve(null), cb); },
    getContexts(filter, cb) {
      if (typeof filter === 'function') { cb = filter; filter = null; }
      const typeMap = {
        background: 'BACKGROUND', popup: 'POPUP', options: 'TAB',
        content: 'TAB', sidepanel: 'SIDE_PANEL', offscreen: 'OFFSCREEN_DOCUMENT'
      };
      const ctx = {
        contextId: _FK,
        contextType: typeMap[_CTX] || 'TAB',
        documentId: _FK,
        documentOrigin: _ORIGIN,
        documentUrl: (typeof location !== 'undefined' && location.href) ? location.href : _ORIGIN + '/',
        frameId: 0,
        incognito: false,
        tabId: -1,
        windowId: 1
      };
      const applyFilter = (list) => {
        if (!filter || typeof filter !== 'object') return list;
        return list.filter(c =>
          (!Array.isArray(filter.contextTypes) || !filter.contextTypes.length ||
            filter.contextTypes.includes(c.contextType)) &&
          (!Array.isArray(filter.contextIds) || !filter.contextIds.length ||
            filter.contextIds.includes(c.contextId)) &&
          (!Array.isArray(filter.documentUrls) || !filter.documentUrls.length ||
            filter.documentUrls.includes(c.documentUrl)) &&
          (!Array.isArray(filter.documentOrigins) || !filter.documentOrigins.length ||
            filter.documentOrigins.includes(c.documentOrigin)) &&
          (!Array.isArray(filter.tabIds) || !filter.tabIds.length ||
            filter.tabIds.includes(c.tabId)) &&
          (!Array.isArray(filter.windowIds) || !filter.windowIds.length ||
            filter.windowIds.includes(c.windowId)) &&
          (!Array.isArray(filter.frameIds) || !filter.frameIds.length ||
            filter.frameIds.includes(c.frameId)));
      };
      // Host lists the contexts actually open (bg/popup/options/
      // offscreen/side panel); own ctx is only an RPC-failure fallback.
      const p = _rpc('wx.runtime.getContexts', {})
        .then(list => applyFilter(Array.isArray(list) ? list : [ctx]))
        .catch(() => applyFilter([ctx]));
      return _withCb(p, cb);
    },
    getFrameId(target) {
      if (!target) return -1;
      try {
        if (typeof window !== 'undefined' && target === window) return _isTopFrame() ? 0 : -1;
      } catch (_) {}
      return -1;
    },
    reload() { _rpc('wx.runtime.reload', {}).catch(() => {}); },
    restart() { _rpc('wx.runtime.reload', {}).catch(() => {}); },
    requestUpdateCheck(cb) { return _withCb(Promise.resolve({ status: 'no_update' }), cb); },
    sendNativeMessage(...args) {
      const cb = args.length && typeof args[args.length - 1] === 'function' ? args[args.length - 1] : undefined;
      return _withCb(_notSup('runtime.sendNativeMessage (native messaging)'), cb);
    },
    connectNative(name) {
      throw new Error('runtime.connectNative (native messaging) is not supported on this browser');
    },
    getPackageDirectoryEntry(cb) { return _withCb(_notSup('runtime.getPackageDirectoryEntry'), cb); },
    sendMessage(...args) { return _runtimeSendMessage(false, args); },
    connect(...args) { return _runtimeConnect(false, args); },
    onMessage: _onMessage,
    onConnect: _onConnect,
    onMessageExternal: _makeEvent(),
    onConnectExternal: _makeEvent(),
    onInstalled: _makeEvent(true),
    onStartup: _makeEvent(true),
    onSuspend: _makeEvent(),
    onSuspendCanceled: _makeEvent(),
    onUpdateAvailable: _makeEvent(),
    onBrowserUpdateAvailable: _makeEvent(),
    onRestartRequired: _makeEvent()
  };
  // Chrome exposes these in the background / extension pages only; a
  // content script touching them is a genuine missing API.
  if (_CTX !== 'content') {
    _runtime.onUserScriptMessage = _onUserScriptMessage;
    _runtime.onUserScriptConnect = _onUserScriptConnect;
  }

  function _makeStorageArea(area) {
    const managed = area === 'managed';
    const areaObj = {
      QUOTA_BYTES: area === 'sync' ? 102400 : 10485760,
      QUOTA_BYTES_PER_ITEM: area === 'sync' ? 8192 : 4194304,
      MAX_ITEMS: area === 'sync' ? 512 : 100000,
      MAX_WRITE_OPERATIONS_PER_HOUR: 1800,
      MAX_WRITE_OPERATIONS_PER_MINUTE: 120,
      MAX_SUSTAINED_WRITE_OPERATIONS_PER_MINUTE: 1000000,
      onChanged: _storageAreaEvents[area],
      get(keys, cb) {
        if (typeof keys === 'function') { cb = keys; keys = null; }
        let reqKeys = null, defaults = null;
        if (typeof keys === 'string') reqKeys = [keys];
        else if (Array.isArray(keys)) reqKeys = keys;
        else if (keys && typeof keys === 'object') { reqKeys = Object.keys(keys); defaults = keys; }
        if (managed) return _withCb(Promise.resolve(Object.assign({}, defaults || {})), cb);
        const p = _rpc('wx.storage.get', { area, keys: reqKeys }).then(data =>
          Object.assign({}, defaults || {}, data || {}));
        return _withCb(p, cb);
      },
      set(items, cb) {
        if (managed) return _withCb(Promise.reject(new Error('Managed storage is read-only')), cb);
        return _withCb(_rpc('wx.storage.set', { area, items: items || {} }).then(() => undefined), cb);
      },
      remove(keys, cb) {
        if (managed) return _withCb(Promise.reject(new Error('Managed storage is read-only')), cb);
        const arr = typeof keys === 'string' ? [keys] : (Array.isArray(keys) ? keys : []);
        return _withCb(_rpc('wx.storage.remove', { area, keys: arr }).then(() => undefined), cb);
      },
      clear(cb) {
        if (managed) return _withCb(Promise.reject(new Error('Managed storage is read-only')), cb);
        return _withCb(_rpc('wx.storage.clear', { area }).then(() => undefined), cb);
      },
      getKeys(cb) {
        if (managed) return _withCb(Promise.resolve([]), cb);
        return _withCb(
          _rpc('wx.storage.get', { area, keys: null }).then(data => Object.keys(data || {})), cb);
      },
      getBytesInUse(keys, cb) {
        if (typeof keys === 'function') { cb = keys; keys = null; }
        if (managed) return _withCb(Promise.resolve(0), cb);
        const reqKeys = typeof keys === 'string' ? [keys] : (Array.isArray(keys) ? keys : null);
        const p = _rpc('wx.storage.get', { area, keys: reqKeys })
          .then(data => {
            try {
              let total = 0;
              for (const k of Object.keys(data || {})) {
                total += new TextEncoder().encode(k).length +
                  new TextEncoder().encode(JSON.stringify(data[k])).length;
              }
              return total;
            } catch (_) { return 0; }
          })
          .catch(() => 0);
        return _withCb(p, cb);
      },
      setAccessLevel(opts, cb) { return _withCb(Promise.resolve(), cb); }
    };
    if (area === 'session') {
      areaObj.QUOTA_BYTES = 10485760;
      delete areaObj.MAX_ITEMS;
      delete areaObj.QUOTA_BYTES_PER_ITEM;
    }
    return areaObj;
  }
  const _storage = {
    AccessLevel: { TRUSTED_CONTEXTS: 'TRUSTED_CONTEXTS', TRUSTED_AND_UNTRUSTED_CONTEXTS: 'TRUSTED_AND_UNTRUSTED_CONTEXTS' },
    local: _makeStorageArea('local'),
    sync: _makeStorageArea('sync'),
    session: _makeStorageArea('session'),
    managed: _makeStorageArea('managed'),
    onChanged: _onStorageChanged
  };

  // Alarms are host-scheduled (survive background teardown); no JS timers here.
  const _onAlarm = _makeEvent(true);
  const _alarms = {
    create(nameOrInfo, maybeInfo, cb) {
      let name = '', info = {};
      if (typeof nameOrInfo === 'string') { name = nameOrInfo; info = maybeInfo || {}; }
      else if (nameOrInfo && typeof nameOrInfo === 'object') { info = nameOrInfo; name = info.name || ''; }
      if (typeof maybeInfo === 'function') cb = maybeInfo;
      return _withCb(_rpc('wx.alarms.create', { name, info }).then(() => undefined), cb);
    },
    get(name, cb) {
      if (typeof name === 'function') { cb = name; name = ''; }
      return _withCb(_rpc('wx.alarms.get', { name: name || '' }), cb);
    },
    getAll(cb) { return _withCb(_rpc('wx.alarms.getAll', {}), cb); },
    clear(name, cb) {
      if (typeof name === 'function') { cb = name; name = ''; }
      return _withCb(_rpc('wx.alarms.clear', { name: name || '' }), cb);
    },
    clearAll(cb) { return _withCb(_rpc('wx.alarms.clearAll', {}), cb); },
    onAlarm: _onAlarm
  };

  const _permissions = {
    contains(perms, cb) { return _withCb(_rpc('wx.permissions.contains', { perms: perms || {} }), cb); },
    getAll(cb) { return _withCb(_rpc('wx.permissions.getAll', {}), cb); },
    request(perms, cb) { return _withCb(_rpc('wx.permissions.request', { perms: perms || {} }), cb); },
    remove(perms, cb) { return _withCb(_rpc('wx.permissions.remove', { perms: perms || {} }), cb); },
    onAdded: _makeEvent(),
    onRemoved: _makeEvent()
  };

  // Commands come from manifest.commands; the host only pushes wx.commands.command.
  const _commands = {
    getAll(cb) {
      const src = (_MANIFEST && _MANIFEST.commands) || {};
      const list = Object.keys(src).map(name => {
        const c = src[name] || {};
        const key = c.suggested_key || {};
        return {
          name,
          description: c.description || '',
          shortcut: key.default || '',
          suggestedKey: key.default || ''
        };
      });
      return _withCb(Promise.resolve(list), cb);
    },
    update(detail, cb) { return _withCb(Promise.resolve(), cb); },
    reset(name, cb) {
      if (typeof name === 'function') cb = name;
      return _withCb(Promise.resolve(), cb);
    },
    onCommand: _makeEvent(true)
  };

  const _ctxOnClick = new Map();
  const _contextMenus = {
    create(props, cb) {
      const p = Object.assign({}, props || {});
      if (!p.id) p.id = 'ctx_' + (_seq++);
      if (typeof p.onclick === 'function') _ctxOnClick.set(String(p.id), p.onclick);
      delete p.onclick;
      const done = _rpc('wx.contextMenus.create', { props: p }).then(() => p.id);
      if (typeof cb === 'function') {
        done.then(
          () => { _runtime.lastError = undefined; try { cb(); } catch (_) {} },
          err => {
            _runtime.lastError = { message: String(err && err.message || err || 'Error') };
            try { cb(); } catch (_) {}
            _runtime.lastError = undefined;
          });
      } else {
        done.catch(() => {});
      }
      return p.id;
    },
    update(id, props, cb) {
      const p = Object.assign({}, props || {});
      if (typeof p.onclick === 'function') _ctxOnClick.set(String(id), p.onclick);
      delete p.onclick;
      return _withCb(_rpc('wx.contextMenus.update', { id, props: p }).then(() => undefined), cb);
    },
    remove(id, cb) {
      _ctxOnClick.delete(String(id));
      return _withCb(_rpc('wx.contextMenus.remove', { id }).then(() => undefined), cb);
    },
    removeAll(cb) {
      _ctxOnClick.clear();
      return _withCb(_rpc('wx.contextMenus.removeAll', {}).then(() => undefined), cb);
    },
    refresh(cb) { return _withCb(Promise.resolve(), cb); },
    onClicked: _makeEvent(true),
    onShown: _makeEvent(),
    onHidden: _makeEvent()
  };

  const _cookies = {
    get(details, cb) { return _withCb(_rpc('wx.cookies.get', { details: details || {} }), cb); },
    getAll(details, cb) {
      if (typeof details === 'function') { cb = details; details = {}; }
      return _withCb(_rpc('wx.cookies.getAll', { details: details || {} }), cb);
    },
    set(details, cb) { return _withCb(_rpc('wx.cookies.set', { details: details || {} }), cb); },
    remove(details, cb) { return _withCb(_rpc('wx.cookies.remove', { details: details || {} }), cb); },
    getAllCookieStores(cb) {
      return _withCb(Promise.resolve([{ id: '0', tabIds: [], incognito: false }]), cb);
    },
    onChanged: _makeEvent()
  };

  const _i18n = {
    getMessage(name, subs) {
      if (!name) return '';
      const key = String(name);
      if (key === '@@extension_id') return _ID;
      if (key === '@@ui_locale') return _i18n.getUILanguage().replace('-', '_');
      if (key === '@@bidi_dir') return 'ltr';
      if (key === '@@bidi_reversed_dir') return 'rtl';
      if (key === '@@bidi_start_edge') return 'left';
      if (key === '@@bidi_end_edge') return 'right';
      let v = _LOCALES[key];
      if (v === undefined) {
        const low = key.toLowerCase();
        for (const k in _LOCALES) { if (k.toLowerCase() === low) { v = _LOCALES[k]; break; } }
      }
      if (v === undefined) return '';
      // Value may be "message\u0001{placeholdersJson}".
      let msg = String(v);
      let placeholders = {};
      const sep = msg.indexOf('\u0001');
      if (sep >= 0) {
        try { placeholders = JSON.parse(msg.substring(sep + 1)) || {}; } catch (_) { placeholders = {}; }
        msg = msg.substring(0, sep);
      }
      const arr = subs === undefined ? [] : (Array.isArray(subs) ? subs : [subs]);
      const protect = s => String(s).split(_D + _D).join('\u0002');
      msg = protect(msg);
      const phByLower = {};
      for (const pk in placeholders) phByLower[pk.toLowerCase()] = placeholders[pk];
      msg = msg.replace(new RegExp('\\' + _D + '([A-Za-z0-9_]+)\\' + _D, 'g'), (m, pname) => {
        const ph = phByLower[String(pname).toLowerCase()];
        if (ph && typeof ph.content === 'string') return protect(ph.content);
        return m;
      });
      msg = msg.replace(new RegExp('\\' + _D + '([1-9])', 'g'), (m, n) => {
        const val = arr[Number(n) - 1];
        return val === undefined || val === null ? '' : String(val);
      });
      return msg.split('\u0002').join(_D);
    },
    getUILanguage() { return (typeof navigator !== 'undefined' && navigator.language) || 'en-US'; },
    getAcceptLanguages(cb) {
      const langs = (typeof navigator !== 'undefined' && navigator.languages) || ['en-US'];
      return _withCb(Promise.resolve(Array.from(langs)), cb);
    },
    detectLanguage(text, cb) {
      return _withCb(Promise.resolve({ isReliable: false, languages: [{ language: 'en', percentage: 100 }] }), cb);
    }
  };

  function _tabAction(action, tabId, props) {
    return _rpc('wx.tabs.action', {
      action,
      tabId: (tabId === undefined ? null : tabId),
      props: props || {}
    });
  }
  // MV2 tabs.executeScript/insertCSS/removeCSS routed onto the scripting RPC.
  function _mv2Injection(tabId, details) {
    const d = details || {};
    const target = { tabId: (tabId === undefined ? null : tabId) };
    if (d.allFrames) target.allFrames = true;
    if (d.frameId !== undefined && d.frameId !== null) target.frameIds = [d.frameId];
    const inj = { target };
    if (d.file) inj.files = [d.file];
    if (d.code !== undefined) inj.code = d.code;
    if (d.css !== undefined) inj.css = d.css;
    if (d.runAt) inj.runAt = d.runAt;
    if (d.matchAboutBlank !== undefined) inj.matchAboutBlank = d.matchAboutBlank;
    inj.origin = d.cssOrigin || 'author';
    return inj;
  }

  const _tabs = {
    TAB_ID_NONE: -1,
    query(queryInfo, cb) {
      if (typeof queryInfo === 'function') { cb = queryInfo; queryInfo = {}; }
      return _withCb(_rpc('wx.tabs.query', queryInfo || {}), cb);
    },
    create(createProps, cb) {
      return _withCb(_rpc('wx.tabs.create', createProps || {}), cb);
    },
    get(tabId, cb) {
      const p = _rpc('wx.tabs.query', {}).then(list => {
        const found = (list || []).find(t => t.id === tabId);
        if (!found) throw new Error('No tab with id: ' + tabId);
        return found;
      });
      return _withCb(p, cb);
    },
    getCurrent(cb) {
      // Chrome: only a content script / extension page inside a tab has a
      // current tab; background and popup contexts get undefined.
      if (_CTX !== 'content') return _withCb(Promise.resolve(undefined), cb);
      return _withCb(
        _rpc('wx.tabs.query', { active: true, currentWindow: true }).then(list => (list || [])[0]), cb);
    },
    getAllInWindow(windowId, cb) {
      if (typeof windowId === 'function') cb = windowId;
      return _withCb(_rpc('wx.tabs.query', {}), cb);
    },
    getSelected(windowId, cb) {
      if (typeof windowId === 'function') cb = windowId;
      return _tabs.getCurrent(cb);
    },
    update(tabId, props, cb) {
      if (tabId && typeof tabId === 'object') { cb = props; props = tabId; tabId = null; }
      if (typeof props === 'function') { cb = props; props = {}; }
      return _withCb(_tabAction('update', tabId, props || {}), cb);
    },
    reload(tabId, reloadProperties, cb) {
      if (typeof tabId === 'function') { cb = tabId; tabId = null; reloadProperties = {}; }
      else if (tabId && typeof tabId === 'object') { cb = reloadProperties; reloadProperties = tabId; tabId = null; }
      else if (typeof reloadProperties === 'function') { cb = reloadProperties; reloadProperties = {}; }
      return _withCb(_tabAction('reload', tabId, reloadProperties || {}).then(() => undefined), cb);
    },
    remove(tabIds, cb) {
      const ids = Array.isArray(tabIds) ? tabIds : [tabIds];
      return _withCb(
        Promise.all(ids.map(id => _tabAction('remove', id, {}))).then(() => undefined), cb);
    },
    duplicate(tabId, cb) {
      if (typeof tabId === 'function') { cb = tabId; tabId = null; }
      return _withCb(_tabAction('duplicate', tabId, {}), cb);
    },
    move(tabIds, moveProperties, cb) {
      const single = !Array.isArray(tabIds);
      const ids = single ? [tabIds] : tabIds;
      const p = Promise.all(ids.map(id => _tabAction('move', id, moveProperties || {})))
        .then(list => single ? list[0] : list);
      return _withCb(p, cb);
    },
    highlight(highlightInfo, cb) {
      const info = highlightInfo || {};
      const first = Array.isArray(info.tabs) ? info.tabs[0] : info.tabs;
      return _withCb(_tabAction('highlight', first === undefined ? null : first, info), cb);
    },
    group(options, cb) {
      const opts = options || {};
      const gid = (opts.groupId !== undefined && opts.groupId !== null) ? opts.groupId : 1;
      return _withCb(Promise.resolve(gid), cb);
    },
    ungroup(tabIds, cb) { return _withCb(Promise.resolve(), cb); },
    getZoom(tabId, cb) {
      if (typeof tabId === 'function') { cb = tabId; tabId = null; }
      return _withCb(_tabAction('getZoom', tabId, {}), cb);
    },
    setZoom(tabId, zoomFactor, cb) {
      if (typeof tabId === 'number' && typeof zoomFactor === 'function') {
        cb = zoomFactor; zoomFactor = tabId; tabId = null;
      }
      return _withCb(
        _tabAction('setZoom', tabId, { zoomFactor }).then(() => undefined), cb);
    },
    getZoomSettings(tabId, cb) {
      if (typeof tabId === 'function') cb = tabId;
      return _withCb(Promise.resolve({
        mode: 'automatic', scope: 'per-origin', defaultZoomFactor: 1
      }), cb);
    },
    setZoomSettings(tabId, zoomSettings, cb) {
      if (tabId && typeof tabId === 'object') { cb = zoomSettings; }
      else if (typeof zoomSettings === 'function') cb = zoomSettings;
      return _withCb(Promise.resolve(), cb);
    },
    detectLanguage(tabId, cb) {
      if (typeof tabId === 'function') { cb = tabId; tabId = null; }
      return _withCb(_tabAction('detectLanguage', tabId, {}), cb);
    },
    captureVisibleTab(windowId, options, cb) {
      let opts = options;
      if (typeof windowId === 'function') { cb = windowId; opts = {}; }
      else if (windowId && typeof windowId === 'object') { cb = options; opts = windowId; }
      else if (typeof options === 'function') { cb = options; opts = {}; }
      opts = opts || {};
      const p = _rpc('wx.tabs.capture', {
        tabId: null,
        format: opts.format || 'png',
        quality: (opts.quality === undefined ? null : opts.quality)
      });
      return _withCb(p, cb);
    },
    discard(tabId, cb) {
      if (typeof tabId === 'function') { cb = tabId; tabId = null; }
      const p = tabId === null || tabId === undefined
        ? Promise.resolve(undefined)
        : _rpc('wx.tabs.query', {}).then(list => {
            const t = (list || []).find(x => x.id === tabId);
            return t ? Object.assign({}, t, { discarded: true }) : undefined;
          }).catch(() => undefined);
      return _withCb(p, cb);
    },
    goForward(tabId, cb) {
      if (typeof tabId === 'function') { cb = tabId; tabId = null; }
      return _withCb(_tabAction('goForward', tabId, {}).then(() => undefined), cb);
    },
    goBack(tabId, cb) {
      if (typeof tabId === 'function') { cb = tabId; tabId = null; }
      return _withCb(_tabAction('goBack', tabId, {}).then(() => undefined), cb);
    },
    connect(tabId, connectInfo) {
      const info = connectInfo || {};
      return _connectPort(info.name || '', {
        tabId,
        frameId: (info.frameId === undefined ? null : info.frameId)
      });
    },
    sendMessage(tabId, msg, options, cb) {
      if (typeof options === 'function') { cb = options; options = {}; }
      const opts = options || {};
      return _withCb(_rpc('wx.tabs.sendMessage', {
        tabId, msg, frameId: (opts.frameId === undefined ? null : opts.frameId)
      }), cb);
    },
    executeScript(tabId, details, cb) {
      if (tabId && typeof tabId === 'object') { cb = details; details = tabId; tabId = null; }
      const inj = _mv2Injection(tabId, details);
      const p = _rpc('wx.scripting.executeScript', { injection: inj }).then(res => {
        if (!Array.isArray(res)) return res === undefined ? [] : [res];
        return res.map(r => (r && typeof r === 'object' && 'result' in r) ? r.result : r);
      });
      return _withCb(p, cb);
    },
    insertCSS(tabId, details, cb) {
      if (tabId && typeof tabId === 'object') { cb = details; details = tabId; tabId = null; }
      return _withCb(
        _rpc('wx.scripting.insertCSS', { injection: _mv2Injection(tabId, details) })
          .then(() => undefined), cb);
    },
    removeCSS(tabId, details, cb) {
      if (tabId && typeof tabId === 'object') { cb = details; details = tabId; tabId = null; }
      return _withCb(
        _rpc('wx.scripting.removeCSS', { injection: _mv2Injection(tabId, details) })
          .then(() => undefined), cb);
    },
    onCreated: _makeEvent(),
    onUpdated: _makeEvent(),
    onMoved: _makeEvent(),
    onActivated: _makeEvent(),
    onHighlighted: _makeEvent(),
    onDetached: _makeEvent(),
    onAttached: _makeEvent(),
    onRemoved: _makeEvent(),
    onReplaced: _makeEvent(),
    onZoomChange: _makeEvent(),
    onSelectionChanged: _makeEvent(),
    onActiveChanged: _makeEvent(),
    onHighlightChanged: _makeEvent()
  };

  const _tabGroups = {
    TAB_GROUP_ID_NONE: -1,
    get(groupId, cb) {
      return _withCb(Promise.resolve({
        id: groupId, title: '', color: 'grey', collapsed: false, windowId: 1
      }), cb);
    },
    query(queryInfo, cb) {
      if (typeof queryInfo === 'function') cb = queryInfo;
      return _withCb(Promise.resolve([]), cb);
    },
    update(groupId, updateProperties, cb) {
      if (typeof updateProperties === 'function') cb = updateProperties;
      return _withCb(Promise.resolve({
        id: groupId, title: (updateProperties && updateProperties.title) || '',
        color: (updateProperties && updateProperties.color) || 'grey',
        collapsed: !!(updateProperties && updateProperties.collapsed), windowId: 1
      }), cb);
    },
    move(groupId, moveProperties, cb) {
      if (typeof moveProperties === 'function') cb = moveProperties;
      return _tabGroups.get(groupId, cb);
    },
    onCreated: _makeEvent(),
    onUpdated: _makeEvent(),
    onMoved: _makeEvent(),
    onRemoved: _makeEvent()
  };

  function _windowObj(populate) {
    const base = {
      id: 1, focused: true, top: 0, left: 0,
      width: (typeof innerWidth !== 'undefined' ? innerWidth : 0),
      height: (typeof innerHeight !== 'undefined' ? innerHeight : 0),
      type: 'normal', state: 'normal', incognito: false, alwaysOnTop: false
    };
    if (!populate) return Promise.resolve(base);
    return _rpc('wx.tabs.query', {})
      .then(tabs => Object.assign({}, base, { tabs: tabs || [] }))
      .catch(() => Object.assign({}, base, { tabs: [] }));
  }
  const _windows = {
    WINDOW_ID_NONE: -2,
    WINDOW_ID_CURRENT: -1,
    getCurrent(getInfo, cb) {
      if (typeof getInfo === 'function') { cb = getInfo; getInfo = {}; }
      return _withCb(_windowObj(!!(getInfo && getInfo.populate)), cb);
    },
    getLastFocused(getInfo, cb) {
      if (typeof getInfo === 'function') { cb = getInfo; getInfo = {}; }
      return _withCb(_windowObj(!!(getInfo && getInfo.populate)), cb);
    },
    get(windowId, getInfo, cb) {
      if (typeof getInfo === 'function') { cb = getInfo; getInfo = {}; }
      return _withCb(_windowObj(!!(getInfo && getInfo.populate)), cb);
    },
    getAll(getInfo, cb) {
      if (typeof getInfo === 'function') { cb = getInfo; getInfo = {}; }
      return _withCb(_windowObj(!!(getInfo && getInfo.populate)).then(w => [w]), cb);
    },
    create(createData, cb) {
      const data = createData || {};
      const urls = data.url === undefined ? [undefined]
        : (Array.isArray(data.url) ? data.url : [data.url]);
      const p = Promise.all(urls.map(u =>
        _rpc('wx.tabs.create', u ? { url: u, active: data.focused !== false } : {})))
        .then(tabs => _windowObj(false).then(w => Object.assign({}, w, { tabs })));
      return _withCb(p, cb);
    },
    update(windowId, updateInfo, cb) {
      if (typeof updateInfo === 'function') cb = updateInfo;
      return _withCb(_windowObj(false), cb);
    },
    remove(windowId, cb) {
      if (typeof windowId === 'function') cb = windowId;
      return _withCb(Promise.resolve(), cb);
    },
    onCreated: _makeEvent(),
    onRemoved: _makeEvent(),
    onFocusChanged: _makeEvent(),
    onBoundsChanged: _makeEvent()
  };

  function _mainFrame(details) {
    const d = details || {};
    const tabId = (d.tabId === undefined || d.tabId === null) ? null : d.tabId;
    const query = tabId === null
      ? _rpc('wx.tabs.query', { active: true, currentWindow: true })
      : _rpc('wx.tabs.query', {});
    return query.then(list => {
      const tabs = list || [];
      const tab = tabId === null ? tabs[0] : tabs.find(t => t.id === tabId);
      return {
        frameId: 0,
        parentFrameId: -1,
        url: (tab && tab.url) || '',
        errorOccurred: false,
        tabId: tab ? tab.id : tabId
      };
    }).catch(() => ({
      frameId: 0, parentFrameId: -1, url: '', errorOccurred: false, tabId
    }));
  }
  const _webNavigation = {
    onBeforeNavigate: _makeEvent(),
    onCommitted: _makeEvent(),
    onDOMContentLoaded: _makeEvent(),
    onCompleted: _makeEvent(),
    onErrorOccurred: _makeEvent(),
    onCreatedNavigationTarget: _makeEvent(),
    onReferenceFragmentUpdated: _makeEvent(),
    onTabReplaced: _makeEvent(),
    onHistoryStateUpdated: _makeEvent(),
    getFrame(details, cb) {
      const d = details || {};
      if (d.frameId !== undefined && d.frameId !== null && d.frameId !== 0) {
        return _withCb(Promise.resolve(null), cb);
      }
      return _withCb(_mainFrame(d), cb);
    },
    getAllFrames(details, cb) {
      return _withCb(_mainFrame(details || {}).then(f => [f]), cb);
    }
  };

  // webRequest: listeners are registered with the host per stage; the host calls
  // globalThis.__osirisWebRequest(stage, detailsJsonString) synchronously and expects a
  // JSON string back: {cancel, redirectUrl, requestHeaders, responseHeaders, authCredentials}.
  const _wrStages = {};
  const _wrEverRegistered = {};
  function _wrEvent(stage) {
    const entries = [];
    _wrStages[stage] = entries;
    return {
      addListener(fn, filter, extraInfoSpec) {
        if (typeof fn !== 'function') return;
        _wrEverRegistered[stage] = true;
        entries.push({ fn, filter: filter || {}, extraInfoSpec: extraInfoSpec || [] });
        _rpc('wx.webRequest.register', {
          stage, filter: filter || {}, extraInfoSpec: extraInfoSpec || []
        }).catch(() => {});
      },
      removeListener(fn) {
        const i = entries.findIndex(e => e.fn === fn);
        if (i >= 0) entries.splice(i, 1);
        if (!entries.length) {
          _rpc('wx.webRequest.unregister', { stage }).catch(() => {});
        }
      },
      hasListener(fn) { return entries.some(e => e.fn === fn); },
      hasListeners() { return entries.length > 0; },
      _entries: entries
    };
  }
  function _wrMatches(filter, details) {
    const f = filter || {};
    if (Array.isArray(f.urls) && f.urls.length) {
      if (!f.urls.some(p => _matchPatternTest(p, details.url || ''))) return false;
    }
    if (Array.isArray(f.types) && f.types.length && details.type) {
      if (!f.types.includes(details.type)) return false;
    }
    if (f.tabId !== undefined && f.tabId !== null && f.tabId !== -1 &&
        details.tabId !== undefined && details.tabId !== f.tabId) return false;
    if (f.windowId !== undefined && f.windowId !== null && f.windowId !== -1 &&
        details.windowId !== undefined && details.windowId !== f.windowId) return false;
    return true;
  }
  // Async (Promise-returning) blocking listeners: the host evaluateJavascript
  // call cannot await, so a pending result is parked under a token and the
  // host polls __osirisWebRequestPoll until it lands or its deadline passes.
  const _wrPending = {};
  let _wrSeq = 0;
  function _wrMerge(out, r) {
    if (!r || typeof r !== 'object') return;
    if (r.cancel) out.cancel = true;
    if (r.redirectUrl) out.redirectUrl = r.redirectUrl;
    if (r.requestHeaders) out.requestHeaders = r.requestHeaders;
    if (r.responseHeaders) out.responseHeaders = r.responseHeaders;
    if (r.authCredentials) out.authCredentials = r.authCredentials;
  }
  globalThis.__osirisWebRequest = function(stage, detailsJsonString) {
    let details = {};
    try {
      details = typeof detailsJsonString === 'string'
        ? JSON.parse(detailsJsonString) : (detailsJsonString || {});
    } catch (_) { details = {}; }
    const entries = _wrStages[stage] || [];
    // Host has a registration for this stage but this background instance
    // has not registered yet (still booting): tell the host to wait, not
    // silently allow. Once registered (even if later removed) this stops.
    if (!entries.length && !_wrEverRegistered[stage]) {
      return JSON.stringify({ __notReady: true });
    }
    const out = {};
    const promises = [];
    const ctx = { stage, requestId: String(details.requestId || ''), out };
    const prevCtx = _wrCurrentCtx;
    _wrCurrentCtx = ctx;
    try {
      for (const e of entries) {
        if (!_wrMatches(e.filter, details)) continue;
        let r;
        try { r = e.fn(details); } catch (err) {
          try { console.error('[orion-wx] webRequest listener: ' +
            String(err && err.message || err)); } catch (_) {}
          continue;
        }
        if (r && typeof r.then === 'function') {
          promises.push(Promise.resolve(r).then(v => _wrMerge(out, v), () => {}));
        } else {
          _wrMerge(out, r);
        }
      }
    } finally {
      _wrCurrentCtx = prevCtx;
    }
    if (!promises.length) {
      try { return JSON.stringify(out); } catch (_) { return '{}'; }
    }
    const token = 'wr' + (++_wrSeq);
    _wrPending[token] = null;
    _wrPendingCtx.set(ctx.requestId, ctx);
    Promise.all(promises).then(() => {
      _wrPendingCtx.delete(ctx.requestId);
      try { _wrPending[token] = JSON.stringify(out); } catch (_) { _wrPending[token] = '{}'; }
    });
    return JSON.stringify({ __pending: token });
  };
  globalThis.__osirisWebRequestPoll = function(token) {
    if (!(token in _wrPending)) return '{}';
    const v = _wrPending[token];
    if (v === null) return '';
    delete _wrPending[token];
    return v;
  };
  // Firefox webRequest.filterResponseData: WebView cannot hand its response
  // stream to JS, so when a listener asks for a filter the host fetches the
  // response itself (fetch-proxy path) and pipes the body through here in
  // chunks; whatever the extension writes is served as the response body.
  const _streamFilters = new Map();
  const _wrPendingCtx = new Map();
  let _wrCurrentCtx = null;
  function _sfB64ToBytes(b64) {
    const bin = atob(b64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return bytes;
  }
  function _sfBytesToB64(bytes) {
    let bin = '';
    const chunk = 0x8000;
    for (let i = 0; i < bytes.length; i += chunk) {
      bin += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
    }
    return btoa(bin);
  }
  function _makeStreamFilter() {
    const f = {
      status: 'uninitialized',
      error: '',
      onstart: null,
      ondata: null,
      onstop: null,
      onerror: null,
      _writes: [],
      _closed: false,
      _disconnected: false,
      _suspended: false,
      write(data) {
        if (f._closed || f._disconnected) throw new Error('StreamFilter is closed');
        let bytes;
        if (data instanceof ArrayBuffer) bytes = new Uint8Array(data);
        else if (ArrayBuffer.isView(data)) {
          bytes = new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
        } else {
          throw new Error('StreamFilter.write requires an ArrayBuffer');
        }
        f._writes.push(_sfBytesToB64(bytes));
      },
      close() {
        if (!f._closed) { f._closed = true; f.status = 'closed'; }
      },
      disconnect() {
        if (!f._closed && !f._disconnected) {
          f._disconnected = true;
          f.status = 'disconnected';
        }
      },
      suspend() {
        if (f.status === 'transferringdata') {
          f._suspended = true;
          f.status = 'suspended';
        }
      },
      resume() {
        if (f._suspended) { f._suspended = false; f.status = 'transferringdata'; }
      }
    };
    return f;
  }
  function _filterResponseData(requestId) {
    const id = String(requestId);
    const ctx = (_wrCurrentCtx && _wrCurrentCtx.requestId === id)
      ? _wrCurrentCtx : _wrPendingCtx.get(id);
    if (!ctx || (ctx.stage !== 'onBeforeRequest' && ctx.stage !== 'onHeadersReceived')) {
      throw new Error('filterResponseData must be called from a blocking webRequest listener');
    }
    let f = _streamFilters.get(id);
    if (!f) {
      f = _makeStreamFilter();
      _streamFilters.set(id, f);
    }
    ctx.out.__streamFilter = true;
    return f;
  }
  function _sfState(f) {
    if (!f) {
      return JSON.stringify({
        writes: [], closed: true, disconnected: true, suspended: false,
        status: 'disconnected'
      });
    }
    const writes = f._writes;
    f._writes = [];
    return JSON.stringify({
      writes, closed: f._closed, disconnected: f._disconnected,
      suspended: f._suspended, status: f.status
    });
  }
  globalThis.__osirisStreamStart = function(id) {
    const f = _streamFilters.get(String(id));
    if (f && f.status === 'uninitialized') {
      f.status = 'transferringdata';
      if (typeof f.onstart === 'function') { try { f.onstart({}); } catch (_) {} }
    }
    return _sfState(f);
  };
  globalThis.__osirisStreamChunk = function(id, b64) {
    const f = _streamFilters.get(String(id));
    if (f && !f._closed && !f._disconnected && typeof f.ondata === 'function') {
      const bytes = _sfB64ToBytes(b64);
      try { f.ondata({ data: bytes.buffer }); } catch (_) {}
    }
    return _sfState(f);
  };
  globalThis.__osirisStreamStop = function(id) {
    const f = _streamFilters.get(String(id));
    if (f && !f._closed && !f._disconnected) {
      f.status = 'finishedtransferringdata';
      if (typeof f.onstop === 'function') { try { f.onstop({}); } catch (_) {} }
    }
    return _sfState(f);
  };
  globalThis.__osirisStreamError = function(id, message) {
    const f = _streamFilters.get(String(id));
    if (f) {
      f.status = 'failed';
      f.error = String(message || 'Stream filter failed');
      if (typeof f.onerror === 'function') { try { f.onerror({}); } catch (_) {} }
      _streamFilters.delete(String(id));
    }
    return _sfState(f);
  };
  globalThis.__osirisStreamState = function(id) {
    return _sfState(_streamFilters.get(String(id)));
  };
  globalThis.__osirisStreamDone = function(id) {
    _streamFilters.delete(String(id));
    return '{}';
  };

  // browser.publicSuffix (Firefox 153+ / Chrome 153+) over a compact embedded
  // suffix list (common multi-part ICANN suffixes + well-known private
  // suffixes, not the full PSL). This API is SYNCHRONOUS: getDomain returns
  // the registrable domain string (or null) directly, never a Promise —
  // uBlock Origin calls it inline and treats the result as a string.
  const _pslIcann = new Set((
    'co.uk org.uk me.uk net.uk ac.uk gov.uk nhs.uk police.uk mod.uk sch.uk ' +
    'co.in org.in net.in gov.in ac.in edu.in res.in mil.in firm.in ind.in gen.in nic.in ' +
    'com.au net.au org.au edu.au gov.au asn.au id.au ' +
    'co.nz org.nz net.nz ac.nz govt.nz school.nz ' +
    'co.jp ne.jp or.jp go.jp ac.jp ad.jp ed.jp gr.jp lg.jp ' +
    'com.br net.br org.br gov.br mil.br edu.br ' +
    'com.cn net.cn org.cn gov.cn edu.cn ac.cn ' +
    'com.tw org.tw net.tw gov.tw edu.tw com.hk org.hk net.hk gov.hk edu.hk ' +
    'com.sg org.sg net.sg gov.sg edu.sg co.kr or.kr ne.kr go.kr ac.kr ' +
    'co.za org.za net.za gov.za ac.za com.mx org.mx gob.mx edu.mx ' +
    'com.ar org.ar gob.ar net.ar com.tr org.tr net.tr gov.tr edu.tr ' +
    'co.il org.il net.il gov.il ac.il co.id or.id ac.id go.id sch.id ' +
    'com.ua org.ua net.ua gov.ua edu.ua com.pl org.pl net.pl gov.pl edu.pl ' +
    'com.vn org.vn net.vn gov.vn edu.vn co.th ac.th go.th or.th net.th ' +
    'com.my org.my net.my gov.my edu.my com.ph org.ph net.ph gov.ph edu.ph ' +
    'com.pk org.pk net.pk gov.pk edu.pk com.bd org.bd net.bd gov.bd ac.bd ' +
    'com.lk org.lk gov.lk ac.lk com.np org.np gov.np edu.np ' +
    'com.eg org.eg gov.eg edu.eg com.ng org.ng gov.ng edu.ng ' +
    'co.ke or.ke go.ke ac.ke com.gh org.gh gov.gh edu.gh ' +
    'com.pe org.pe gob.pe edu.pe gob.cl gov.cl com.co org.co gov.co edu.co ' +
    'com.ve org.ve gob.ve com.uy org.uy gub.uy com.py org.py gov.py ' +
    'com.bo org.bo gob.bo com.ec org.ec gob.ec com.gt org.gt gob.gt ' +
    'com.do org.do gob.do com.cu org.cu gov.cu com.jm org.jm gov.jm ' +
    'com.tt org.tt gov.tt com.bs org.bs gov.bs com.bz org.bz gov.bz ' +
    'com.fj org.fj gov.fj com.pg org.pg gov.pg com.sb org.sb gov.sb ' +
    'com.vu org.vu gov.vu com.to org.to gov.to com.ws org.ws gov.ws ' +
    'com.ki org.ki gov.ki com.mv org.mv gov.mv com.mu org.mu gov.mu ' +
    'com.mt org.mt gov.mt com.cy org.cy gov.cy ac.cy'
  ).split(' '));
  const _pslPrivate = new Set((
    'github.io gitlab.io bitbucket.io sourceforge.io readthedocs.io gitbook.io ' +
    'netlify.app vercel.app pages.dev workers.dev web.app firebaseapp.com appspot.com ' +
    'herokuapp.com blogspot.com wordpress.com substack.com tumblr.com squarespace.com ' +
    'wixsite.com weebly.com s3.amazonaws.com cloudfront.net azurewebsites.net cloudapp.net ' +
    'glitch.me replit.dev repl.co deno.dev fly.dev railway.app onrender.com surge.sh ' +
    'notion.site framer.website webflow.io ghost.io codeberg.page neocities.org itch.io ' +
    'ngrok.io ngrok-free.app trycloudflare.com'
  ).split(' '));
  function _pslHost(domain) {
    let h = String(domain || '').trim().toLowerCase();
    h = h.replace(/^[a-z][a-z0-9+.-]*:\/\//, '');
    h = h.split('/')[0].split('?')[0].split('#')[0];
    h = h.substring(h.lastIndexOf('@') + 1);
    if (h.startsWith('[')) return '';
    h = h.split(':')[0].replace(new RegExp('[.]+' + _D), '');
    if (!h || h === 'localhost' || new RegExp('^[0-9.]+' + _D).test(h)) return '';
    const parts = h.split('.');
    if (parts.some(part => !part || /\s|_/.test(part))) return '';
    return h;
  }
  const _pslTlds = new Set((
    'com net org edu gov mil int io co ai app dev me tv cc info biz name pro ' +
    'mobi asia tel travel xyz site online top club shop store blog news tech ' +
    'art audio auto bank bar beer bid bike blue boo box builders business ' +
    'buzz cafe camera camp capital cards care careers casa cash casino ' +
    'catering center chat cheap city claims cleaning clinic clothing cloud ' +
    'codes coffee college community company computer condos construction ' +
    'consulting contact contractors cooking cool country coupons courses ' +
    'credit cricket cruises dad dance date dating day deals degree delivery ' +
    'democrat dental dentist design dev diamonds digital direct directory ' +
    'discount diy docs dog domains download earth education email energy ' +
    'engineer engineering enterprises equipment estate events exchange ' +
    'expert exposed express fail faith family fans farm fashion feedback ' +
    'finance financial fish fishing fit fitness flights florist flowers ' +
    'football forsale forum foundation fun fund furniture futbol fyi gallery ' +
    'games garden gay gifts gives glass global gmbh gold golf graphics ' +
    'gratis green gripe group guide guitars guru hair haus health healthcare ' +
    'help hiphop hockey holdings holiday homes horse hospital host hosting ' +
    'house how icu immo immobilien industries ink institute insure ' +
    'international investments jewelry jobs kim kitchen land lawyer lease ' +
    'legal lgbt life lighting limited limo live living llc loan loans lol ' +
    'love ltd luxe luxury maison management market marketing markets mba ' +
    'media meet meme men menu mobi moda moe moi mom money monster mortgage ' +
    'motorcycles movie nagoya name navy network news nexus nfl ngo nhk ninja ' +
    'now observer okinawa one ong onl online organic page paris partners ' +
    'parts party pet pharmacy photo photography photos physio pics pictures ' +
    'pink pizza place plumbing plus poker porn post press pro productions ' +
    'promo properties property protection pub qpon quebec racing radio ' +
    'realty recipes red rehab reisen rentals repair report republican ' +
    'restaurant review reviews rip rocks rodeo rugby run sale salon sarl ' +
    'school schule science security select services sex sexy shoes shopping ' +
    'show singles site ski soccer social software solar solutions soy space ' +
    'storage store stream studio study style sucks supplies supply support ' +
    'surf surgery systems tattoo tax taxi team tech technology tel tennis ' +
    'theater theatre tickets tienda tips tires today tokyo tools top tours ' +
    'town toys trade training travel tube university uno vacations vegas ' +
    'ventures versicherung vet video villas vin vip vision vodka vote voting ' +
    'voyage watch web webcam website wedding wiki win wine work works world ' +
    'wtf xyz yoga zone'
  ).split(' '));
  function _pslKnownSuffix(host) {
    const parts = host.split('.');
    for (let n = Math.min(3, parts.length); n >= 2; n--) {
      const cand = parts.slice(parts.length - n).join('.');
      if (_pslPrivate.has(cand) || _pslIcann.has(cand)) return cand;
    }
    const tld = parts[parts.length - 1];
    // Two-letter last labels are ccTLDs; common gTLDs are listed above.
    if (tld.length === 2 || _pslTlds.has(tld)) return tld;
    return null;
  }
  function _pslCb(value, cb) {
    if (typeof cb === 'function') { try { cb(value); } catch(_) {} }
    return value;
  }
  const _publicSuffix = {
    getDomain(domain, options, cb) {
      if (typeof options === 'function') { cb = options; options = null; }
      const opts = options || {};
      const raw = String(domain || '').trim().toLowerCase()
        .replace(/^[a-z][a-z0-9+.-]*:\/\//, '').split('/')[0].split(':')[0];
      if (new RegExp('^[0-9]+(\\.[0-9]+){3}' + _D).test(raw)) {
        return _pslCb(opts.allowIPAddress ? raw : null, cb);
      }
      const host = _pslHost(domain);
      if (!host) return _pslCb(null, cb);
      let suffix = _pslKnownSuffix(host);
      if (!suffix) {
        if (!opts.allowUnknownSuffix) return _pslCb(null, cb);
        suffix = host.split('.').pop();
      }
      if (host === suffix) {
        return _pslCb(opts.allowPlainSuffix ? host : null, cb);
      }
      const rest = host.substring(0, host.length - suffix.length - 1);
      const label = rest.split('.').pop();
      return _pslCb(label ? label + '.' + suffix : null, cb);
    },
    getKnownSuffix(domain, options, cb) {
      if (typeof options === 'function') { cb = options; options = null; }
      const host = _pslHost(domain);
      return _pslCb(host ? _pslKnownSuffix(host) : null, cb);
    },
    isKnownSuffix(domain, options, cb) {
      if (typeof options === 'function') { cb = options; options = null; }
      const host = _pslHost(domain);
      return _pslCb(!!host && host === _pslKnownSuffix(host), cb);
    },
    // Pre-standard names, kept as synchronous aliases.
    getPublicSuffix(domain, options, cb) {
      return _publicSuffix.getKnownSuffix(domain, options, cb);
    },
    isPublicSuffix(domain, options, cb) {
      return _publicSuffix.isKnownSuffix(domain, options, cb);
    }
  };

  const _webRequest = {
    MAX_HANDLER_BEHAVIOR_CHANGED_CALLS_PER_10_MINUTES: 20,
    // Chrome + Firefox ResourceType values (Firefox adds imageset,
    // object_subrequest, beacon, web_manifest, xslt, dtd, speculative).
    ResourceType: {
      MAIN_FRAME: 'main_frame', SUB_FRAME: 'sub_frame', STYLESHEET: 'stylesheet',
      SCRIPT: 'script', IMAGE: 'image', IMAGESET: 'imageset', FONT: 'font',
      OBJECT: 'object', OBJECT_SUBREQUEST: 'object_subrequest',
      XMLHTTPREQUEST: 'xmlhttprequest', PING: 'ping', BEACON: 'beacon',
      CSP_REPORT: 'csp_report', MEDIA: 'media', WEBSOCKET: 'websocket',
      WEB_MANIFEST: 'web_manifest', XSLT: 'xslt', DTD: 'dtd',
      SPECULATIVE: 'speculative', OTHER: 'other'
    },
    filterResponseData(requestId) { return _filterResponseData(requestId); },
    handlerBehaviorChanged(cb) { return _withCb(Promise.resolve(), cb); },
    onBeforeRequest: _wrEvent('onBeforeRequest'),
    onBeforeSendHeaders: _wrEvent('onBeforeSendHeaders'),
    onSendHeaders: _wrEvent('onSendHeaders'),
    onHeadersReceived: _wrEvent('onHeadersReceived'),
    onAuthRequired: _wrEvent('onAuthRequired'),
    onResponseStarted: _wrEvent('onResponseStarted'),
    onBeforeRedirect: _wrEvent('onBeforeRedirect'),
    onCompleted: _wrEvent('onCompleted'),
    onErrorOccurred: _wrEvent('onErrorOccurred'),
    onActionIgnored: _makeEvent()
  };

  // Mirrors the host DNR compiler's safety rule so isRegexSupported never
  // promises a regex the host will drop (which used to reject whole batches).
  function _hasNestedQuantifier(pattern) {
    let inClass = false, escaped = false, curHasQuant = false;
    const stack = [];
    for (let i = 0; i < pattern.length; i++) {
      const ch = pattern[i];
      if (escaped) { escaped = false; continue; }
      if (ch === '\\') { escaped = true; continue; }
      if (inClass) { if (ch === ']') inClass = false; continue; }
      if (ch === '[') inClass = true;
      else if (ch === '(') { stack.push(curHasQuant); curHasQuant = false; }
      else if (ch === ')') {
        const inner = curHasQuant;
        curHasQuant = stack.length ? stack.pop() : false;
        const next = pattern[i + 1];
        if (inner && (next === '*' || next === '+' || next === '{')) return true;
        if (inner) curHasQuant = true;
      }
      else if (ch === '*' || ch === '+' || ch === '{') curHasQuant = true;
    }
    return false;
  }
  const _dnr = {
    MAX_NUMBER_OF_STATIC_RULESETS: 100,
    MAX_NUMBER_OF_ENABLED_STATIC_RULESETS: 50,
    MAX_NUMBER_OF_DYNAMIC_RULES: 30000,
    MAX_NUMBER_OF_SESSION_RULES: 5000,
    MAX_NUMBER_OF_REGEX_RULES: 1000,
    GUARANTEED_MINIMUM_STATIC_RULES: 30000,
    DYNAMIC_RULESET_ID: '_dynamic',
    SESSION_RULESET_ID: '_session',
    RuleActionType: { BLOCK: 'block', REDIRECT: 'redirect', ALLOW: 'allow', UPGRADE_SCHEME: 'upgradeScheme', MODIFY_HEADERS: 'modifyHeaders', ALLOW_ALL_REQUESTS: 'allowAllRequests' },
    ResourceType: { MAIN_FRAME: 'main_frame', SUB_FRAME: 'sub_frame', STYLESHEET: 'stylesheet', SCRIPT: 'script', IMAGE: 'image', FONT: 'font', OBJECT: 'object', XMLHTTPREQUEST: 'xmlhttprequest', PING: 'ping', CSP_REPORT: 'csp_report', MEDIA: 'media', WEBSOCKET: 'websocket', OTHER: 'other' },
    DomainType: { FIRST_PARTY: 'firstParty', THIRD_PARTY: 'thirdParty' },
    // Chrome 145 feature-detection enum; only keys the host engine actually
    // honours (responseHeaders conditions are ignored, so they stay absent).
    RuleConditionKeys: { URL_FILTER: 'urlFilter', REGEX_FILTER: 'regexFilter', IS_URL_FILTER_CASE_SENSITIVE: 'isUrlFilterCaseSensitive', INITIATOR_DOMAINS: 'initiatorDomains', EXCLUDED_INITIATOR_DOMAINS: 'excludedInitiatorDomains', REQUEST_DOMAINS: 'requestDomains', EXCLUDED_REQUEST_DOMAINS: 'excludedRequestDomains', TOP_DOMAINS: 'topDomains', EXCLUDED_TOP_DOMAINS: 'excludedTopDomains', DOMAINS: 'domains', EXCLUDED_DOMAINS: 'excludedDomains', RESOURCE_TYPES: 'resourceTypes', EXCLUDED_RESOURCE_TYPES: 'excludedResourceTypes', REQUEST_METHODS: 'requestMethods', EXCLUDED_REQUEST_METHODS: 'excludedRequestMethods', DOMAIN_TYPE: 'domainType', TAB_IDS: 'tabIds', EXCLUDED_TAB_IDS: 'excludedTabIds' },
    getEnabledRulesets(cb) { return _withCb(_rpc('wx.dnr.getEnabledRulesets', {}), cb); },
    updateEnabledRulesets(opts, cb) {
      return _withCb(_rpc('wx.dnr.updateEnabledRulesets', opts || {}).then(() => undefined), cb);
    },
    getDynamicRules(filter, cb) {
      if (typeof filter === 'function') { cb = filter; filter = null; }
      return _withCb(_rpc('wx.dnr.getDynamicRules', {}), cb);
    },
    updateDynamicRules(opts, cb) {
      return _withCb(_rpc('wx.dnr.updateDynamicRules', opts || {}).then(() => undefined), cb);
    },
    getSessionRules(filter, cb) {
      if (typeof filter === 'function') { cb = filter; filter = null; }
      return _withCb(_rpc('wx.dnr.getSessionRules', {}), cb);
    },
    updateSessionRules(opts, cb) {
      return _withCb(_rpc('wx.dnr.updateSessionRules', opts || {}).then(() => undefined), cb);
    },
    getAvailableStaticRuleCount(cb) {
      return _withCb(_rpc('wx.dnr.getAvailableStaticRuleCount', {}), cb);
    },
    updateStaticRules(opts, cb) {
      return _withCb(_rpc('wx.dnr.updateStaticRules', opts || {}).then(() => undefined), cb);
    },
    getDisabledRuleIds(opts, cb) {
      if (typeof opts === 'function') { cb = opts; opts = {}; }
      return _withCb(_rpc('wx.dnr.getDisabledRuleIds', opts || {}), cb);
    },
    getMatchedRules(filter, cb) {
      if (typeof filter === 'function') { cb = filter; filter = null; }
      return _withCb(_rpc('wx.dnr.getMatchedRules', filter || {}), cb);
    },
    isRegexSupported(opts, cb) {
      const rx = opts && opts.regex;
      let ok = typeof rx === 'string' && rx.length <= 512;
      let reason = ok ? undefined : 'syntaxError';
      if (ok && _hasNestedQuantifier(rx)) { ok = false; reason = 'syntaxError'; }
      if (ok) { try { new RegExp(rx); } catch (_) { ok = false; reason = 'syntaxError'; } }
      const out = { isSupported: ok };
      if (!ok) out.reason = reason;
      return _withCb(Promise.resolve(out), cb);
    },
    setExtensionActionOptions(opts, cb) {
      return _withCb(_rpc('wx.dnr.setExtensionActionOptions', opts || {})
        .then(() => undefined), cb);
    },
    testMatchOutcome(request, options, cb) {
      if (typeof options === 'function') cb = options;
      return _withCb(_rpc('wx.dnr.testMatchOutcome', { request: request || {} }), cb);
    },
    onRuleMatchedDebug: _makeEvent()
  };

  function _scriptingInjection(inj) {
    const out = Object.assign({}, inj || {});
    if (typeof out.func === 'function') out.func = out.func.toString();
    return out;
  }
  const _scripting = {
    ExecutionWorld: { ISOLATED: 'ISOLATED', MAIN: 'MAIN' },
    CSSOrigin: { AUTHOR: 'AUTHOR', USER: 'USER' },
    executeScript(inj, cb) {
      return _withCb(_rpc('wx.scripting.executeScript', { injection: _scriptingInjection(inj) }), cb);
    },
    insertCSS(inj, cb) {
      const injection = Object.assign({}, inj || {});
      if (!injection.origin) injection.origin = 'AUTHOR';
      return _withCb(_rpc('wx.scripting.insertCSS', { injection }).then(() => undefined), cb);
    },
    removeCSS(inj, cb) {
      const injection = Object.assign({}, inj || {});
      if (!injection.origin) injection.origin = 'AUTHOR';
      return _withCb(_rpc('wx.scripting.removeCSS', { injection }).then(() => undefined), cb);
    },
    registerContentScripts(scripts, cb) {
      return _withCb(_rpc('wx.scripting.register', { scripts: scripts || [] }).then(() => undefined), cb);
    },
    getRegisteredContentScripts(filter, cb) {
      if (typeof filter === 'function') { cb = filter; filter = null; }
      return _withCb(_rpc('wx.scripting.getRegistered', filter || {}), cb);
    },
    unregisterContentScripts(filter, cb) {
      if (typeof filter === 'function') { cb = filter; filter = null; }
      return _withCb(_rpc('wx.scripting.unregister', filter || {}).then(() => undefined), cb);
    },
    updateContentScripts(scripts, cb) {
      return _withCb(_rpc('wx.scripting.update', { scripts: scripts || [] }).then(() => undefined), cb);
    }
  };

  // Runs a wx.scripting.exec push in this (isolated) world and replies via wx.scripting.result.
  function _runScriptingExec(m) {
    const execId = m.execId;
    const finish = (ok, result, error) => {
      let safe = result;
      try { safe = result === undefined ? null : JSON.parse(JSON.stringify(result)); }
      catch (_) { safe = String(result); }
      _rpc('wx.scripting.result', { execId, ok, result: safe, error: error || null }).catch(() => {});
    };
    try {
      let result;
      if (Array.isArray(m.files)) {
        for (const f of m.files) {
          if (f && typeof f.code === 'string') result = (0, eval)(f.code);
        }
      }
      if (typeof m.func === 'string' && m.func) {
        const fn = (0, eval)('(' + m.func + ')');
        result = fn.apply(null, Array.isArray(m.args) ? m.args : []);
      } else if (typeof m.code === 'string' && m.code) {
        result = (0, eval)(m.code);
      }
      if (result && typeof result.then === 'function') {
        result.then(
          val => finish(true, val, null),
          err => finish(false, null, String(err && err.message || err || 'Error')));
      } else {
        finish(true, result, null);
      }
    } catch (e) {
      finish(false, null, String(e && e.message || e || 'Error'));
    }
  }

  // action/browserAction/pageAction are one underlying button here; one
  // shared buffered event keeps a wake-click from replaying stale later.
  const _actionClicked = _makeEvent(true);
  const _actionUserSettingsChanged = _makeEvent();
  function _makeAction() {
    const set = (kind, details, cb) =>
      _withCb(_rpc('wx.action.set', { kind, details: details || {} }).then(() => undefined), cb);
    const get = (kind, details, cb, fallback) => {
      if (typeof details === 'function') { cb = details; details = {}; }
      const p = _rpc('wx.action.get', { kind, details: details || {} })
        .then(v => (v === undefined || v === null) && fallback !== undefined ? fallback : v)
        .catch(err => { if (fallback !== undefined) return fallback; throw err; });
      return _withCb(p, cb);
    };
    const manifestAction = _MANIFEST.action || _MANIFEST.browser_action || _MANIFEST.page_action || {};
    return {
      setBadgeText(details, cb) { return set('badgeText', details, cb); },
      getBadgeText(details, cb) { return get('badgeText', details, cb, ''); },
      setBadgeBackgroundColor(details, cb) { return set('badgeColor', details, cb); },
      getBadgeBackgroundColor(details, cb) { return get('badgeColor', details, cb, [0, 0, 0, 0]); },
      setBadgeTextColor(details, cb) { return _withCb(Promise.resolve(), cb); },
      getBadgeTextColor(details, cb) {
        if (typeof details === 'function') cb = details;
        return _withCb(Promise.resolve([255, 255, 255, 255]), cb);
      },
      setTitle(details, cb) { return set('title', details, cb); },
      getTitle(details, cb) { return get('title', details, cb, manifestAction.default_title || ''); },
      setIcon(details, cb) {
        const d = Object.assign({}, details || {});
        delete d.imageData; // not JSON-serializable; path-based icons go to the host
        return set('icon', d, cb);
      },
      setPopup(details, cb) { return set('popup', details, cb); },
      getPopup(details, cb) {
        if (typeof details === 'function') { cb = details; details = {}; }
        const pop = manifestAction.default_popup || '';
        const p = _rpc('wx.action.get', { kind: 'popup', details: details || {} })
          .then(v => {
            const path = (v === undefined || v === null) ? pop : String(v);
            // Chrome returns the full extension URL, not the relative path.
            return path ? (/^[a-z][a-z0-9+.-]*:/i.test(path) ? path : _getURL(path)) : '';
          })
          .catch(() => pop ? _getURL(pop) : '');
        return _withCb(p, cb);
      },
      getUserSettings(cb) {
        return _withCb(_rpc('wx.action.getUserSettings', {}), cb);
      },
      onUserSettingsChanged: _actionUserSettingsChanged,
      enable(tabId, cb) {
        if (typeof tabId === 'function') { cb = tabId; tabId = null; }
        return set('enabled', { tabId: tabId === undefined ? null : tabId, enabled: true }, cb);
      },
      disable(tabId, cb) {
        if (typeof tabId === 'function') { cb = tabId; tabId = null; }
        return set('enabled', { tabId: tabId === undefined ? null : tabId, enabled: false }, cb);
      },
      isEnabled(tabId, cb) {
        if (typeof tabId === 'function') { cb = tabId; tabId = null; }
        return get('enabled', { tabId: tabId === undefined ? null : tabId }, cb, true);
      },
      show(tabId, cb) { return this.enable(tabId, cb); },
      hide(tabId, cb) { return this.disable(tabId, cb); },
      isShown(details, cb) {
        const tabId = details && typeof details === 'object' ? details.tabId : details;
        return this.isEnabled(tabId, cb);
      },
      openPopup(options, cb) {
        if (typeof options === 'function') { cb = options; options = {}; }
        return _withCb(
          _rpc('wx.action.openPopup', { options: options || {} }).then(() => undefined), cb);
      },
      onClicked: _actionClicked
    };
  }
  const _action = _makeAction();
  const _browserAction = _makeAction();
  const _pageAction = _makeAction();

  const _downloads = {
    download(options, cb) {
      return _withCb(_rpc('wx.downloads.download', { options: options || {} }), cb);
    },
    search(query, cb) {
      if (typeof query === 'function') { cb = query; query = {}; }
      return _withCb(_rpc('wx.downloads.search', { query: query || {} }), cb);
    },
    pause(downloadId, cb) {
      return _withCb(_rpc('wx.downloads.pause', { id: downloadId }).then(() => undefined), cb);
    },
    resume(downloadId, cb) {
      return _withCb(_rpc('wx.downloads.resume', { id: downloadId }).then(() => undefined), cb);
    },
    cancel(downloadId, cb) {
      return _withCb(_rpc('wx.downloads.cancel', { id: downloadId }).then(() => undefined), cb);
    },
    erase(query, cb) {
      if (typeof query === 'function') { cb = query; query = {}; }
      return _withCb(_rpc('wx.downloads.erase', { query: query || {} }), cb);
    },
    removeFile(downloadId, cb) {
      return _withCb(_rpc('wx.downloads.erase', { query: { id: downloadId } }).then(() => undefined), cb);
    },
    acceptDanger(downloadId, cb) { return _withCb(Promise.resolve(), cb); },
    open(downloadId, cb) { return _withCb(Promise.resolve(), cb); },
    show(downloadId, cb) { return _withCb(Promise.resolve(), cb); },
    showDefaultFolder(cb) { return _withCb(Promise.resolve(), cb); },
    getFileIcon(downloadId, options, cb) {
      if (typeof options === 'function') cb = options;
      return _withCb(Promise.resolve(''), cb);
    },
    setShelfEnabled(enabled, cb) { return _withCb(Promise.resolve(), cb); },
    setUiOptions(options, cb) { return _withCb(Promise.resolve(), cb); },
    onCreated: _makeEvent(),
    onChanged: _makeEvent(),
    onDeterminingFilename: _makeEvent(),
    onErased: _makeEvent()
  };

  const _notifications = {
    create(idOrOptions, optionsOrCb, maybeCb) {
      let id = null, options = {}, cb;
      if (typeof idOrOptions === 'string') {
        id = idOrOptions; options = optionsOrCb || {}; cb = maybeCb;
      } else {
        options = idOrOptions || {};
        cb = typeof optionsOrCb === 'function' ? optionsOrCb : maybeCb;
      }
      return _withCb(_rpc('wx.notifications.create', { id, options }), cb);
    },
    update(id, options, cb) {
      return _withCb(
        _rpc('wx.notifications.create', { id, options: options || {} }).then(() => true), cb);
    },
    clear(id, cb) { return _withCb(_rpc('wx.notifications.clear', { id }), cb); },
    getAll(cb) { return _withCb(_rpc('wx.notifications.getAll', {}), cb); },
    getPermissionLevel(cb) { return _withCb(Promise.resolve('granted'), cb); },
    onClicked: _makeEvent(),
    onClosed: _makeEvent(),
    onButtonClicked: _makeEvent(),
    onPermissionLevelChanged: _makeEvent(),
    onShowSettings: _makeEvent()
  };

  const _management = {
    getAll(cb) { return _withCb(_rpc('wx.management.getAll', {}), cb); },
    getSelf(cb) { return _withCb(_rpc('wx.management.getSelf', {}), cb); },
    get(id, cb) {
      const p = _rpc('wx.management.getAll', {}).then(list => {
        const found = (list || []).find(e => e.id === id);
        if (!found) throw new Error('No extension with id: ' + id);
        return found;
      });
      return _withCb(p, cb);
    },
    setEnabled(id, enabled, cb) {
      return _withCb(
        _rpc('wx.management.setEnabled', { id, enabled: !!enabled }).then(() => undefined), cb);
    },
    uninstall(id, options, cb) {
      if (typeof options === 'function') cb = options;
      return _withCb(_rpc('wx.management.uninstall', { id }).then(() => undefined), cb);
    },
    uninstallSelf(options, cb) {
      if (typeof options === 'function') cb = options;
      return _withCb(_rpc('wx.management.uninstallSelf', {}).then(() => undefined), cb);
    },
    getPermissionWarningsById(id, cb) { return _withCb(Promise.resolve([]), cb); },
    getPermissionWarningsByManifest(manifestStr, cb) { return _withCb(Promise.resolve([]), cb); },
    launchApp(id, cb) { return _withCb(_notSup('management.launchApp'), cb); },
    createAppShortcut(id, cb) { return _withCb(_notSup('management.createAppShortcut'), cb); },
    setLaunchType(id, launchType, cb) { return _withCb(_notSup('management.setLaunchType'), cb); },
    generateAppForLink(url, title, cb) { return _withCb(_notSup('management.generateAppForLink'), cb); },
    onInstalled: _makeEvent(),
    onUninstalled: _makeEvent(),
    onEnabled: _makeEvent(),
    onDisabled: _makeEvent()
  };

  const _identity = {
    getRedirectURL(path) {
      return 'https://' + _ID + '.chromiumapp.org/' + String(path || '').replace(/^\/+/, '');
    },
    launchWebAuthFlow(details, cb) {
      return _withCb(_notSup('identity.launchWebAuthFlow'), cb);
    },
    getAuthToken(details, cb) {
      if (typeof details === 'function') cb = details;
      return _withCb(_notSup('identity.getAuthToken'), cb);
    },
    getProfileUserInfo(details, cb) {
      if (typeof details === 'function') cb = details;
      return _withCb(_notSup('identity.getProfileUserInfo'), cb);
    },
    getAccounts(cb) { return _withCb(_notSup('identity.getAccounts'), cb); },
    removeCachedAuthToken(details, cb) { return _withCb(Promise.resolve(), cb); },
    clearAllCachedAuthTokens(cb) { return _withCb(Promise.resolve(), cb); },
    onSignInChanged: _makeEvent()
  };

  const _topSites = {
    get(cb) { return _withCb(_rpc('wx.topSites.get', {}), cb); }
  };

  const _bookmarks = {
    getTree(cb) { return _withCb(_rpc('wx.bookmarks.getTree', {}), cb); },
    getChildren(id, cb) { return _withCb(_rpc('wx.bookmarks.getChildren', { id }), cb); },
    getSubTree(id, cb) { return _withCb(_rpc('wx.bookmarks.getSubTree', { id }), cb); },
    get(idOrIds, cb) {
      const ids = Array.isArray(idOrIds) ? idOrIds : [idOrIds];
      return _withCb(_rpc('wx.bookmarks.get', { ids }), cb);
    },
    getRecent(numberOfItems, cb) {
      return _withCb(_rpc('wx.bookmarks.search', { query: '' })
        .then(list => (list || []).slice(0, numberOfItems || 10)), cb);
    },
    search(query, cb) {
      if (typeof query === 'function') { cb = query; query = ''; }
      return _withCb(_rpc('wx.bookmarks.search', { query: query || '' }), cb);
    },
    create(bookmark, cb) {
      return _withCb(_rpc('wx.bookmarks.create', { bookmark: bookmark || {} }), cb);
    },
    remove(id, cb) {
      return _withCb(_rpc('wx.bookmarks.remove', { id }).then(() => undefined), cb);
    },
    removeTree(id, cb) {
      return _withCb(_rpc('wx.bookmarks.remove', { id }).then(() => undefined), cb);
    },
    update(id, changes, cb) {
      return _withCb(_rpc('wx.bookmarks.update', { id, changes: changes || {} }), cb);
    },
    move(id, destination, cb) {
      return _withCb(_rpc('wx.bookmarks.move', { id, destination: destination || {} }), cb);
    },
    onCreated: _makeEvent(),
    onRemoved: _makeEvent(),
    onChanged: _makeEvent(),
    onMoved: _makeEvent(),
    onChildrenReordered: _makeEvent(),
    onImportBegan: _makeEvent(),
    onImportEnded: _makeEvent()
  };

  const _history = {
    search(query, cb) {
      if (typeof query === 'function') { cb = query; query = {}; }
      return _withCb(_rpc('wx.history.search', { query: query || {} }), cb);
    },
    getVisits(details, cb) {
      return _withCb(_rpc('wx.history.getVisits', { url: (details && details.url) || '' }), cb);
    },
    addUrl(details, cb) {
      const d = details || {};
      return _withCb(
        _rpc('wx.history.addUrl', { url: d.url || '', details: d }).then(() => undefined), cb);
    },
    deleteUrl(details, cb) {
      return _withCb(
        _rpc('wx.history.deleteUrl', { url: (details && details.url) || '' })
          .then(() => undefined), cb);
    },
    deleteRange(range, cb) {
      const r = range || {};
      return _withCb(_rpc('wx.history.deleteRange', {
        startTime: r.startTime, endTime: r.endTime, range: r
      }).then(() => undefined), cb);
    },
    deleteAll(cb) {
      return _withCb(_rpc('wx.history.deleteAll', {}).then(() => undefined), cb);
    },
    onVisited: _makeEvent(),
    onVisitRemoved: _makeEvent()
  };

  const _sessions = {
    getRecentlyClosed(filter, cb) {
      if (typeof filter === 'function') { cb = filter; filter = {}; }
      return _withCb(_rpc('wx.sessions.getRecentlyClosed', { filter: filter || {} }), cb);
    },
    restore(sessionId, cb) {
      if (typeof sessionId === 'function') { cb = sessionId; sessionId = null; }
      return _withCb(_rpc('wx.sessions.restore', { sessionId: sessionId || null }), cb);
    },
    getDevices(filter, cb) {
      if (typeof filter === 'function') cb = filter;
      return _withCb(Promise.resolve([]), cb);
    },
    onChanged: _makeEvent()
  };

  const _power = {
    requestKeepAwake(level) {},
    releaseKeepAwake() {},
    reportActivity(cb) { return _withCb(Promise.resolve(), cb); }
  };

  let _idleInterval = 60;
  const _idle = {
    queryState(detectionIntervalInSeconds, cb) {
      if (typeof detectionIntervalInSeconds === 'function') cb = detectionIntervalInSeconds;
      return _withCb(Promise.resolve('active'), cb);
    },
    setDetectionInterval(intervalInSeconds) {
      if (Number(intervalInSeconds) > 0) _idleInterval = Number(intervalInSeconds);
    },
    getAutoLockDelay(cb) { return _withCb(Promise.resolve(0), cb); },
    onStateChanged: _makeEvent()
  };

  const _search = {
    query(queryInfo, cb) {
      const q = queryInfo || {};
      return _withCb(_rpc('wx.search.query', {
        text: q.text || '',
        disposition: q.disposition || 'CURRENT_TAB',
        tabId: (q.tabId === undefined ? null : q.tabId)
      }).then(() => undefined), cb);
    },
    get(cb) { return _withCb(Promise.resolve([]), cb); }
  };

  let _ttsOnEvent = null;
  const _tts = {
    speak(utterance, options, cb) {
      if (typeof options === 'function') { cb = options; options = {}; }
      const opts = Object.assign({}, options || {});
      _ttsOnEvent = typeof opts.onEvent === 'function' ? opts.onEvent : null;
      delete opts.onEvent;
      return _withCb(
        _rpc('wx.tts.speak', { utterance: String(utterance || ''), options: opts })
          .then(() => undefined), cb);
    },
    stop() { _rpc('wx.tts.stop', {}).catch(() => {}); },
    pause() {},
    resume() {},
    isSpeaking(cb) { return _withCb(Promise.resolve(false), cb); },
    getVoices(cb) { return _withCb(_rpc('wx.tts.getVoices', {}), cb); }
  };
  const _ttsEngine = {
    onSpeak: _makeEvent(),
    onStop: _makeEvent(),
    onPause: _makeEvent(),
    onResume: _makeEvent(),
    updateVoices(voices) {},
    sendTtsEvent(event) {}
  };

  const _sidePanel = {
    open(options, cb) {
      return _withCb(_rpc('wx.sidePanel.open', { options: options || {} }).then(() => undefined), cb);
    },
    close(options, cb) {
      if (typeof options === 'function') { cb = options; options = {}; }
      return _withCb(_rpc('wx.sidePanel.close', { options: options || {} }).then(() => undefined), cb);
    },
    setOptions(options, cb) {
      return _withCb(
        _rpc('wx.sidePanel.setOptions', { options: options || {} }).then(() => undefined), cb);
    },
    getOptions(options, cb) {
      if (typeof options === 'function') { cb = options; options = {}; }
      return _withCb(_rpc('wx.sidePanel.getOptions', { options: options || {} }), cb);
    },
    setPanelBehavior(behavior, cb) {
      return _withCb(
        _rpc('wx.sidePanel.setPanelBehavior', { behavior: behavior || {} })
          .then(() => undefined), cb);
    },
    getPanelBehavior(cb) {
      return _withCb(_rpc('wx.sidePanel.getPanelBehavior', {})
        .catch(() => ({ openPanelOnActionClick: false })), cb);
    },
    onOpened: _makeEvent(),
    onClosed: _makeEvent()
  };

  const _offscreen = {
    Reason: {
      TESTING: 'TESTING', AUDIO_PLAYBACK: 'AUDIO_PLAYBACK', IFRAME_SCRIPTING: 'IFRAME_SCRIPTING',
      DOM_SCRAPING: 'DOM_SCRAPING', BLOBS: 'BLOBS', DOM_PARSER: 'DOM_PARSER',
      USER_MEDIA: 'USER_MEDIA', DISPLAY_MEDIA: 'DISPLAY_MEDIA', WEB_RTC: 'WEB_RTC',
      CLIPBOARD: 'CLIPBOARD', LOCAL_STORAGE: 'LOCAL_STORAGE', WORKERS: 'WORKERS',
      BATTERY_STATUS: 'BATTERY_STATUS', MATCH_MEDIA: 'MATCH_MEDIA', GEOLOCATION: 'GEOLOCATION'
    },
    createDocument(options, cb) {
      return _withCb(_rpc('wx.offscreen.create', { options: options || {} }).then(() => undefined), cb);
    },
    hasDocument(cb) { return _withCb(_rpc('wx.offscreen.has', {}), cb); },
    closeDocument(cb) {
      return _withCb(_rpc('wx.offscreen.close', {}).then(() => undefined), cb);
    }
  };

  const _userScripts = {
    ExecutionWorld: { USER_SCRIPT: 'USER_SCRIPT', MAIN: 'MAIN' },
    register(scripts, cb) {
      return _withCb(_rpc('wx.userScripts.register', { scripts: scripts || [] }), cb);
    },
    getScripts(filter, cb) {
      if (typeof filter === 'function') { cb = filter; filter = {}; }
      return _withCb(_rpc('wx.userScripts.get', { filter: filter || {} }), cb);
    },
    unregister(filter, cb) {
      if (typeof filter === 'function') { cb = filter; filter = {}; }
      return _withCb(
        _rpc('wx.userScripts.unregister', { filter: filter || {} }).then(() => undefined), cb);
    },
    update(scripts, cb) {
      return _withCb(
        _rpc('wx.userScripts.update', { scripts: scripts || [] }).then(() => undefined), cb);
    },
    configureWorld(properties, cb) {
      return _withCb(
        _rpc('wx.userScripts.configureWorld', { properties: properties || {} })
          .then(() => undefined), cb);
    },
    getWorldConfigurations(cb) { return _withCb(Promise.resolve([]), cb); },
    resetWorldConfiguration(worldId, cb) {
      if (typeof worldId === 'function') cb = worldId;
      return _withCb(Promise.resolve(), cb);
    }
  };

  const _extension = {
    inIncognitoContext: false,
    getURL: _getURL,
    getViews(fetchProperties) { return []; },
    getBackgroundPage() { return null; },
    getExtensionTabs(windowId) { return []; },
    isAllowedFileSchemeAccess(cb) { return _withCb(Promise.resolve(false), cb); },
    isAllowedIncognitoAccess(cb) { return _withCb(Promise.resolve(true), cb); },
    sendRequest(...args) {
      let request, cb;
      if (typeof args[0] === 'string') {
        if (args[0] !== _ID) {
          cb = args.find(a => typeof a === 'function');
          return _withCb(
            Promise.reject(new Error('Messaging other extensions is not supported on this browser')), cb);
        }
        request = args[1];
        cb = args.slice(2).find(a => typeof a === 'function');
      } else {
        request = args[0];
        cb = args.slice(1).find(a => typeof a === 'function');
      }
      return _withCb(_rpc('wx.runtime.sendMessage', { msg: request }), cb);
    },
    connect(...args) { return _runtime.connect(...args); },
    onRequest: _makeEvent(),
    onRequestExternal: _makeEvent()
  };
  Object.defineProperty(_extension, 'lastError', {
    get() { return _runtime.lastError; },
    enumerable: true
  });

  const _fontSettings = {
    getFontList(cb) {
      return _withCb(Promise.resolve([
        { fontId: 'sans-serif', displayName: 'Sans-serif' },
        { fontId: 'serif', displayName: 'Serif' },
        { fontId: 'monospace', displayName: 'Monospace' }
      ]), cb);
    },
    getFont(details, cb) {
      if (typeof details === 'function') cb = details;
      const generic = (details && details.genericFamily) || 'standard';
      const fontId = generic === 'fixed' ? 'monospace' : 'sans-serif';
      return _withCb(Promise.resolve({ fontId }), cb);
    },
    setFont(details, cb) { return _withCb(Promise.resolve(), cb); },
    clearFont(details, cb) {
      if (typeof details === 'function') cb = details;
      return _withCb(Promise.resolve(), cb);
    },
    getDefaultFontSize(cb) { return _withCb(Promise.resolve({ pixelSize: 16 }), cb); },
    setDefaultFontSize(details, cb) { return _withCb(Promise.resolve(), cb); },
    clearDefaultFontSize(cb) { return _withCb(Promise.resolve(), cb); },
    getMinimumFontSize(cb) { return _withCb(Promise.resolve({ pixelSize: 6 }), cb); },
    setMinimumFontSize(details, cb) { return _withCb(Promise.resolve(), cb); },
    clearMinimumFontSize(cb) { return _withCb(Promise.resolve(), cb); },
    getDefaultFixedFontSize(cb) { return _withCb(Promise.resolve({ pixelSize: 13 }), cb); },
    setDefaultFixedFontSize(details, cb) { return _withCb(Promise.resolve(), cb); },
    clearDefaultFixedFontSize(cb) { return _withCb(Promise.resolve(), cb); },
    onFontChanged: _makeEvent(),
    onDefaultFontSizeChanged: _makeEvent(),
    onMinimumFontSizeChanged: _makeEvent(),
    onDefaultFixedFontSizeChanged: _makeEvent()
  };

  // --- Impossible-on-this-browser namespaces: present for feature detection,
  //     methods reject/throw cleanly instead of crashing the extension. ---
  const _debugger = _stubNs('debugger',
    ['attach', 'detach', 'sendCommand', 'getTargets'], ['onEvent', 'onDetach']);
  const _nativeMessaging = {
    connectNative(name) {
      throw new Error('nativeMessaging.connectNative is not supported on this browser');
    },
    sendNativeMessage: _rejectMethod('nativeMessaging.sendNativeMessage')
  };
  const _tabCapture = _stubNs('tabCapture',
    ['capture', 'captureOffscreenTab', 'getCapturedTabs', 'getMediaStreamId'],
    ['onStatusChanged']);
  const _desktopCapture = {
    chooseDesktopMedia(sources, targetTab, cb) {
      const callback = typeof targetTab === 'function' ? targetTab : cb;
      _withCb(_notSup('desktopCapture.chooseDesktopMedia'), callback);
      return 0;
    },
    cancelChooseDesktopMedia(requestId) {}
  };
  const _proxy = {
    settings: _makeSetting('proxy.settings'),
    onProxyError: _makeEvent()
  };
  const _devtools = {
    inspectedWindow: {
      tabId: -1,
      eval: _rejectMethod('devtools.inspectedWindow.eval'),
      reload() {},
      getResources(cb) { return _withCb(Promise.resolve([]), cb); },
      onResourceAdded: _makeEvent(),
      onResourceContentCommitted: _makeEvent()
    },
    panels: {
      themeName: 'default',
      create: _rejectMethod('devtools.panels.create'),
      setOpenResourceHandler() {},
      openResource: _rejectMethod('devtools.panels.openResource'),
      elements: {
        createSidebarPane: _rejectMethod('devtools.panels.elements.createSidebarPane'),
        onSelectionChanged: _makeEvent()
      },
      sources: {
        createSidebarPane: _rejectMethod('devtools.panels.sources.createSidebarPane'),
        onSelectionChanged: _makeEvent()
      }
    },
    network: {
      getHAR: _rejectMethod('devtools.network.getHAR'),
      onRequestFinished: _makeEvent(),
      onNavigated: _makeEvent()
    },
    recorder: {
      createView: _rejectMethod('devtools.recorder.createView'),
      registerRecorderExtensionPlugin: _rejectMethod('devtools.recorder.registerRecorderExtensionPlugin')
    }
  };
  const _gcm = Object.assign(
    _stubNs('gcm', ['register', 'unregister', 'send'],
      ['onMessage', 'onMessagesDeleted', 'onSendError']),
    { MAX_MESSAGE_SIZE: 4096 });
  const _enterprise = {
    deviceAttributes: _stubNs('enterprise.deviceAttributes',
      ['getDirectoryDeviceId', 'getDeviceSerialNumber', 'getDeviceAssetId',
       'getDeviceAnnotatedLocation', 'getDeviceHostname']),
    platformKeys: _stubNs('enterprise.platformKeys',
      ['getTokens', 'getCertificates', 'importCertificate', 'removeCertificate',
       'challengeMachineKey', 'challengeUserKey']),
    networkingAttributes: _stubNs('enterprise.networkingAttributes', ['getNetworkDetails']),
    hardwarePlatform: _stubNs('enterprise.hardwarePlatform', ['getHardwarePlatformInfo']),
    login: _stubNs('enterprise.login', ['exitCurrentManagedGuestSession']),
    remoteDesktop: _stubNs('enterprise.remoteDesktop', ['startDesktopSession'])
  };
  const _vpnProvider = _stubNs('vpnProvider',
    ['createConfig', 'destroyConfig', 'setParameters', 'sendPacket',
     'notifyConnectionStateChanged'],
    ['onPacketReceived', 'onConfigCreated', 'onConfigRemoved',
     'onPlatformMessage', 'onUIEvent']);
  function _declContentCtor() {
    return function(options) { Object.assign(this, options || {}); };
  }
  const _declarativeContent = {
    PageStateMatcher: _declContentCtor(),
    ShowAction: _declContentCtor(),
    ShowPageAction: _declContentCtor(),
    SetIcon: _declContentCtor(),
    RequestContentScript: _declContentCtor(),
    onPageChanged: Object.assign(_makeEvent(), {
      addRules: _rejectMethod('declarativeContent.onPageChanged.addRules'),
      removeRules: _rejectMethod('declarativeContent.onPageChanged.removeRules'),
      getRules: _rejectMethod('declarativeContent.onPageChanged.getRules')
    })
  };
  const _contentSettings = {};
  for (const k of ['cookies', 'images', 'javascript', 'plugins', 'popups', 'notifications',
                   'fullscreen', 'mouselock', 'microphone', 'camera', 'unsandboxedPlugins',
                   'automaticDownloads']) {
    _contentSettings[k] = _makeSetting('contentSettings.' + k);
  }
  const _pageCapture = _stubNs('pageCapture', ['saveAsMHTML']);
  const _browsingData = {};
  for (const m of ['remove', 'removeAppcache', 'removeCache', 'removeCacheStorage',
                   'removeCookies', 'removeDownloads', 'removeFileSystems', 'removeFormData',
                   'removeHistory', 'removeIndexedDB', 'removeLocalStorage', 'removePasswords',
                   'removePluginData', 'removeServiceWorkers', 'removeWebSQL']) {
    _browsingData[m] = _resolveMethod(undefined);
  }
  _browsingData.settings = function(cb) {
    const flags = {
      appcache: false, cache: false, cacheStorage: false, cookies: false, downloads: false,
      fileSystems: false, formData: false, history: false, indexedDB: false,
      localStorage: false, passwords: false, pluginData: false, serviceWorkers: false,
      webSQL: false
    };
    return _withCb(Promise.resolve({
      options: { since: 0 },
      dataToRemove: Object.assign({}, flags),
      dataRemovalPermitted: Object.assign({}, flags)
    }), cb);
  };
  function _privacyGroup(group, keys) {
    const out = {};
    for (const k of keys) out[k] = _makeSetting('privacy.' + group + '.' + k);
    return out;
  }
  const _privacy = {
    network: _privacyGroup('network',
      ['networkPredictionEnabled', 'webRTCIPHandlingPolicy',
       'webRTCMultipleRoutesEnabled', 'webRTCNonProxiedUdpEnabled']),
    websites: _privacyGroup('websites',
      ['thirdPartyCookiesAllowed', 'hyperlinkAuditingEnabled', 'referrersEnabled',
       'protectedContentEnabled', 'doNotTrackEnabled', 'passwordSavingEnabled',
       'safeBrowsingEnabled', 'topicsEnabled', 'fledgeEnabled', 'adMeasurementEnabled',
       'relatedWebsiteSetsEnabled']),
    services: _privacyGroup('services',
      ['alternateErrorPagesEnabled', 'autofillEnabled', 'autofillAddressEnabled',
       'autofillCreditCardEnabled', 'safeBrowsingExtendedReportingEnabled',
       'searchSuggestEnabled', 'spellingServiceEnabled', 'translationServiceEnabled',
       'passwordManagerEnabled'])
  };
  const _omnibox = {
    setDefaultSuggestion(suggestion) {},
    onInputStarted: _makeEvent(),
    onInputChanged: _makeEvent(),
    onInputEntered: _makeEvent(),
    onInputCancelled: _makeEvent(),
    onDeleteSuggestion: _makeEvent()
  };
  const _clipboard = _stubNs('clipboard', ['setImageData']);
  const _system = {
    cpu: {
      getInfo(cb) {
        return _withCb(Promise.resolve({
          numOfProcessors: (typeof navigator !== 'undefined' && navigator.hardwareConcurrency) || 4,
          archName: 'arm64', modelName: '', features: [], processors: []
        }), cb);
      }
    },
    memory: {
      getInfo(cb) {
        return _withCb(Promise.resolve({ capacity: 0, availableCapacity: 0 }), cb);
      }
    },
    storage: {
      getInfo(cb) { return _withCb(Promise.resolve([]), cb); },
      getAvailableCapacity(id, cb) {
        return _withCb(Promise.resolve({ id, availableCapacity: 0 }), cb);
      },
      ejectDevice: _rejectMethod('system.storage.ejectDevice'),
      onAttached: _makeEvent(),
      onDetached: _makeEvent()
    },
    display: {
      getInfo(options, cb) {
        if (typeof options === 'function') cb = options;
        return _withCb(Promise.resolve([]), cb);
      },
      setDisplayProperties: _rejectMethod('system.display.setDisplayProperties'),
      setDisplayLayout: _rejectMethod('system.display.setDisplayLayout'),
      onDisplayChanged: _makeEvent()
    }
  };
  const _webAuthenticationProxy = _stubNs('webAuthenticationProxy',
    ['attach', 'detach', 'completeGetRequest', 'completeCreateRequest',
     'completeIsUvpaaRequest'],
    ['onCreateRequest', 'onGetRequest', 'onIsUvpaaRequest', 'onRequestCanceled']);
  const _serial = _stubNs('serial',
    ['getDevices', 'requestDevice'], ['onConnect', 'onDisconnect']);
  const _usb = _stubNs('usb',
    ['getDevices', 'requestDevice', 'getUserSelectedDevices'],
    ['onDeviceAdded', 'onDeviceRemoved']);
  const _hid = _stubNs('hid',
    ['getDevices', 'requestDevice'], ['onDeviceAdded', 'onDeviceRemoved']);
  const _bluetooth = _stubNs('bluetooth',
    ['getAdapterState', 'getDevice', 'getDevices', 'startDiscovery', 'stopDiscovery'],
    ['onAdapterStateChanged', 'onDeviceAdded', 'onDeviceChanged', 'onDeviceRemoved']);
  const _readingList = Object.assign(
    _stubNs('readingList', ['addEntry', 'removeEntry', 'updateEntry', 'query'],
      ['onEntryAdded', 'onEntryRemoved', 'onEntryUpdated']),
    { MAX_ENTRIES: 1000 });
  const _theme = {
    getCurrent(windowId, cb) {
      if (typeof windowId === 'function') cb = windowId;
      return _withCb(Promise.resolve({}), cb);
    },
    update: _rejectMethod('theme.update'),
    reset: _rejectMethod('theme.reset'),
    onUpdated: _makeEvent()
  };
  const _sidebarAction = {
    open(cb) { return _sidePanel.open({}, cb); },
    close(cb) { return _withCb(Promise.resolve(), cb); },
    toggle(cb) { return _sidePanel.open({}, cb); },
    isOpen(details, cb) {
      if (typeof details === 'function') cb = details;
      return _withCb(Promise.resolve(false), cb);
    },
    setPanel(details, cb) { return _withCb(Promise.resolve(), cb); },
    getPanel(details, cb) {
      if (typeof details === 'function') cb = details;
      return _withCb(Promise.resolve(''), cb);
    },
    setTitle(details, cb) { return _withCb(Promise.resolve(), cb); },
    getTitle(details, cb) {
      if (typeof details === 'function') cb = details;
      return _withCb(Promise.resolve(''), cb);
    },
    setIcon(details, cb) { return _withCb(Promise.resolve(), cb); }
  };
  const _browserSettings = {};
  for (const k of ['allowPopupsForUserEvents', 'cacheEnabled', 'closeTabsByDoubleClick',
                   'contextMenuShowEvent', 'ftpProtocolEnabled', 'homepageOverride',
                   'imageAnimationBehavior', 'newTabPageOverride', 'newTabPosition',
                   'openBookmarksInNewTabs', 'openSearchResultsInNewTabs',
                   'openUrlbarResultsInNewTabs', 'overrideContentColorScheme',
                   'overrideDocumentColors', 'useDocumentFonts', 'verticalTabs',
                   'webNotificationsDisabled', 'zoomFullPage', 'zoomSiteSpecific']) {
    _browserSettings[k] = _makeSetting('browserSettings.' + k);
  }
  const _dns = _stubNs('dns', ['resolve']);
  const _instanceID = _stubNs('instanceID',
    ['getID', 'getCreationTime', 'getToken', 'deleteToken', 'deleteID'],
    ['onTokenRefresh']);
  const _loginState = _stubNs('loginState',
    ['getProfileType', 'getSessionState'], ['onSessionStateChanged']);
  const _platformKeys = _stubNs('platformKeys',
    ['selectClientCertificates', 'getKeyPair', 'subtleCrypto', 'verifyTLSServerCertificate']);
  const _captivePortal = Object.assign(
    _stubNs('captivePortal', ['getState', 'getLastChecked'], ['onConnectivityAvailable']),
    { canonalURL: '' });
  const _input = {
    ime: _stubNs('input.ime',
      ['setComposition', 'clearComposition', 'commitText', 'sendKeyEvents',
       'hideInputView', 'setCandidateWindowProperties', 'setCandidates',
       'setCursorPosition', 'setMenuItems', 'updateMenuItems', 'deleteSurroundingText',
       'keyEventHandled', 'setAssistiveWindowProperties', 'setAssistiveWindowButtonHighlighted'],
      ['onActivate', 'onDeactivated', 'onFocus', 'onBlur', 'onInputContextUpdate',
       'onKeyEvent', 'onCandidateClicked', 'onMenuItemActivated', 'onSurroundingTextChanged',
       'onReset', 'onAssistiveWindowButtonClicked'])
  };

  const _api = {
    runtime: _runtime,
    storage: _storage,
    tabs: _tabs,
    tabGroups: _tabGroups,
    windows: _windows,
    action: _action,
    browserAction: _browserAction,
    pageAction: _pageAction,
    alarms: _alarms,
    permissions: _permissions,
    commands: _commands,
    contextMenus: _contextMenus,
    menus: _contextMenus,
    cookies: _cookies,
    downloads: _downloads,
    notifications: _notifications,
    webNavigation: _webNavigation,
    webRequest: _webRequest,
    publicSuffix: _publicSuffix,
    declarativeNetRequest: _dnr,
    scripting: _scripting,
    i18n: _i18n,
    management: _management,
    identity: _identity,
    topSites: _topSites,
    bookmarks: _bookmarks,
    history: _history,
    sessions: _sessions,
    power: _power,
    idle: _idle,
    search: _search,
    tts: _tts,
    ttsEngine: _ttsEngine,
    sidePanel: _sidePanel,
    offscreen: _offscreen,
    userScripts: _userScripts,
    contentScripts: {
      register(options) {
        const o = options || {};
        const id = 'ffcs-' + Math.random().toString(36).slice(2, 10);
        const files = a => (Array.isArray(a) ? a : [])
          .map(x => x && x.file).filter(Boolean);
        const inline = (Array.isArray(o.js) ? o.js : [])
          .map(x => x && x.code).filter(Boolean).join('\n;\n');
        const script = {
          id,
          matches: o.matches || ['<all_urls>'],
          excludeMatches: o.excludeMatches || [],
          js: files(o.js), css: files(o.css),
          inlineCode: inline,
          runAt: o.runAt || 'document_idle',
          allFrames: !!o.allFrames,
          persistAcrossSessions: false
        };
        return _rpc('wx.scripting.register', { scripts: [script] }).then(() => ({
          unregister() {
            return _rpc('wx.scripting.unregister', { ids: [id] })
              .then(() => undefined);
          }
        }));
      }
    },
    extension: _extension,
    fontSettings: _fontSettings,
    debugger: _debugger,
    nativeMessaging: _nativeMessaging,
    tabCapture: _tabCapture,
    desktopCapture: _desktopCapture,
    proxy: _proxy,
    devtools: _devtools,
    gcm: _gcm,
    enterprise: _enterprise,
    vpnProvider: _vpnProvider,
    declarativeContent: _declarativeContent,
    contentSettings: _contentSettings,
    pageCapture: _pageCapture,
    browsingData: _browsingData,
    privacy: _privacy,
    omnibox: _omnibox,
    clipboard: _clipboard,
    system: _system,
    webAuthenticationProxy: _webAuthenticationProxy,
    serial: _serial,
    usb: _usb,
    hid: _hid,
    bluetooth: _bluetooth,
    readingList: _readingList,
    theme: _theme,
    sidebarAction: _sidebarAction,
    browserSettings: _browserSettings,
    dns: _dns,
    instanceID: _instanceID,
    loginState: _loginState,
    platformKeys: _platformKeys,
    captivePortal: _captivePortal,
    input: _input,
    app: {
      isInstalled: false,
      getDetails() { return JSON.parse(JSON.stringify(_MANIFEST)); },
      getIsInstalled() { return false; },
      runningState() { return 'cannot_run'; },
      installState(cb) { return _withCb(Promise.resolve('disabled'), cb); }
    }
  };

  // Wake interests: the host wakes a sleeping background only for pushes it
  // listens to (Chrome service-worker behaviour). Report the listener set
  // whenever it changes; also buffer these events until the first listener
  // registers, so a queued wake push delivered at hello is never lost while
  // module imports are still running.
  if (_CTX === 'background') {
    const _wakeMap = {
      'wx.tabs.created': _tabs.onCreated, 'wx.tabs.removed': _tabs.onRemoved,
      'wx.tabs.updated': _tabs.onUpdated, 'wx.tabs.activated': _tabs.onActivated,
      'wx.tabs.moved': _tabs.onMoved, 'wx.tabs.zoomChange': _tabs.onZoomChange,
      'wx.windows.created': _windows.onCreated, 'wx.windows.removed': _windows.onRemoved,
      'wx.windows.focusChanged': _windows.onFocusChanged,
      'wx.webNavigation.beforeNavigate': _webNavigation.onBeforeNavigate,
      'wx.webNavigation.committed': _webNavigation.onCommitted,
      'wx.webNavigation.domContentLoaded': _webNavigation.onDOMContentLoaded,
      'wx.webNavigation.completed': _webNavigation.onCompleted,
      'wx.webNavigation.error': _webNavigation.onErrorOccurred,
      'wx.webNavigation.historyStateUpdated': _webNavigation.onHistoryStateUpdated,
      'wx.webNavigation.referenceFragmentUpdated': _webNavigation.onReferenceFragmentUpdated,
      'wx.webNavigation.createdNavigationTarget': _webNavigation.onCreatedNavigationTarget,
      'wx.storage.changed': _onStorageChanged,
      'wx.permissions.added': _permissions.onAdded,
      'wx.permissions.removed': _permissions.onRemoved,
      'wx.alarms.fire': _onAlarm,
      'wx.contextMenus.clicked': _contextMenus.onClicked,
      'wx.commands.command': _commands.onCommand,
      'wx.cookies.changed': _cookies.onChanged,
      'wx.downloads.created': _downloads.onCreated,
      'wx.downloads.changed': _downloads.onChanged,
      'wx.downloads.erased': _downloads.onErased,
      'wx.notifications.clicked': _notifications.onClicked,
      'wx.notifications.closed': _notifications.onClosed,
      'wx.notifications.buttonClicked': _notifications.onButtonClicked,
      'wx.action.clicked': _action.onClicked,
      'wx.action.userSettingsChanged': _actionUserSettingsChanged,
      'wx.sidePanel.opened': _sidePanel.onOpened,
      'wx.sidePanel.closed': _sidePanel.onClosed,
      'wx.dnr.matched': _dnr.onRuleMatchedDebug
    };
    let _wakeTimer = null;
    const _reportWake = () => {
      if (_wakeTimer) clearTimeout(_wakeTimer);
      _wakeTimer = setTimeout(() => {
        const events = Object.keys(_wakeMap).filter(k => _wakeMap[k].hasListeners());
        _rpc('wx.wake.interests', { events }).catch(() => {});
      }, 250);
    };
    for (const ev of Object.values(_wakeMap)) {
      if (!ev || typeof ev.addListener !== 'function') continue;
      if (ev._buffer) ev._buffer();
      const add = ev.addListener.bind(ev);
      const rem = ev.removeListener.bind(ev);
      ev.addListener = (fn) => { add(fn); _reportWake(); };
      ev.removeListener = (fn) => { rem(fn); _reportWake(); };
    }
    // No timed report: a set captured before module imports register their
    // listeners would persist as authoritative and the sleeping background
    // would never wake for the missing events. addListener reports only.
  }

  _B.onmessage = function(ev) {
    let m;
    try { m = JSON.parse(ev.data); } catch(_) { return; }
    if (!m) return;
    if (m.replyId && _pending.has(m.replyId)) {
      const p = _pending.get(m.replyId);
      _pending.delete(m.replyId);
      if (p.timer) clearTimeout(p.timer);
      if (m.err) p.reject(new Error(m.err));
      else p.resolve(m.res);
      return;
    }
    if (m.sec !== _SEC) return;
    const d = m.details || {};
    switch (m.push) {
      case 'wx.storage.changed': {
        const area = m.area || 'local';
        _onStorageChanged._fire(m.changes || {}, area);
        if (_storageAreaEvents[area]) _storageAreaEvents[area]._fire(m.changes || {});
        break;
      }
      case 'wx.runtime.message': {
        const msgId = m.msgId;
        const state = { replied: false };
        const sendResponse = (resp) => {
          if (state.replied) return;
          state.replied = true;
          _rpc('wx.runtime.reply', { msgId, resp }).catch(() => {});
        };
        (m.userScript ? _onUserScriptMessage : _onMessage)
          ._fire(m.msg, m.sender || { id: _ID }, sendResponse, msgId, state);
        break;
      }
      case 'wx.port.connect': {
        const port = _makePort(m.portId, m.name, m.sender);
        (m.userScript ? _onUserScriptConnect : _onConnect)._fire(port);
        break;
      }
      case 'wx.port.message': {
        const port = _ports.get(m.portId);
        if (port) port.onMessage._fire(m.msg, port);
        break;
      }
      case 'wx.port.disconnect': {
        const port = _ports.get(m.portId);
        if (port) {
          _ports.delete(m.portId);
          port.onDisconnect._fire(port);
        }
        break;
      }
      case 'wx.runtime.installed':
        _runtime.onInstalled._fire(m.details || { reason: 'install' });
        break;
      case 'wx.runtime.startup':
        _runtime.onStartup._fire();
        break;
      case 'wx.runtime.suspend':
        _runtime.onSuspend._fire();
        break;
      case 'wx.runtime.updateAvailable':
        _runtime.onUpdateAvailable._fire(m.details || {});
        break;
      case 'wx.tabs.created':
        _tabs.onCreated._fire(m.tab || d);
        break;
      case 'wx.tabs.removed':
        _tabs.onRemoved._fire(m.tabId, m.removeInfo || { windowId: m.windowId || 1, isWindowClosing: false });
        break;
      case 'wx.tabs.moved':
        _tabs.onMoved._fire(m.tabId, m.moveInfo || {
          windowId: m.windowId || 1, fromIndex: m.fromIndex, toIndex: m.toIndex
        });
        break;
      case 'wx.tabs.activated':
        _tabs.onActivated._fire(m.activeInfo || { tabId: m.tabId, windowId: m.windowId || 1 });
        _tabs.onActiveChanged._fire(m.tabId, { windowId: m.windowId || 1 });
        break;
      case 'wx.tabs.updated':
        _tabs.onUpdated._fire(m.tabId, m.changeInfo || {}, m.tab || {});
        break;
      case 'wx.tabs.attached':
        _tabs.onAttached._fire(m.tabId, m.attachInfo || { newWindowId: 1, newPosition: m.newPosition });
        break;
      case 'wx.tabs.detached':
        _tabs.onDetached._fire(m.tabId, m.detachInfo || { oldWindowId: 1, oldPosition: m.oldPosition });
        break;
      case 'wx.tabs.replaced':
        _tabs.onReplaced._fire(m.addedTabId, m.removedTabId);
        _webNavigation.onTabReplaced._fire({ tabId: m.addedTabId, replacedTabId: m.removedTabId });
        break;
      case 'wx.tabs.highlighted':
        _tabs.onHighlighted._fire(m.highlightInfo || { windowId: 1, tabIds: m.tabIds || [] });
        break;
      case 'wx.tabs.zoomChange':
        _tabs.onZoomChange._fire(m.zoomChangeInfo || d);
        break;
      case 'wx.windows.created':
        _windows.onCreated._fire(m.window || d);
        break;
      case 'wx.windows.removed':
        _windows.onRemoved._fire(m.windowId);
        break;
      case 'wx.windows.focusChanged':
        _windows.onFocusChanged._fire(m.windowId === undefined ? 1 : m.windowId);
        break;
      case 'wx.windows.boundsChanged':
        _windows.onBoundsChanged._fire(m.window || d);
        break;
      case 'wx.webNavigation.beforeNavigate':
        _webNavigation.onBeforeNavigate._fire(d);
        break;
      case 'wx.webNavigation.committed':
        _webNavigation.onCommitted._fire(d);
        break;
      case 'wx.webNavigation.domContentLoaded':
        _webNavigation.onDOMContentLoaded._fire(d);
        break;
      case 'wx.webNavigation.completed':
        _webNavigation.onCompleted._fire(d);
        break;
      case 'wx.webNavigation.error':
        _webNavigation.onErrorOccurred._fire(d);
        break;
      case 'wx.webNavigation.historyStateUpdated':
        _webNavigation.onHistoryStateUpdated._fire(d);
        break;
      case 'wx.webNavigation.referenceFragmentUpdated':
        _webNavigation.onReferenceFragmentUpdated._fire(d);
        break;
      case 'wx.webNavigation.createdNavigationTarget':
        _webNavigation.onCreatedNavigationTarget._fire(d);
        break;
      case 'wx.permissions.added':
        _permissions.onAdded._fire(m.perms || {});
        break;
      case 'wx.permissions.removed':
        _permissions.onRemoved._fire(m.perms || {});
        break;
      case 'wx.alarms.fire':
        _onAlarm._fire(m.alarm || d);
        break;
      case 'wx.contextMenus.clicked': {
        const info = m.info || d;
        const tab = m.tab || {};
        _contextMenus.onClicked._fire(info, tab);
        const onclick = info && info.menuItemId !== undefined
          ? _ctxOnClick.get(String(info.menuItemId)) : null;
        if (onclick) { try { onclick(info, tab); } catch (_) {} }
        break;
      }
      case 'wx.contextMenus.shown':
        _contextMenus.onShown._fire(m.info || d, m.tab || {});
        break;
      case 'wx.contextMenus.hidden':
        _contextMenus.onHidden._fire();
        break;
      case 'wx.commands.command':
        _commands.onCommand._fire(m.command, m.tab);
        break;
      case 'wx.cookies.changed':
      case 'wx.cookies.onChanged':
        _cookies.onChanged._fire(m.changeInfo || d);
        break;
      case 'wx.downloads.created':
        _downloads.onCreated._fire(m.downloadItem || m.item || d);
        break;
      case 'wx.downloads.changed':
        _downloads.onChanged._fire(m.delta || d);
        break;
      case 'wx.downloads.determiningFilename':
        _downloads.onDeterminingFilename._fire(m.item || m.downloadItem || d, () => {});
        break;
      case 'wx.downloads.erased':
        _downloads.onErased._fire(m.id !== undefined ? m.id : d.id);
        break;
      case 'wx.notifications.clicked':
        _notifications.onClicked._fire(m.id || m.notificationId);
        break;
      case 'wx.notifications.closed':
        _notifications.onClosed._fire(m.id || m.notificationId, !!m.byUser);
        break;
      case 'wx.notifications.buttonClicked':
        _notifications.onButtonClicked._fire(m.id || m.notificationId, m.buttonIndex);
        break;
      case 'wx.notifications.permissionLevelChanged':
        _notifications.onPermissionLevelChanged._fire(m.level || d.level);
        break;
      case 'wx.action.clicked':
        _action.onClicked._fire(m.tab || d);
        break;
      case 'wx.action.userSettingsChanged':
        _actionUserSettingsChanged._fire(m.settings || d);
        break;
      case 'wx.sidePanel.opened':
        _sidePanel.onOpened._fire(m.info || d);
        break;
      case 'wx.sidePanel.closed':
        _sidePanel.onClosed._fire(m.info || d);
        break;
      case 'wx.dnr.matched':
        _dnr.onRuleMatchedDebug._fire(m.info || d);
        break;
      case 'wx.scripting.exec':
        _runScriptingExec(m);
        break;
      case 'wx.bookmarks.created':
        _bookmarks.onCreated._fire(m.id, m.bookmark || d);
        break;
      case 'wx.bookmarks.removed':
        _bookmarks.onRemoved._fire(m.id, m.removeInfo || d);
        break;
      case 'wx.bookmarks.changed':
        _bookmarks.onChanged._fire(m.id, m.changeInfo || d);
        break;
      case 'wx.bookmarks.moved':
        _bookmarks.onMoved._fire(m.id, m.moveInfo || d);
        break;
      case 'wx.history.visited':
        _history.onVisited._fire(m.result || d);
        break;
      case 'wx.history.visitRemoved':
        _history.onVisitRemoved._fire(m.removed || d);
        break;
      case 'wx.management.installed':
        _management.onInstalled._fire(m.info || d);
        break;
      case 'wx.management.uninstalled':
        _management.onUninstalled._fire(m.id);
        break;
      case 'wx.management.enabled':
        _management.onEnabled._fire(m.info || d);
        break;
      case 'wx.management.disabled':
        _management.onDisabled._fire(m.info || d);
        break;
      case 'wx.sessions.changed':
        _sessions.onChanged._fire();
        break;
      case 'wx.idle.stateChanged':
        _idle.onStateChanged._fire(m.state || d.state);
        break;
      case 'wx.tts.event': {
        const ev = m.event || d;
        if (_ttsOnEvent) { try { _ttsOnEvent(ev); } catch (_) {} }
        break;
      }
      default:
        break;
    }
  };

  // Layer 3 compatibility trap: record accessed-but-unimplemented chrome.*/browser.* APIs while
  // still returning undefined so feature detection (e.g. `if (chrome.cookies)`) stays honest.
  const _missingSeen = new Set();
  const _ignoreKeys = new Set(['then','toJSON','constructor','prototype','valueOf','toString','hasOwnProperty','nodeType','__esModule','${'$'}${'$'}typeof','inspect','default']);
  function _reportMissing(name) {
    if (_missingSeen.size >= 20 || _missingSeen.has(name)) return;
    _missingSeen.add(name);
    _rpc('wx.compat.missing', { api: name }).catch(() => {});
  }
  function _wrapNs(ns, obj) {
    if (typeof Proxy !== 'function' || !obj || typeof obj !== 'object') return obj;
    return new Proxy(obj, {
      get(target, prop, recv) {
        if (typeof prop === 'string' && !(prop in target) && !_ignoreKeys.has(prop) && !prop.startsWith('_')) {
          _reportMissing(ns + '.' + prop);
        }
        return Reflect.get(target, prop, recv);
      }
    });
  }
  const _wrappedApi = (typeof Proxy === 'function') ? new Proxy((() => {
    const out = {};
    for (const k of Object.keys(_api)) out[k] = _wrapNs(k, _api[k]);
    if (out.menus && out.contextMenus) out.menus = out.contextMenus;
    return out;
  })(), {
    get(target, prop, recv) {
      if (typeof prop === 'string' && !(prop in target) && !_ignoreKeys.has(prop) && !prop.startsWith('_')) {
        _reportMissing(prop);
      }
      return Reflect.get(target, prop, recv);
    }
  }) : _api;
  globalThis.chrome = _wrappedApi;
  globalThis.browser = _wrappedApi;
  if (_CTX === 'content') {
    // USER_SCRIPT world (Chrome): only runtime messaging exists —
    // sendMessage/connect/getURL/id. Every other namespace is undefined;
    // inheriting the full API here handed user scripts (and, via the
    // global, the page) tabs/storage/cookies/etc.
    const _userChrome = {
      runtime: {
        id: _ID,
        getURL: _getURL,
        sendMessage: function(...args) { return _runtimeSendMessage(true, args); },
        connect: function(...args) { return _runtimeConnect(true, args); }
      }
    };
    // Hand-off only: the entries bundle captures and deletes this in the
    // same synchronous evaluation, so page scripts never see it.
    try {
      Object.defineProperty(globalThis, '__osirisUserChrome',
        { value: _userChrome, configurable: true });
    } catch(_) { globalThis.__osirisUserChrome = _userChrome; }
  }
  ${if (contextKind != "content") """
  if (typeof globalThis.addEventListener === 'function') {
    const _errSeen = new Set();
    const _reportErr = (msg) => {
      const s = String(msg || '').slice(0, 140);
      if (!s || _errSeen.size >= 5 || _errSeen.has(s)) return;
      _errSeen.add(s);
      _rpc('wx.compat.error', { message: s }).catch(() => {});
    };
    globalThis.addEventListener('error', e => {
      // Module/script load failures carry no message: name the file so a
      // blank popup/background is diagnosable from the error log alone.
      const file = e && e.filename ? String(e.filename).split('/').pop() : '';
      const msg = (e && (e.message || (e.error && e.error.message))) || (file ? 'Script failed to load: ' + file : '');
      _reportErr(file && msg && !String(msg).includes(file) ? msg + ' (' + file + (e.lineno ? ':' + e.lineno : '') + ')' : msg);
    });
    globalThis.addEventListener('unhandledrejection', e => _reportErr(e && e.reason && (e.reason.message || e.reason)));
  }
  """ else ""}

  ${if (includeFetchProxy) """
  // Extension-page / isolated-content helpers: CORS-free fetch()+XHR via
  // Kotlin host (host-permission checked there) + sync importScripts().
  const _NativeXHR = globalThis.XMLHttpRequest;
  if (typeof globalThis.importScripts !== 'function' && _CTX !== 'content') {
    globalThis.importScripts = function(...urls) {
      for (const u of urls) {
        const base = (typeof document !== 'undefined' && document.baseURI) || (_ORIGIN + '/');
        const abs = new URL(String(u), base).href;
        if (!abs.startsWith(_ORIGIN + '/')) throw new Error('importScripts blocked cross-origin: ' + abs);
        const xhr = new _NativeXHR();
        xhr.open('GET', abs, false);
        xhr.send(null);
        if (xhr.status < 200 || xhr.status >= 300) throw new Error('importScripts failed: ' + xhr.status);
        (0, eval)(xhr.responseText);
      }
    };
  }
  const _origFetch = globalThis.fetch ? globalThis.fetch.bind(globalThis) : null;
  function _headersToObj(h, out) {
    if (!h) return out;
    if (typeof Headers !== 'undefined' && h instanceof Headers) {
      h.forEach((v, k) => { out[k] = v; });
    } else if (Array.isArray(h)) {
      for (const pair of h) if (pair && pair.length >= 2) out[String(pair[0]).toLowerCase()] = String(pair[1]);
    } else if (typeof h === 'object') {
      for (const k of Object.keys(h)) out[k.toLowerCase()] = String(h[k]);
    }
    return out;
  }
  function _bytesToBase64(bytes) {
    let bin = '';
    const chunk = 0x8000;
    for (let i = 0; i < bytes.length; i += chunk) {
      bin += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
    }
    return btoa(bin);
  }
  // Returns {body} for text bodies or {bodyBase64} for binary/FormData bodies.
  async function _fetchBody(input, init, hdrs) {
    let body = init && init.body !== undefined ? init.body : undefined;
    if (body === undefined && input && typeof input === 'object' &&
        typeof input.clone === 'function' && input.body) {
      try {
        const buf = await input.clone().arrayBuffer();
        return buf.byteLength ? { bodyBase64: _bytesToBase64(new Uint8Array(buf)) } : {};
      } catch (_) { return {}; }
    }
    if (body === undefined || body === null) return {};
    if (typeof body === 'string') return { body };
    if (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams) {
      if (!hdrs['content-type']) hdrs['content-type'] = 'application/x-www-form-urlencoded;charset=UTF-8';
      return { body: body.toString() };
    }
    if (typeof FormData !== 'undefined' && body instanceof FormData) {
      const req = new Request(_ORIGIN + '/', { method: 'POST', body });
      const ct = req.headers.get('content-type');
      if (ct && !hdrs['content-type']) hdrs['content-type'] = ct;
      const buf = await req.arrayBuffer();
      return { bodyBase64: _bytesToBase64(new Uint8Array(buf)) };
    }
    if (typeof Blob !== 'undefined' && body instanceof Blob) {
      if (body.type && !hdrs['content-type']) hdrs['content-type'] = body.type;
      const buf = await body.arrayBuffer();
      return { bodyBase64: _bytesToBase64(new Uint8Array(buf)) };
    }
    if (body instanceof ArrayBuffer) {
      return { bodyBase64: _bytesToBase64(new Uint8Array(body)) };
    }
    if (ArrayBuffer.isView(body)) {
      return { bodyBase64: _bytesToBase64(new Uint8Array(body.buffer, body.byteOffset, body.byteLength)) };
    }
    return { body: String(body) };
  }
  const _proxyFetch = async function(input, init) {
    const opts = init || {};
    const isReq = input && typeof input === 'object' && typeof input.url === 'string';
    const reqUrl = typeof input === 'string' ? input : (isReq ? input.url : String(input));
    let absUrl = reqUrl;
    try { absUrl = new URL(reqUrl, location.href).href; } catch(_) {}
    const isHttp = absUrl.startsWith('http://') || absUrl.startsWith('https://');
    let sameOrigin = absUrl.startsWith(_ORIGIN + '/');
    try { sameOrigin = sameOrigin || new URL(absUrl).origin === location.origin; } catch (_) {}
    if (_origFetch && (!isHttp || sameOrigin)) {
      return _origFetch(input, init);
    }
    const signal = opts.signal || (isReq && input.signal) || null;
    const throwIfAborted = () => {
      if (signal && signal.aborted) {
        const e = new Error('The operation was aborted');
        e.name = 'AbortError';
        throw e;
      }
    };
    throwIfAborted();
    const hdrs = {};
    if (isReq) _headersToObj(input.headers, hdrs);
    _headersToObj(opts.headers, hdrs);
    const method = String(opts.method || (isReq && input.method) || 'GET').toUpperCase();
    const bodyFields = (method === 'GET' || method === 'HEAD')
      ? {} : await _fetchBody(isReq ? input : null, opts, hdrs);
    let res;
    try {
      res = await _rpc('wx.http.fetch', Object.assign({
      url: absUrl,
      method,
      headers: hdrs,
      credentials: opts.credentials || (isReq && input.credentials) || 'same-origin',
      mode: opts.mode || (isReq && input.mode) || 'cors',
      cache: opts.cache || (isReq && input.cache) || 'default',
      redirect: opts.redirect || (isReq && input.redirect) || 'follow',
      referrer: opts.referrer || (isReq && input.referrer) || ''
      }, bodyFields));
    } catch (e) {
      // Content scripts: a public CORS API must keep working when the
      // extension has no host permission for it; the proxy is a bypass
      // only where host permission actually grants it.
      if (_CTX === 'content' && _origFetch &&
          String(e && e.message || e).startsWith('Host permission denied')) {
        return _origFetch(input, init);
      }
      throw e;
    }
    throwIfAborted();
    let bytes;
    if (res && res.bodyBase64) {
      const b64 = res.bodyBase64;
      bytes = new Uint8Array(Math.floor(b64.length * 3 / 4));
      let out = 0;
      const chunk = 0x8000 * 4;
      for (let i = 0; i < b64.length; i += chunk) {
        const bin = atob(b64.slice(i, i + chunk));
        for (let j = 0; j < bin.length; j++) bytes[out++] = bin.charCodeAt(j);
      }
      bytes = bytes.subarray(0, out);
    } else {
      bytes = new TextEncoder().encode((res && res.body) || '');
    }
    const status = (res && res.status) || 200;
    const nullBody = status === 101 || status === 204 || status === 205 || status === 304;
    const resp = new Response(nullBody ? null : bytes, {
      status, statusText: (res && res.statusText) || '', headers: (res && res.headers) || {}
    });
    const finalUrl = (res && res.url) || absUrl;
    try { Object.defineProperty(resp, 'url', { value: finalUrl }); } catch (_) {}
    try {
      Object.defineProperty(resp, 'redirected', {
        value: !!(res && res.redirected) || finalUrl !== absUrl
      });
    } catch (_) {}
    if (res && res.opaqueRedirect) {
      try { Object.defineProperty(resp, 'status', { value: 0 }); } catch (_) {}
      try { Object.defineProperty(resp, 'type', { value: 'opaqueredirect' }); } catch (_) {}
    }
    return resp;
  };
  globalThis.fetch = _proxyFetch;
  // XMLHttpRequest through the same host proxy: MV2/AMO extensions are
  // XHR-heavy and native XHR from the virtual origin dies on CORS.
  // Sync XHR, same-origin and non-http(s) stay native.
  if (_NativeXHR) {
    const _ProxyXHR = class extends EventTarget {
      constructor() {
        super();
        this.readyState = 0;
        this.status = 0;
        this.statusText = '';
        this.response = null;
        this.responseText = '';
        this.responseXML = null;
        this.responseURL = '';
        this.responseType = '';
        this.withCredentials = false;
        this.timeout = 0;
        this.upload = new EventTarget();
        this._headers = {};
        this._native = null;
        this._aborted = false;
        this._sent = false;
      }
      open(method, url, async, user, password) {
        this._method = String(method || 'GET').toUpperCase();
        this._url = String(url || '');
        this._async = async !== false;
        this._user = user; this._password = password;
        this.readyState = 1;
        this._emit('readystatechange');
      }
      setRequestHeader(name, value) {
        const k = String(name).toLowerCase();
        this._headers[k] = this._headers[k] ? this._headers[k] + ', ' + value : String(value);
      }
      getResponseHeader(name) {
        if (this._native) return this._native.getResponseHeader(name);
        const v = this._respHeaders && this._respHeaders[String(name).toLowerCase()];
        return v === undefined ? null : v;
      }
      getAllResponseHeaders() {
        if (this._native) return this._native.getAllResponseHeaders();
        if (!this._respHeaders) return '';
        return Object.keys(this._respHeaders)
          .map(k => k + ': ' + this._respHeaders[k]).join('\r\n') + '\r\n';
      }
      overrideMimeType(mime) { this._mime = mime; if (this._native) this._native.overrideMimeType(mime); }
      abort() {
        this._aborted = true;
        if (this._native) { this._native.abort(); return; }
        if (this._sent && this.readyState !== 4) {
          this.readyState = 4;
          this.status = 0;
          this._emit('readystatechange');
          this._emit('abort');
          this._emit('loadend');
        }
      }
      _emit(type) {
        const ev = new Event(type);
        try { this.dispatchEvent(ev); } catch (_) {}
        const handler = this['on' + type];
        if (typeof handler === 'function') { try { handler.call(this, ev); } catch (_) {} }
      }
      _proxyable(absUrl) {
        if (!this._async) return false;
        if (!absUrl.startsWith('http://') && !absUrl.startsWith('https://')) return false;
        try { return new URL(absUrl).origin !== location.origin; } catch (_) { return false; }
      }
      send(body) {
        if (this.readyState !== 1) throw new Error('XMLHttpRequest not opened');
        this._sent = true;
        let absUrl = this._url;
        try { absUrl = new URL(this._url, location.href).href; } catch (_) {}
        if (!this._proxyable(absUrl)) { this._sendNative(body); return; }
        this._emit('loadstart');
        const ctrl = (typeof AbortController !== 'undefined') ? new AbortController() : null;
        this._ctrl = ctrl;
        let timer = null;
        if (this.timeout > 0) {
          timer = setTimeout(() => {
            if (ctrl) ctrl.abort();
            if (this.readyState !== 4) {
              this.readyState = 4; this.status = 0;
              this._emit('readystatechange');
              this._emit('timeout');
              this._emit('loadend');
            }
          }, this.timeout);
        }
        const init = {
          method: this._method,
          headers: this._headers,
          credentials: this.withCredentials ? 'include' : 'same-origin',
          signal: ctrl ? ctrl.signal : undefined
        };
        if (body !== undefined && body !== null &&
            this._method !== 'GET' && this._method !== 'HEAD') init.body = body;
        _proxyFetch(absUrl, init).then(async resp => {
          if (timer) clearTimeout(timer);
          if (this._aborted) return;
          this.status = resp.status;
          this.statusText = resp.statusText || '';
          this.responseURL = resp.url || absUrl;
          this._respHeaders = {};
          resp.headers.forEach((v, k) => { this._respHeaders[k.toLowerCase()] = v; });
          this.readyState = 2;
          this._emit('readystatechange');
          const buf = await resp.arrayBuffer();
          if (this._aborted) return;
          this.readyState = 3;
          this._emit('readystatechange');
          const type = this.responseType || '';
          if (type === 'arraybuffer') {
            this.response = buf;
          } else if (type === 'blob') {
            this.response = new Blob([buf], {
              type: this._respHeaders['content-type'] || ''
            });
          } else {
            this.responseText = new TextDecoder().decode(buf);
            if (type === 'json') {
              try { this.response = JSON.parse(this.responseText); }
              catch (_) { this.response = null; }
            } else if (type === 'document') {
              try {
                this.responseXML = new DOMParser().parseFromString(
                  this.responseText, this._mime || 'text/html');
              } catch (_) { this.responseXML = null; }
              this.response = this.responseXML;
            } else {
              this.response = this.responseText;
            }
          }
          this.readyState = 4;
          this._emit('readystatechange');
          this._emit('progress');
          this._emit('load');
          this._emit('loadend');
        }).catch(err => {
          if (timer) clearTimeout(timer);
          if (this._aborted || this.readyState === 4) return;
          this.readyState = 4;
          this.status = 0;
          this._emit('readystatechange');
          this._emit(err && err.name === 'AbortError' ? 'abort' : 'error');
          this._emit('loadend');
        });
      }
      _sendNative(body) {
        const xhr = new _NativeXHR();
        this._native = xhr;
        const sync = () => {
          this.readyState = xhr.readyState;
          this.status = xhr.status;
          this.statusText = xhr.statusText;
          this.responseURL = xhr.responseURL;
          try { this.response = xhr.response; } catch (_) {}
          try { this.responseText = xhr.responseText; } catch (_) {}
          try { this.responseXML = xhr.responseXML; } catch (_) {}
        };
        for (const type of ['readystatechange', 'loadstart', 'progress', 'load',
                            'loadend', 'error', 'abort', 'timeout']) {
          xhr.addEventListener(type, () => { sync(); this._emit(type); });
        }
        xhr.open(this._method, this._url, this._async, this._user, this._password);
        for (const k of Object.keys(this._headers)) {
          try { xhr.setRequestHeader(k, this._headers[k]); } catch (_) {}
        }
        try { xhr.responseType = this.responseType; } catch (_) {}
        xhr.withCredentials = this.withCredentials;
        xhr.timeout = this.timeout;
        if (this._mime) { try { xhr.overrideMimeType(this._mime); } catch (_) {} }
        xhr.send(body === undefined ? null : body);
        sync();
      }
    };
    _ProxyXHR.UNSENT = 0; _ProxyXHR.OPENED = 1; _ProxyXHR.HEADERS_RECEIVED = 2;
    _ProxyXHR.LOADING = 3; _ProxyXHR.DONE = 4;
    _ProxyXHR.prototype.UNSENT = 0; _ProxyXHR.prototype.OPENED = 1;
    _ProxyXHR.prototype.HEADERS_RECEIVED = 2; _ProxyXHR.prototype.LOADING = 3;
    _ProxyXHR.prototype.DONE = 4;
    globalThis.XMLHttpRequest = _ProxyXHR;
  }
  """ else ""}

  ${if (includeFetchProxy) """
  // Cache Storage (caches.*): WebView extension pages have no native Cache
  // Storage, so MV3 workers that cache rulesets/assets died on first use.
  // IndexedDB-backed, per extension origin; same async API surface.
  if (typeof globalThis.caches === 'undefined' && typeof indexedDB !== 'undefined') {
    const _cacheDb = new Promise((resolve, reject) => {
      const open = indexedDB.open('osiris-caches', 1);
      open.onupgradeneeded = () => { open.result.createObjectStore('entries', { keyPath: 'k' }); };
      open.onsuccess = () => resolve(open.result);
      open.onerror = () => reject(open.error);
    });
    const _cacheTx = (mode, fn) => _cacheDb.then(db => new Promise((resolve, reject) => {
      const tx = db.transaction('entries', mode);
      const store = tx.objectStore('entries');
      let out;
      try { out = fn(store); } catch (e) { reject(e); return; }
      tx.oncomplete = () => resolve(out && out._value !== undefined ? out._value : out);
      tx.onerror = () => reject(tx.error);
      if (out && out._req) {
        out._req.onsuccess = () => { out._value = out._req.result; };
        out._req.onerror = () => reject(out._req.error);
      }
    }));
    const _cacheKey = (name, url) => name + '\n' + url;
    const _reqUrl = (req) => new URL(typeof req === 'string' ? req : req.url, location.href).href;
    const _toResponse = (rec) => {
      if (!rec) return undefined;
      const nullBody = rec.status === 101 || rec.status === 204 || rec.status === 205 || rec.status === 304;
      const resp = new Response(nullBody ? null : rec.body, {
        status: rec.status, statusText: rec.statusText || '', headers: rec.headers || {}
      });
      try { Object.defineProperty(resp, 'url', { value: rec.url }); } catch (_) {}
      return resp;
    };
    const _allRecs = () => _cacheTx('readonly', store => ({ _req: store.getAll() }))
      .then(recs => recs || []);
    class _OsirisCache {
      constructor(name) { this._name = name; }
      async match(req, opts) {
        const url = _reqUrl(req);
        const rec = await _cacheTx('readonly', store => ({ _req: store.get(_cacheKey(this._name, url)) }));
        if (rec) return _toResponse(rec);
        if (opts && opts.ignoreSearch) {
          const base = url.split('?')[0];
          const recs = await _allRecs();
          return _toResponse(recs.find(r => r.cache === this._name && r.url.split('?')[0] === base));
        }
        return undefined;
      }
      async matchAll(req, opts) {
        if (req === undefined) {
          const recs = await _allRecs();
          return recs.filter(r => r.cache === this._name).map(_toResponse);
        }
        const one = await this.match(req, opts);
        return one ? [one] : [];
      }
      async put(req, resp) {
        const url = _reqUrl(req);
        const method = (typeof req === 'string' ? 'GET' : (req.method || 'GET')).toUpperCase();
        if (method !== 'GET') throw new TypeError('Cache.put only supports GET');
        const body = await resp.clone().arrayBuffer();
        const headers = {};
        resp.headers.forEach((v, k) => { headers[k] = v; });
        const rec = {
          k: _cacheKey(this._name, url), cache: this._name, url,
          status: resp.status, statusText: resp.statusText, headers, body
        };
        await _cacheTx('readwrite', store => { store.put(rec); });
      }
      async add(req) {
        const resp = await globalThis.fetch(req);
        if (!resp.ok) throw new TypeError('Cache.add failed: ' + resp.status);
        await this.put(req, resp);
      }
      async addAll(reqs) { for (const r of reqs) await this.add(r); }
      async delete(req, opts) {
        const url = _reqUrl(req);
        let keys = [_cacheKey(this._name, url)];
        if (opts && opts.ignoreSearch) {
          const base = url.split('?')[0];
          const recs = await _allRecs();
          keys = recs.filter(r => r.cache === this._name && r.url.split('?')[0] === base).map(r => r.k);
        }
        if (!keys.length) return false;
        await _cacheTx('readwrite', store => { for (const k of keys) store.delete(k); });
        return true;
      }
      async keys() {
        const recs = await _allRecs();
        return recs.filter(r => r.cache === this._name).map(r => new Request(r.url));
      }
    }
    globalThis.caches = {
      async open(name) { return new _OsirisCache(String(name)); },
      async has(name) {
        const recs = await _allRecs();
        return recs.some(r => r.cache === String(name));
      },
      async delete(name) {
        const recs = await _allRecs();
        const keys = recs.filter(r => r.cache === String(name)).map(r => r.k);
        if (!keys.length) return false;
        await _cacheTx('readwrite', store => { for (const k of keys) store.delete(k); });
        return true;
      },
      async keys() {
        const recs = await _allRecs();
        return Array.from(new Set(recs.map(r => r.cache)));
      },
      async match(req, opts) {
        const names = await this.keys();
        for (const n of names) {
          const hit = await new _OsirisCache(n).match(req, opts);
          if (hit) return hit;
        }
        return undefined;
      }
    };
  }

  // Service-worker lifecycle surface for the background host page: MV3 code
  // registers install/activate handlers and reads self.registration /
  // self.clients; without these it throws or never initialises. There is
  // still no real SW (fetch events cannot intercept page network), but
  // install/activate now fire once the background script has loaded.
  if (_CTX === 'background') {
    const _swListeners = { install: [], activate: [] };
    const _origAdd = globalThis.addEventListener.bind(globalThis);
    globalThis.addEventListener = function(type, fn, opts) {
      if ((type === 'install' || type === 'activate') && typeof fn === 'function') {
        _swListeners[type].push(fn);
        return;
      }
      return _origAdd(type, fn, opts);
    };
    if (typeof globalThis.skipWaiting !== 'function') {
      globalThis.skipWaiting = () => Promise.resolve();
    }
    if (typeof globalThis.clients === 'undefined') {
      globalThis.clients = {
        claim: () => Promise.resolve(),
        matchAll: () => Promise.resolve([]),
        get: () => Promise.resolve(undefined),
        openWindow: (url) => _rpc('wx.tabs.action', { action: 'create', props: { url: String(url) } })
          .then(() => null, () => null)
      };
    }
    const _swNo = (name) => () => Promise.reject(
      new Error(name + ' is not supported on this browser (no real service worker)'));
    if (typeof globalThis.registration === 'undefined') {
      globalThis.registration = {
        pushManager: {
          subscribe: _swNo('pushManager.subscribe'),
          getSubscription: () => Promise.resolve(null),
          permissionState: () => Promise.resolve('denied')
        },
        sync: { register: _swNo('sync.register'), getTags: () => Promise.resolve([]) },
        periodicSync: {
          register: _swNo('periodicSync.register'),
          getTags: () => Promise.resolve([]),
          unregister: () => Promise.resolve()
        },
        scope: _ORIGIN + '/',
        active: { state: 'activated', scriptURL: location.href },
        installing: null, waiting: null,
        update: () => Promise.resolve(),
        unregister: () => Promise.resolve(false),
        addEventListener: () => {}, removeEventListener: () => {},
        showNotification: () => Promise.resolve(),
        getNotifications: () => Promise.resolve([]),
        navigationPreload: {
          enable: () => Promise.resolve(), disable: () => Promise.resolve(),
          setHeaderValue: () => Promise.resolve(),
          getState: () => Promise.resolve({ enabled: false })
        }
      };
    }
    // fetch/push/sync listeners can register but can never fire here: there
    // is no real service worker intercepting page network. Say so once in
    // the console instead of silently pretending.
    const _origAdd2 = globalThis.addEventListener;
    globalThis.addEventListener = function(type, fn, opts) {
      if (type === 'fetch' || type === 'push' || type === 'sync' || type === 'periodicsync') {
        try { console.warn('[Orion] service worker ' + type + ' events are not supported'); } catch (_) {}
        return;
      }
      return _origAdd2(type, fn, opts);
    };
    let _swFired = false;
    const _fireSw = () => {
      if (_swFired) return;
      _swFired = true;
      // Chrome fires install once per version, not on every wake. The
      // background page origin storage persists across sleeps.
      let _swInstalledFor = '';
      try { _swInstalledFor = localStorage.getItem('__osirisSwInstalled') || ''; } catch (_) {}
      const _swVersion = String((_MANIFEST && _MANIFEST.version) || '');
      const fire = (type) => {
        const waits = [];
        const ev = {
          type, target: globalThis,
          waitUntil(p) { waits.push(Promise.resolve(p).catch(() => {})); },
          preventDefault() {}, stopPropagation() {}
        };
        for (const fn of _swListeners[type]) { try { fn(ev); } catch (_) {} }
        return Promise.all(waits);
      };
      if (_swInstalledFor === _swVersion && _swVersion) {
        fire('activate');
      } else {
        fire('install').then(() => {
          try { localStorage.setItem('__osirisSwInstalled', _swVersion); } catch (_) {}
          return fire('activate');
        });
      }
    };
    if (document.readyState === 'complete') setTimeout(_fireSw, 0);
    else _origAdd('load', () => setTimeout(_fireSw, 0), { once: true });
    setTimeout(_fireSw, 3000);
  }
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
        includeFetchProxy: Boolean = false,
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
                    includeFetchProxy = includeFetchProxy,
                ),
            ).append('\n')
        }
        sb.append("(function(){\n")
        if (includeApiShim) {
            sb.append("  const _userChrome = globalThis.__osirisUserChrome;\n")
            sb.append("  try { delete globalThis.__osirisUserChrome; } catch(_) {}\n")
        }
        sb.append("  const _url = (typeof location !== 'undefined' && location.href) ? location.href : '';\n")
        sb.append("  const _isTop = (function(){ try { return window === window.top; } catch(_) { return false; } })();\n")
        // Effective match URL: about:blank/srcdoc frames inherit the top/referrer URL when
        // matchAboutBlank or matchOriginAsFallback is set for the entry.
        sb.append("  function _effUrl(aboutBlank, originFallback){\n")
        sb.append("    const blank = _url === 'about:blank' || _url === 'about:srcdoc' || _url === '' || _url.startsWith('data:');\n")
        sb.append("    if (!blank || (!aboutBlank && !originFallback)) return _url;\n")
        sb.append("    try { const t = window.top.location.href; if (t && t !== 'about:blank') return t; } catch(_) {}\n")
        sb.append("    try { if (document.referrer) return document.referrer; } catch(_) {}\n")
        sb.append("    return _url;\n")
        sb.append("  }\n")
        sb.append("  function _injectCss(css, origin){\n")
        sb.append("    const add = () => {\n")
        sb.append("      if (origin === 'user') {\n")
        sb.append("        try {\n")
        sb.append("          const sheet = new CSSStyleSheet();\n")
        sb.append("          sheet.replaceSync(css);\n")
        sb.append("          document.adoptedStyleSheets = [...document.adoptedStyleSheets, sheet];\n")
        sb.append("          return;\n")
        sb.append("        } catch(_) {}\n")
        sb.append("      }\n")
        sb.append("      const st = document.createElement('style');\n")
        sb.append("      st.setAttribute('data-osiris-wx', '${jsEsc(extId)}');\n")
        sb.append("      st.setAttribute('data-osiris-wx-origin', origin || 'author');\n")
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
        // document_idle: Chrome runs it around DOMContentLoaded, not after full
        // window load (heavy pages left Dark Reader/cosmetics minutes late).
        sb.append("    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', () => setTimeout(fn, 0), { once: true });\n")
        sb.append("    else setTimeout(fn, 0);\n")
        sb.append("  }\n")
        for (e in entries) {
            sb.append("  (function(){\n")
            if (!e.allFrames) sb.append("    if (!_isTop) return;\n")
            sb.append("    const _u = _effUrl(${e.matchAboutBlank}, ${e.matchOriginAsFallback});\n")
            // Match patterns carry no query/fragment (Chrome semantics);
            // testing the full href made path-specific scripts silently
            // skip every URL with ?query. Globs below keep the full URL.
            sb.append("    const _uMatch = _u.split(/[?#]/)[0];\n")
            if (e.matches.isNotEmpty()) {
                sb.append("    const _inc = ").append(jsArrayOfRegexes(e.matches)).append(";\n")
                sb.append("    if (!_inc.some(r => r.test(_uMatch))) return;\n")
            }
            if (e.excludeMatches.isNotEmpty()) {
                sb.append("    const _exc = ").append(jsArrayOfRegexes(e.excludeMatches)).append(";\n")
                sb.append("    if (_exc.some(r => r.test(_uMatch))) return;\n")
            }
            if (e.includeGlobs.isNotEmpty()) {
                sb.append("    const _ig = ").append(jsArrayOfGlobRegexes(e.includeGlobs)).append(";\n")
                sb.append("    if (!_ig.some(r => r.test(_u))) return;\n")
            }
            if (e.excludeGlobs.isNotEmpty()) {
                sb.append("    const _eg = ").append(jsArrayOfGlobRegexes(e.excludeGlobs)).append(";\n")
                sb.append("    if (_eg.some(r => r.test(_u))) return;\n")
            }
            for (css in e.cssBodies) {
                val resolved = substituteCssMessages(css, locales)
                // Manifest CSS lands at document_start (no flash of the
                // unstyled page); only the JS follows run_at.
                sb.append("    _injectCss(\"").append(jsEsc(resolved)).append("\", '")
                    .append(if (e.cssOrigin.equals("user", true)) "user" else "author").append("');\n")
            }
            val allJs = e.jsBodies + e.inlineCode
            if (allJs.isNotEmpty()) {
                sb.append("    _runAt('").append(e.runAt).append("', () => {\n")
                // User-script-world entries get the tagged chrome as a
                // parameter so bare chrome/browser (incl. async closures)
                // message via onUserScriptMessage, not onMessage.
                val wrapUser = e.userScript && includeApiShim
                if (wrapUser) sb.append("      (function(chrome, browser) {\n")
                // One file throwing must not kill the entry's later files;
                // they still share this scope like Chrome's shared global.
                for (js in allJs) {
                    sb.append("      try {\n")
                    sb.append(js)
                    sb.append("\n      } catch(_e) { console.error('[osiris-wx]', _e); }\n")
                }
                if (wrapUser) {
                    sb.append("      }).call(globalThis, _userChrome, _userChrome);\n")
                }
                sb.append("    });\n")
            }
            sb.append("  })();\n")
        }
        sb.append("})();\n")
        return sb.toString()
    }
}
