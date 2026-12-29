// node --test tools/download.test.mjs — real object URLs, simulated DOM and clock.
import {test} from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import {readFileSync} from 'node:fs';
const script = readFileSync(new URL('../app/src/main/assets/download.js', import.meta.url), 'utf8');
function page() {
  class PageURL extends URL {}
  class Anchor {
    constructor(url, name = '') { this.href = url; this.download = name; }
    hasAttribute(k) { return k === 'download' && this.download !== null; }
    click() {}
    dispatchEvent() { return true; }
  }
  const timers = new Set(), window = {};
  let onClick;
  vm.runInNewContext(script, {window, __emberDownloadKey: 'dl', URL: PageURL, HTMLAnchorElement: Anchor,
    document: {addEventListener: (_, cb) => onClick = cb},
    setTimeout(fn, ms) { assert.equal(ms, 30000); timers.add(fn); return fn; }, clearTimeout: fn => timers.delete(fn)});
  return {Anchor, window, timers, onClick, revoke: url => PageURL.revokeObjectURL(url)};
}
const invoice = () => URL.createObjectURL(new Blob(['invoice contents'], {type: 'application/pdf'}));

test('immediate revoke normally loses the file; clicked invoice survives until release', async () => {
  const expired = invoice(); URL.revokeObjectURL(expired); await assert.rejects(fetch(expired));
  const p = page(), url = invoice();
  new p.Anchor(url, 'invoice.pdf').click(); p.revoke(url);
  assert.equal(p.window.dln(url), 'invoice.pdf');
  const response = await fetch(url);
  assert.equal(response.headers.get('content-type'), 'application/pdf');
  assert.equal(await response.text(), 'invoice contents');
  p.window.dlr(url); assert.equal(p.timers.size, 0); await assert.rejects(fetch(url));
});
test('cancel releases a revoked URL even with an empty download attribute', async () => {
  const p = page(), url = invoice();
  new p.Anchor(url).dispatchEvent({type:'click'}); p.revoke(url); p.window.dlr(url);
  await assert.rejects(fetch(url)); assert.equal(p.timers.size, 0);
});
test('unrelated blob revocation stays immediate', async () => {
  const p = page(), url = invoice(); new p.Anchor(url, null).click(); p.revoke(url);
  await assert.rejects(fetch(url)); assert.equal(p.timers.size, 0);
});
test('duplicate events do not extend deadline; unrevoked files remain usable', async () => {
  const p = page(), url = invoice(), a = new p.Anchor(url);
  a.click(); p.onClick({target:{closest: () => a}}); assert.equal(p.timers.size, 1);
  for (const fn of p.timers) fn(); assert.equal((await fetch(url)).ok, true);
  p.revoke(url); await assert.rejects(fetch(url));
});
test('only eight pending URLs; expiration releases all deferred revocations', async () => {
  const p = page(), urls = Array.from({length:9}, invoice);
  for (const url of urls) { new p.Anchor(url).click(); p.revoke(url); }
  assert.equal(p.timers.size, 8); await assert.rejects(fetch(urls[0]));
  for (const fn of p.timers) fn();
  for (const url of urls) await assert.rejects(fetch(url));
});
