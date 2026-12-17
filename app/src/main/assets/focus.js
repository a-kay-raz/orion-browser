// Orion focus helper (runs inside the page-script wrapper, see PageScripts.kt).
// A page that puts the cursor in a box by itself (autofocus, a script's focus()) doesn't pop the
// keyboard up, as in Chrome: WebView otherwise opens it on every such page once you've typed
// anywhere (a site's search box came back after every search and every page). The box keeps the
// cursor (inputmode=none); touch it and the keyboard comes as usual. Once you've touched or typed
// on the page, focus is left alone.
(function(){var acted=false,quiet=null;
function editable(t){return !!t&&(t.isContentEditable||t.tagName==='TEXTAREA'||(t.tagName==='INPUT'&&!/^(button|submit|reset|checkbox|radio|range|color|file|image|hidden)$/i.test(t.type||'')))}
function loud(){var q=quiet;if(!q)return;quiet=null;if(q.__oim==null)q.removeAttribute('inputmode');else q.setAttribute('inputmode',q.__oim)}
addEventListener('pointerdown',function(e){acted=true;if(quiet&&(e.target===quiet||quiet.contains(e.target)))loud()},true);
addEventListener('keydown',function(){acted=true},true);
addEventListener('focusin',function(e){var t=e.target;if(acted||!editable(t)||t.getAttribute('inputmode')==='none')return;
loud();t.__oim=t.getAttribute('inputmode');t.setAttribute('inputmode','none');quiet=t},true);
addEventListener('focusout',function(e){if(e.target===quiet)loud()},true);
})();
