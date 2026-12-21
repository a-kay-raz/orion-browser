// Orion scroll helper (runs inside the page-script wrapper, see PageScripts.kt).
// Tells the app whether the page is really at the top: many sites scroll an inner element, so
// the WebView's own scrollY stays 0 and pull-to-refresh fired while scrolling. On every touch we
// check whether anything under the finger is scrolled.
// Also finds the site's own bottom bar (nav, "Add to cart", chat input) when it actually lies
// under the pill, so the island can move up above it (__emberScroll.bar).
(function(){if(window.top!==window)return;var last=null;
function send(v){if(v!==last){last=v;try{__emberScroll.top(v)}catch(_){}}}
function topOf(n){if((window.scrollY||0)>0)return false;while(n&&n.nodeType===1){if(n.scrollTop>0)return false;n=n.parentElement}
var s=document.scrollingElement;return !(s&&s.scrollTop>0)}
addEventListener('touchstart',function(e){send(topOf(e.target))},{capture:true,passive:true});
addEventListener('scroll',function(e){var t=e.target;send(topOf(t&&t.nodeType===1?t:document.scrollingElement))},{capture:true,passive:true});
// ---- bottom-bar detection -------------------------------------------------
// The pill rests in the bottom ~54 CSS px (38dp pill + 12dp margin + slack), centred.
// A bar only counts if a tappable part of it lies in that footprint: a site input that
// ends above the pill (Gemini's box above its disclaimer) must NOT lift the pill, and
// lifting must stop at that bar's own top — never climb into unrelated rows above it
// (the old code climbed to 45% of the viewport, i.e. pill halfway up the screen).
var lb=-99,lc='',qt=0; // -99: the first check always reports, even "no bar" (0)
function up(n){return n.parentElement||(n.parentNode&&n.parentNode.host)||null}
function pierce(x,y){var el=document.elementFromPoint(x,y),out=[];for(var i=0;el&&i<6;i++){out.push(el);
if(el.shadowRoot){var inner=el.shadowRoot.elementFromPoint(x,y);if(!inner||inner===el)break;el=inner}else break}return out}
var TAP='a,button,input,select,textarea,[contenteditable=true],[role=button],[role=tab],[role=link],[onclick],[tabindex]';
var INPUTS='textarea,input,select,[contenteditable=true]';
function maxBarH(H){return Math.min(110,H*.22)}
function descendants(n,sel){var out=[];if(n.matches&&n.matches(sel))out.push(n);
try{out=out.concat([].slice.call(n.querySelectorAll(sel)));
[].forEach.call(n.querySelectorAll('*'),function(e){if(e.shadowRoot){try{out=out.concat([].slice.call(e.shadowRoot.querySelectorAll(sel)))}catch(_){}}})}catch(_){}
return out}
function rectOf(n){return n.getBoundingClientRect()}
function anyInFootprint(list,H){for(var i=0;i<list.length;i++){var r=rectOf(list[i]);if(r.height>2&&r.bottom>H-56&&r.top<H-4)return true}return false}
function opaqueBg(c){if(!c||c==='transparent')return false;var m=c.match(/rgba?\(\s*\d+\s*,\s*\d+\s*,\s*\d+(?:\s*,\s*([0-9.]+))?\s*\)/);return m?(m[1]===undefined||parseFloat(m[1])>=0.85):true}
function bgOf(el){var n=el;while(n&&n.nodeType===1){var bg=getComputedStyle(n).backgroundColor;if(opaqueBg(bg))return bg;n=up(n)}
var b=document.body&&getComputedStyle(document.body).backgroundColor;if(opaqueBg(b))return b;
var d=document.documentElement&&getComputedStyle(document.documentElement).backgroundColor;if(opaqueBg(d))return d;return ''}
// A block is the site's bottom bar only if it is compact (never a modal/bottom sheet),
// flush with the viewport bottom (nav/cookie bars), or an input bar whose controls sit under the pill.
function isBarBlock(b,H,W){var r=rectOf(b);
if(r.height<20||r.height>maxBarH(H)||r.width<W*.3||r.bottom<H-90||r.top<0)return false;
var inputs=descendants(b,INPUTS),btns=descendants(b,'button,[role=button],[role=tab]');
if(r.bottom>=H-4)return btns.length>0||inputs.length>0||b.querySelectorAll('a').length>=2;
return anyInFootprint(inputs,H)&&anyInFootprint(btns.concat(inputs),H)}
function fixedAnc(n,H,W){while(n&&n.nodeType===1&&n!==document.body&&n!==document.documentElement){var cs=getComputedStyle(n);
if(cs.position==='fixed'||(cs.position==='sticky'&&cs.bottom!=='auto'))return cs.visibility!=='hidden'&&+cs.opacity>0.05?(isBarBlock(n,H,W)?n:null):null;n=up(n)}return null}
// Non-fixed candidates only count if scrolling cannot move them away: they sit outside
// every scrollable ancestor (app shell), the page itself does not scroll, or their
// scroller is already at its bottom.
function scrollerAllows(b){var n=b;while(n&&n!==document.body){n=up(n);if(!n||n===document.body)break;
var cs=getComputedStyle(n);if(/(auto|scroll)/.test(cs.overflowY)&&n.scrollHeight>n.clientHeight+2)
return n.scrollTop+n.clientHeight>=n.scrollHeight-2}
var se=document.scrollingElement;return !(se&&se.scrollHeight>se.clientHeight+2&&se.scrollTop+se.clientHeight<se.scrollHeight-2)}
function barBlockFor(el,H,W){var fb=fixedAnc(el,H,W);if(fb)return fb;
var cur=el;if(cur.closest){var t=cur.closest(TAP);if(t)cur=t}
var n=cur;
while(n&&up(n)&&up(n)!==document.body){var p=up(n),r=rectOf(p),cr=rectOf(n);
if(r.height>maxBarH(H)||r.width<W*.3||r.bottom<H-90)break;
if(r.top<cr.top-110&&isBarBlock(n,H,W))break; // a separate row above (tabs, toolbar): n is the bar
n=p}
return isBarBlock(n,H,W)&&scrollerAllows(n)?n:null}
function findBar(){var H=innerHeight,W=innerWidth;if(!H||!W||!document.elementFromPoint)return {h:0,c:''};
var xs=[.2,.35,.5,.65,.8],ys=[6,18,30,42,54],bestTop=-1,bestEl=null;
for(var i=0;i<ys.length;i++)for(var j=0;j<xs.length;j++){
var els=pierce(W*xs[j],H-ys[i]);
for(var k=0;k<els.length&&k<4;k++){var b=barBlockFor(els[k],H,W);if(!b)continue;
var t=rectOf(b).top;if(bestTop<0||t<bestTop){bestTop=t;bestEl=b}}}
return bestTop<0?{h:0,c:''}:{h:Math.round(H-Math.max(bestTop,0)),c:bgOf(bestEl)}}
var pendV=-1,pendSince=0;
// A new positive reading must survive two checks ~600ms apart before it is reported:
// pages often render a transient layout first (Gemini shows the input flush, then inserts
// its disclaimer under it), which used to make the pill jump up on load and drop again.
function check(){qt=0;var res=findBar(),v=res.h,c=res.c||'';
if(v>0&&Math.abs(v-lb)>4){var now=Date.now();
if(pendV<0||Math.abs(v-pendV)>4){pendV=v;pendSince=now;soon(650);return}
if(now-pendSince<500){soon(500);return}}
pendV=-1;
if(v>0&&c&&c!==lc){lc=c;try{__emberScroll.barColor&&__emberScroll.barColor(c)}catch(_){}}
if(Math.abs(v-lb)>4){lb=v;try{__emberScroll.bar(v)}catch(_){}}}
function soon(d){if(!qt&&!document.hidden)qt=setTimeout(check,d||600)}
addEventListener('DOMContentLoaded',function(){send(topOf(document.scrollingElement));soon(300);try{new MutationObserver(function(){soon()}).observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['class','style','hidden']})}catch(_){}});
addEventListener('load',function(){send(topOf(document.scrollingElement));soon(200)});addEventListener('resize',function(){soon(300)});
if(window.visualViewport)visualViewport.addEventListener('resize',function(){soon(300)});
addEventListener('scroll',function(){soon(500)},{passive:true,capture:true});
})();
