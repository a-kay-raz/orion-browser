// Orion scroll helper (runs inside the page-script wrapper, see PageScripts.kt).
// Tells the app whether the page is really at the top: many sites scroll an inner element, so
// the WebView's own scrollY stays 0 and pull-to-refresh fired while scrolling. On every touch we
// check whether anything under the finger is scrolled.
// Also finds page buttons fixed along the bottom (nav bars, "Add to cart") so the island can
// move up above them (__emberScroll.bar).
(function(){var last=null;
function send(v){if(v!==last){last=v;try{__emberScroll.top(v)}catch(_){}}}
function topOf(n){if((window.scrollY||0)>0)return false;while(n&&n.nodeType===1){if(n.scrollTop>0)return false;n=n.parentElement}
var s=document.scrollingElement;return !(s&&s.scrollTop>0)}
addEventListener('touchstart',function(e){send(topOf(e.target))},{capture:true,passive:true});
addEventListener('scroll',function(e){var t=e.target;send(topOf(t&&t.nodeType===1?t:document.scrollingElement))},{capture:true,passive:true});
var lb=-99,qt=0; // -99: the first check always reports, even "no bar" (0)
// up through shadow roots too (web-component sites); a pointer-events:none wrapper is fine,
// elementsFromPoint only returns what can really be tapped
function up(n){return n.parentElement||(n.parentNode&&n.parentNode.host)||null}
function fixedAnc(n){while(n&&n.nodeType===1&&n!==document.body&&n!==document.documentElement){var cs=getComputedStyle(n);
if(cs.position==='fixed'||(cs.position==='sticky'&&cs.bottom!=='auto'))return cs.visibility!=='hidden'&&+cs.opacity>0.05?n:null;n=up(n)}return null}
var TAP='a,button,input,select,textarea,[role=button],[role=tab],[role=link],[onclick],[tabindex]';
function tappable(f){return f.matches(TAP)||!!f.querySelector(TAP)||!!(f.shadowRoot&&f.shadowRoot.querySelector(TAP))||[].some.call(f.querySelectorAll('*'),function(e){return e.shadowRoot&&e.shadowRoot.querySelector(TAP)})}
function hasBar(){var H=innerHeight,W=innerWidth;if(!H||!W||!document.elementsFromPoint)return 0;
var xs=[.3,.5,.7],ys=[8,28,48];for(var i=0;i<3;i++)for(var j=0;j<3;j++){var els=document.elementsFromPoint(W*xs[i],H-ys[j]);
for(var k=0;k<els.length&&k<8;k++){var f=fixedAnc(els[k]);if(!f)continue;var r=f.getBoundingClientRect();
if(r.bottom>=H-60&&r.height>16&&r.height<H*.45&&r.width>W*.3&&(tappable(f)||(r.width>W*.8&&r.bottom>=H-4&&r.height<130)))return Math.round(H-Math.max(r.top,0))}}return stuck(H,W,xs,ys)}
// App-like pages (the page itself never scrolls: LinkedIn, Wordle) lay their buttons out at the
// bottom without position:fixed. A button under the pill that no scrolling can move away counts as a
// bar; the pill rises above the whole block it sits in (Wordle's keyboard, not just its last row).
function stuck(H,W,xs,ys){var se=document.scrollingElement;if(!se||se.scrollHeight>H+2)return 0;
for(var i=0;i<3;i++)for(var j=0;j<3;j++){var els=document.elementsFromPoint(W*xs[i],H-ys[j]);
for(var k=0;k<els.length&&k<4;k++){var el=els[k].closest&&els[k].closest(TAP);if(!el||el.getBoundingClientRect().height>=H*.45)continue;
var n=el.parentElement,ok=true;while(n&&n!==document.body){var cs=getComputedStyle(n);
if(/(auto|scroll)/.test(cs.overflowY)&&n.scrollHeight>n.clientHeight+2){if(n.scrollTop+n.clientHeight<n.scrollHeight-2)ok=false;break}n=n.parentElement}
if(!ok)continue;var b=el,p=el.parentElement;while(p&&p!==document.body){var r=p.getBoundingClientRect();
if(r.height>=H*.45||r.bottom<H-60||r.width<W*.3)break;b=p;p=p.parentElement}
var top=b.getBoundingClientRect().top;if(H-top>16)return Math.round(H-Math.max(top,0))}}return 0}
function check(){qt=0;var v=hasBar();if(Math.abs(v-lb)>2){lb=v;try{__emberScroll.bar(v)}catch(_){}}}
function soon(d){if(!qt&&!document.hidden)qt=setTimeout(check,d||600)}
addEventListener('DOMContentLoaded',function(){send(topOf(document.scrollingElement));soon(300);try{new MutationObserver(function(){soon()}).observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['class','style','hidden']})}catch(_){}});
addEventListener('load',function(){send(topOf(document.scrollingElement));soon(200)});addEventListener('resize',function(){soon(300)});addEventListener('scroll',function(){soon(500)},{passive:true,capture:true});
})();
