// Orion scroll helper (runs inside the page-script wrapper, see PageScripts.kt).
// Tells the app whether the page is really at the top: many sites scroll an inner element, so
// the WebView's own scrollY stays 0 and pull-to-refresh fired while scrolling. On every touch we
// check whether anything under the finger is scrolled.
// Also samples the bottom-edge background color so the docked pill strip matches the page.
(function(){var isTop=window.top===window,last=null;
function send(v,force){if(force||v!==last){last=v;try{__emberScroll.top(v)}catch(_){}}}
function topOf(n){if((window.scrollY||0)>0)return false;while(n&&n.nodeType===1){if(n.scrollTop>0)return false;n=n.parentElement||(n.parentNode&&n.parentNode.host)||null}
var s=document.scrollingElement;return !(s&&s.scrollTop>0)}
var scrollRaf=0,scrollTarget=null,prevEl=null,prevY=0,maxEl=null,maxVal=0,maxAt=0;
function isRootScroller(n){return !n||n===document.scrollingElement||n===document.documentElement||n===document.body}
addEventListener('touchstart',function(e){send(topOf(e.target),true)},{capture:true,passive:true});
addEventListener('scroll',function(e){
var t=e.target;scrollTarget=t&&t.nodeType===1?t:document.scrollingElement;
if(!scrollRaf)scrollRaf=requestAnimationFrame(function(){
scrollRaf=0;
var n=scrollTarget&&scrollTarget.isConnected?scrollTarget:document.scrollingElement;
send(topOf(n),false);
if(n&&(!isTop||!isRootScroller(n))&&__emberScroll.scroll){
var y=n.scrollTop||0;
// scrollHeight/clientHeight force layout when the page is dirty; reading
// them every animation frame of a fling is a hitch source on feed sites.
// Cache the range per scroller, refresh at most twice a second, and
// immediately when the position runs past the cached end (infinite feed).
var now=Date.now();
if(n!==maxEl||now-maxAt>500||y>maxVal){maxEl=n;maxAt=now;maxVal=Math.max(0,n.scrollHeight-n.clientHeight)}
if(maxVal>40){
var max=Math.max(1,maxVal);
var dy=n===prevEl?(y-prevY):0;
prevEl=n;prevY=y;
if(Math.abs(dy)>0.5){try{__emberScroll.scroll(y,dy,Math.max(0,Math.min(1,y/max)))}catch(_){}}
}
}
});
},{capture:true,passive:true});
if(!isTop)return;
// ---- bottom-edge color sampling ------------------------------------------
var lc='',qt=0;
function opaqueBg(c){if(!c||c==='transparent')return false;var m=c.match(/rgba?\(\s*\d+\s*,\s*\d+\s*,\s*\d+(?:\s*,\s*([0-9.]+))?\s*\)/);return m?(m[1]===undefined||parseFloat(m[1])>=0.85):true}
function sampleBottomColor(){var el=document.elementFromPoint&&document.elementFromPoint(innerWidth*.5,innerHeight-6);
while(el&&el.nodeType===1){var bg=getComputedStyle(el).backgroundColor;if(opaqueBg(bg))return bg;el=el.parentElement}
var b=document.body&&getComputedStyle(document.body).backgroundColor;if(opaqueBg(b))return b;
var d=document.documentElement&&getComputedStyle(document.documentElement).backgroundColor;return opaqueBg(d)?d:''}
function reportColor(){qt=0;var c=sampleBottomColor();if(c&&c!==lc){lc=c;try{__emberScroll.barColor&&__emberScroll.barColor(c)}catch(_){}}}
function soon(d){if(!qt&&!document.hidden)qt=setTimeout(reportColor,d||400)}
addEventListener('DOMContentLoaded',function(){soon(250)});
addEventListener('load',function(){soon(200)});
addEventListener('resize',function(){soon(300)});
})();
