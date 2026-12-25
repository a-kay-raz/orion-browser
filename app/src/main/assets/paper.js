// Paper theme for websites: every page printed on cream paper in black ink (like an e-reader's
// paper mode). Pictures and videos keep their colours. Uses a constructed stylesheet, which a
// site's Content-Security-Policy can't refuse.
(function(){
  if (location.protocol === 'file:' || window.__emberPaper) return;
  try { Object.defineProperty(window, '__emberPaper', { value: 1 }); } catch (e) { window.__emberPaper = 1; }
  var CSS = 'html{background:#F1E6CC!important;color-scheme:light!important}' +
    '*,*::before,*::after{color:#111!important;background-color:#F1E6CC!important;background-image:none!important;text-shadow:none!important;box-shadow:none!important}' +
    // highlighted text (<mark>) reads as warm sepia highlighter instead of harsh dark-mode blue gradients
    'mark,mark *{background-color:#E5D3A3!important;background-image:none!important;color:#111!important;border-radius:3px!important}' +
    // icons drawn as a colour through a CSS mask stay as black ink (skip icon fonts so they don't turn into solid boxes)
    'span:empty[style*="mask"],[class*="icon" i]:empty[style*="mask"],[class*="icon" i][style*="mask-image"]{background-color:#111!important}' +
    // a book's typeface for reading prose (leave icon fonts, UI spans, and code untouched)
    'body,p,li,dd,dt,td,th,blockquote,figcaption,h1,h2,h3,h4,h5,h6,label,input,textarea' +
    '{font-family:"Noto Serif",Georgia,"Droid Serif",serif!important}' +
    'h1,h2,h3,h4{letter-spacing:-.01em!important}' +
    'p,li,dd{line-height:1.6!important}' +
    'code,pre,kbd,samp,tt,code *,pre *{font-family:ui-monospace,"Roboto Mono",monospace!important}' +
    'p a,li a,td a,dd a{text-decoration:underline!important;text-decoration-color:rgba(0,0,0,.35)!important}' +
    'img,video,canvas,picture,iframe,embed,object{background-color:transparent!important}' +
    'svg,svg *{background-color:transparent!important}' +
    'input,textarea,select,button{background-color:#E9DCC0!important}' +
    '::selection{background:#D8C39A!important;color:#000!important}';
  function add(){
    try { var s = new CSSStyleSheet(); s.replaceSync(CSS);
      document.adoptedStyleSheets = document.adoptedStyleSheets.concat([s]); }
    catch(e){ var st = document.createElement('style'); st.textContent = CSS; (document.head || document.documentElement).appendChild(st); }
  }
  if (document.documentElement) add(); else document.addEventListener('readystatechange', add, {once: true});
})();
