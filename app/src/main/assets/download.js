// Only defer revocation for clicked <a download> blobs while Android asks for confirmation.
// No file data is fetched until the user agrees. Unrelated object URLs are untouched.
(function (key) {
  'use strict';
  var names = new Map(), pending = new Map(), revoke = URL.revokeObjectURL;
  function release(url) {
    var entry = pending.get(url);
    if (!entry) return;
    pending.delete(url);
    clearTimeout(entry.timer);
    if (entry.revoked) revoke.call(URL, url);
  }
  function note(a) {
    if (!a || !a.hasAttribute('download') || !a.href) return;
    var url = a.href;
    if (a.download) {
      names.set(url, a.download);
      if (names.size > 128) names.delete(names.keys().next().value);
    }
    if (url.indexOf('blob:') !== 0 || pending.has(url)) return;
    if (pending.size >= 8) release(pending.keys().next().value);
    pending.set(url, {timer: setTimeout(function () { release(url); }, 30000), revoked: false});
  }
  Object.defineProperty(window, key + 'n', {value: function (url) { return names.get(url) || ''; }});
  Object.defineProperty(window, key + 'r', {value: release});
  var A = HTMLAnchorElement.prototype, click = A.click, dispatch = A.dispatchEvent;
  A.click = function () { note(this); return click.apply(this, arguments); };
  A.dispatchEvent = function (event) {
    if (event && event.type === 'click') note(this);
    return dispatch.apply(this, arguments);
  };
  document.addEventListener('click', function (e) {
    note(e.target && e.target.closest && e.target.closest('a[download]'));
  }, true);
  URL.revokeObjectURL = function (url) {
    var entry = pending.get(String(url));
    if (entry) { entry.revoked = true; return; }
    return revoke.apply(this, arguments);
  };
})(__emberDownloadKey);
