// Orion focus helper (runs inside the page-script wrapper, see PageScripts.kt).
// A page that puts the cursor in a box by itself (autofocus, a script's focus()) doesn't pop the
// keyboard up, as in Chrome: WebView otherwise opens it on every such page once you've typed
// anywhere (a site's search box came back after every search and every page). The box keeps the
// cursor (inputmode=none); touch it and the keyboard comes as usual. Once you've touched or typed
// on the page, focus is left alone.
// Also: some editors blur themselves from a visualViewport resize handler while the keyboard is
// opening (WebView's layout viewport shrinks/resizes, e.g. Gemini's Quill box: tap -> focus ->
// resize -> editor.blur() -> keyboard dies; with a settle inset applied it can then fire per
// animation frame for seconds). Tapping elsewhere still moves focus normally (that never calls
// .blur()); only explicit .blur() calls on the very editable that was just tapped are swallowed,
// while the tap is fresh (<2.5s) or a viewport resize is still in progress (<8s after the tap
// and a resize within the last 1.5s). Applies to every site and every editable kind.
// When a tap-focused editable needs the IME raised explicitly, __emberFocus.tapEdit()
// (random-named bridge, deleted from window by PageScripts) asks the app to show it.
(function(){var acted=false,quiet=null,tapT=0,tapEl=null,rszT=0,tapX=0,tapY=0,rescueT=null;
function editable(t){return !!t&&(t.isContentEditable||t.tagName==='TEXTAREA'||(t.tagName==='INPUT'&&!/^(button|submit|reset|checkbox|radio|range|color|file|image|hidden)$/i.test(t.type||'')))}
function loud(){var q=quiet;if(!q)return;quiet=null;if(q.__oim==null)q.removeAttribute('inputmode');else q.setAttribute('inputmode',q.__oim)}
// The owning editable: descendants of a contenteditable inherit isContentEditable, so
// resolve via the [contenteditable=true] ancestor (the element .blur() is called on).
function editableOf(n){var t=n&&n.closest?n.closest('[contenteditable=true],textarea,input'):null;
if(t&&editable(t))return t;
while(n&&n.nodeType===1){if(editable(n))return n;n=n.parentElement||(n.parentNode&&n.parentNode.host)||null}return null}
addEventListener('pointerdown',function(e){acted=true;tapT=Date.now();tapEl=editableOf(e.target);tapX=e.clientX;tapY=e.clientY;
if(quiet&&(e.target===quiet||quiet.contains(e.target)))loud();
clearTimeout(rescueT);rescueT=setTimeout(rescue,450)},true);
// Some editors lose focus during the tap itself (their DOM swaps on focusin, nobody refocuses
// the replacement). If a tap on an editable ends with nothing focused, focus whatever
// editable is at the tap point now — the focusin it fires raises the keyboard via tapEdit.
function rescue(){if(!tapEl||document.activeElement!==document.body)return;
var at=document.elementFromPoint(tapX,tapY),el=(at&&editableOf(at))||tapEl;
if(el&&document.contains(el)){tapEl=el;try{el.focus()}catch(_){}}}
addEventListener('keydown',function(){acted=true},true);
addEventListener('focusin',function(e){var t=e.target;
// A genuine tap just focused the tapped editable: ask the app to show the keyboard, since
// site-mediated focus (click handler -> .focus()) is treated as programmatic by WebView and
// never raises the IME on its own (plain inputs focused directly by the tap already show it;
// showing again is a harmless no-op there).
if(acted&&editable(t)&&tapEl)try{__emberFocus.tapEdit()}catch(_){}
if(acted||!editable(t)||t.getAttribute('inputmode')==='none')return;
loud();t.__oim=t.getAttribute('inputmode');t.setAttribute('inputmode','none');quiet=t},true);
addEventListener('focusout',function(e){if(e.target===quiet)loud()},true);
function onResize(){rszT=Date.now()}
addEventListener('resize',onResize,true);
if(window.visualViewport)visualViewport.addEventListener('resize',onResize,true);
try{var _blur=HTMLElement.prototype.blur;HTMLElement.prototype.blur=function(){
var now=Date.now();
if(tapEl&&this===tapEl&&(now-tapT<2500||(now-tapT<8000&&now-rszT<1500)))return;
return _blur.call(this)}}catch(_){}
})();
