//! JNI bridge between Ember (Kotlin) and Brave's adblock-rust engine.
//! Kotlin side: app.ember.browser.adblock.AdblockNative
//!
//! Engines are passed to Kotlin as opaque `jlong` handles (Box<Engine> pointers).

use std::collections::HashSet;
use std::panic::{catch_unwind, AssertUnwindSafe};

use adblock::lists::{FilterSet, ParseOptions};
use adblock::resources::{PermissionMask, Resource};
use adblock::request::Request;
use adblock::Engine;
use jni::objects::{JBooleanArray, JByteArray, JClass, JObjectArray, JString};
use jni::sys::{jint, jlong, jstring};
use jni::JNIEnv;

/// PermissionMask bit for uBlock Origin's own lists (matches tools/gen-resources.mjs).
const TRUSTED: u8 = 1;

// The engine is used from several threads at once (read only), so it must be Sync.
const _: fn() = || {
    fn assert_sync<T: Sync + Send>() {}
    assert_sync::<Engine>();
};

fn engine<'a>(h: jlong) -> Option<&'a Engine> {
    if h == 0 {
        None
    } else {
        Some(unsafe { &*(h as *const Engine) })
    }
}

fn jstr(env: &mut JNIEnv, s: &JString) -> String {
    if s.is_null() {
        return String::new();
    }
    match env.get_string(s) {
        Ok(val) => val.into(),
        Err(_) => {
            let _ = env.exception_clear();
            String::new()
        }
    }
}

fn jstr_array(env: &mut JNIEnv, arr: &JObjectArray) -> Vec<String> {
    if arr.is_null() {
        return Vec::new();
    }
    let len = match env.get_array_length(arr) {
        Ok(l) => l.max(0),
        Err(_) => {
            let _ = env.exception_clear();
            return Vec::new();
        }
    };
    let mut out = Vec::with_capacity(len as usize);
    for i in 0..len {
        match env.get_object_array_element(arr, i) {
            Ok(obj) => {
                let js = JString::from(obj);
                out.push(jstr(env, &js));
                let _ = env.delete_local_ref(js);
            }
            Err(_) => {
                let _ = env.exception_clear();
            }
        }
    }
    out
}

fn new_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    match env.new_string(s) {
        Ok(val) => val.into_raw(),
        Err(_) => {
            let _ = env.exception_clear();
            std::ptr::null_mut()
        }
    }
}

/// Build an engine from the text of several filter lists. `trusted[i]` marks lists from uBlock
/// Origin itself, which may use uBO's "trusted-*" scriptlets (as in uBO).
#[no_mangle]
pub extern "system" fn Java_app_ember_browser_adblock_AdblockNative_createFromLists(
    mut env: JNIEnv,
    _c: JClass,
    lists: JObjectArray,
    trusted: JBooleanArray,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        let lists = jstr_array(&mut env, &lists);
        let mut flags = vec![0u8; lists.len()];
        if !trusted.is_null() {
            let t_len = match env.get_array_length(&trusted) {
                Ok(l) => l.max(0) as usize,
                Err(_) => {
                    let _ = env.exception_clear();
                    0
                }
            };
            let n = flags.len().min(t_len);
            if n > 0 && env.get_boolean_array_region(&trusted, 0, &mut flags[..n]).is_err() {
                let _ = env.exception_clear();
                flags[..n].fill(0);
            }
        }
        let mut fs = FilterSet::new(false);
        for (i, l) in lists.into_iter().enumerate() {
            let mut opts = ParseOptions::default();
            if flags.get(i).copied().unwrap_or(0) != 0 {
                opts.permissions = PermissionMask::from_bits(TRUSTED);
            }
            fs.add_filter_list(l, opts);
        }
        Box::into_raw(Box::new(Engine::new_with_filter_set(fs))) as jlong
    }))
    .unwrap_or(0)
}

/// Load scriptlet / redirect resources (JSON array of adblock `Resource`s). Must be called before
/// the engine is shared with other threads: it mutates the engine. Returns the resource count.
#[no_mangle]
pub extern "system" fn Java_app_ember_browser_adblock_AdblockNative_useResources(
    mut env: JNIEnv,
    _c: JClass,
    h: jlong,
    json: JString,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if h == 0 {
            return -1;
        }
        let json = jstr(&mut env, &json);
        let Ok(res) = serde_json::from_str::<Vec<Resource>>(&json) else {
            return -1;
        };
        let n = res.len() as jint;
        let e = unsafe { &mut *(h as *mut Engine) };
        e.use_resources(res);
        n
    }))
    .unwrap_or(-1)
}

/// Load an engine from bytes produced by `serialize`. Returns 0 on failure.
#[no_mangle]
pub extern "system" fn Java_app_ember_browser_adblock_AdblockNative_deserialize(
    mut env: JNIEnv,
    _c: JClass,
    data: JByteArray,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        if data.is_null() {
            return 0;
        }
        let bytes = match env.convert_byte_array(&data) {
            Ok(b) => b,
            Err(_) => {
                let _ = env.exception_clear();
                return 0;
            }
        };
        let mut e = Engine::new_with_filter_set(FilterSet::new(false));
        match e.deserialize(&bytes) {
            Ok(()) => Box::into_raw(Box::new(e)) as jlong,
            Err(_) => 0,
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_ember_browser_adblock_AdblockNative_serialize<'a>(
    mut env: JNIEnv<'a>,
    _c: JClass,
    h: jlong,
) -> JByteArray<'a> {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(e) = engine(h) else {
            return JByteArray::default();
        };
        let data = e.serialize();
        match env.byte_array_from_slice(&data) {
            Ok(arr) => arr,
            Err(_) => {
                let _ = env.exception_clear();
                JByteArray::default()
            }
        }
    }))
    .unwrap_or_else(|_| JByteArray::default())
}

#[no_mangle]
pub extern "system" fn Java_app_ember_browser_adblock_AdblockNative_destroy(
    _env: JNIEnv,
    _c: JClass,
    h: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if h != 0 {
            unsafe { drop(Box::from_raw(h as *mut Engine)) };
        }
    }));
}

/// Network check. Returns null = allow (nothing matched), "@@" = allow (an exception
/// rule matched — the popup check needs to tell this from "nothing matched", so a
/// $popup exception can overrule a plain domain block), "" = block, or a `data:` URL
/// to serve instead (a `$redirect=` stub such as noop.js, so pages that expect the
/// script don't break).
#[no_mangle]
pub extern "system" fn Java_app_ember_browser_adblock_AdblockNative_check(
    mut env: JNIEnv,
    _c: JClass,
    h: jlong,
    url: JString,
    source: JString,
    rtype: JString,
    method: JString,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(e) = engine(h) else { return std::ptr::null_mut() };
        let url = jstr(&mut env, &url);
        let source = jstr(&mut env, &source);
        let rtype = jstr(&mut env, &rtype);
        let method = jstr(&mut env, &method);
        let m = if method.is_empty() { "GET" } else { method.as_str() };
        let Ok(req) = Request::new(&url, &source, &rtype, m) else {
            return std::ptr::null_mut();
        };
        let r = e.check_network_request(&req);
        if r.exception.is_some() {
            return new_jstring(&mut env, "@@");
        }
        if let Some(redirect) = r.redirect {
            return new_jstring(&mut env, &redirect);
        }
        if r.filter.is_some() {
            return new_jstring(&mut env, "");
        }
        std::ptr::null_mut()
    }))
    .unwrap_or(std::ptr::null_mut())
}

/// Cosmetic resources for a page URL as JSON:
/// {"hide":[...], "exceptions":[...], "generichide":bool, "script":"..."}
#[no_mangle]
pub extern "system" fn Java_app_ember_browser_adblock_AdblockNative_cosmetic(
    mut env: JNIEnv,
    _c: JClass,
    h: jlong,
    url: JString,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(e) = engine(h) else {
            return new_jstring(&mut env, "{}");
        };
        let url = jstr(&mut env, &url);
        let r = e.url_cosmetic_resources(&url);
        let json = serde_json::json!({
            "hide": r.hide_selectors,
            "exceptions": r.exceptions,
            "generichide": r.generichide,
            "script": r.injected_script,
            "procedural": r.procedural_actions,
        });
        new_jstring(&mut env, &json.to_string())
    }))
    .unwrap_or(std::ptr::null_mut())
}

/// Generic hide selectors for the classes / ids seen on a page. Returns a JSON array.
#[no_mangle]
pub extern "system" fn Java_app_ember_browser_adblock_AdblockNative_hiddenClassIdSelectors(
    mut env: JNIEnv,
    _c: JClass,
    h: jlong,
    classes: JObjectArray,
    ids: JObjectArray,
    exceptions: JObjectArray,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(e) = engine(h) else {
            return new_jstring(&mut env, "[]");
        };
        let classes = jstr_array(&mut env, &classes);
        let ids = jstr_array(&mut env, &ids);
        let exceptions: HashSet<String> = jstr_array(&mut env, &exceptions).into_iter().collect();
        let sel = e.hidden_class_id_selectors(&classes, &ids, &exceptions);
        new_jstring(&mut env, &serde_json::to_string(&sel).unwrap_or_else(|_| "[]".into()))
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn engine_with(lists: &[(&str, bool)]) -> Engine {
        let mut fs = FilterSet::new(false);
        for (l, trusted) in lists {
            let mut o = ParseOptions::default();
            if *trusted {
                o.permissions = PermissionMask::from_bits(TRUSTED);
            }
            fs.add_filter_list(l.to_string(), o);
        }
        let mut e = Engine::new_with_filter_set(fs);
        let json = std::fs::read_to_string("../../app/src/main/assets/adblock-resources.json").unwrap();
        e.use_resources(serde_json::from_str::<Vec<Resource>>(&json).unwrap());
        e
    }

    #[test]
    fn scriptlets_and_redirects() {
        let e = engine_with(&[
            ("example.com##+js(set-constant, adsAllowed, true)\n||ads.example^$script,redirect=noop.js", false),
            ("trusted.com##+js(trusted-set-constant, a, '{\"b\":1}')", true),
            ("untrusted.com##+js(trusted-set-constant, a, 1)", false),
        ]);
        let s = e.url_cosmetic_resources("https://example.com/").injected_script;
        assert!(s.contains("adsAllowed"), "set-constant missing: {}", &s[..s.len().min(200)]);
        assert!(s.contains("function safeSelf"), "dependencies missing");
        assert!(e.url_cosmetic_resources("https://trusted.com/").injected_script.contains("trustedSetConstant"));
        assert!(e.url_cosmetic_resources("https://untrusted.com/").injected_script.is_empty());
        let req = Request::new("https://ads.example/x.js", "https://example.com/", "script", "GET").unwrap();
        let r = e.check_network_request(&req);
        assert!(r.redirect.unwrap().starts_with("data:application/javascript;base64,"));
    }

    #[test]
    fn method_matching() {
        let m_engine = engine_with(&[("||track.example/hit$xmlhttprequest,method=post", false)]);
        let post = Request::new("https://track.example/hit", "https://example.com/", "xmlhttprequest", "POST").unwrap();
        let get = Request::new("https://track.example/hit", "https://example.com/", "xmlhttprequest", "GET").unwrap();
        assert!(m_engine.check_network_request(&post).filter.is_some());
        assert!(m_engine.check_network_request(&get).filter.is_none());
    }

    #[test]
    fn popup_rules_need_document_rewrite() {
        // adblock-rust discards $popup/$popunder: they match nothing, any type.
        // The Kotlin side rewrites them to $document into a second engine, so
        // that form must match a "document" request, exceptions included.
        let e = engine_with(&[(
            "||pop.example^$popup\n||under.example^$popunder\n||doc.example^$document\n\
             ||plain.example^\n||other.example^$other\n@@||doc.example/ok^$document",
            false,
        )]);
        let check = |url: &str| {
            let req = Request::new(url, "https://site.example/", "document", "GET").unwrap();
            e.check_network_request(&req)
        };
        assert!(check("https://pop.example/").filter.is_none(), "$popup must be dead in adblock-rust");
        assert!(check("https://under.example/").filter.is_none(), "$popunder must be dead in adblock-rust");
        assert!(check("https://doc.example/").filter.is_some(), "$document rewrite must match");
        assert!(check("https://plain.example/").filter.is_some(), "plain domain rule must match document");
        assert!(check("https://other.example/").filter.is_none(), "$other must not match document");
        assert!(check("https://doc.example/ok").exception.is_some(), "$document exception must surface");
    }

    #[test]
    fn nexdrive_nowoif_scriptlet_emitted() {
        let e = engine_with(&[("nexdrive.*,vegamovies3.org##+js(nowoif)", true)]);
        let s = e.url_cosmetic_resources("https://nexdrive.love/genxfm669816440745860/").injected_script;
        assert!(s.contains("noWindowOpenIf"), "nowoif missing on nexdrive.love: {}", &s[..s.len().min(200)]);
        assert!(s.contains("proxyApplyFn"), "proxy-apply.fn dep missing");
    }

    #[test]
    fn document_and_popup_domain_matching() {
        let e = engine_with(&[
            ("||bad-doc.example^$document\n||bad-all.example^$all\n||adnet.example^", false),
        ]);
        let doc = Request::new("https://bad-doc.example/x", "https://movie.example/", "document", "GET").unwrap();
        let all_doc = Request::new("https://bad-all.example/x", "https://movie.example/", "document", "GET").unwrap();
        let ad_other = Request::new("https://adnet.example/pop", "https://movie.example/", "other", "GET").unwrap();
        let clean = Request::new("https://legit.example/page", "https://movie.example/", "other", "GET").unwrap();
        let doc_only_as_script = Request::new("https://bad-doc.example/a.js", "https://movie.example/", "script", "GET").unwrap();
        assert!(e.check_network_request(&doc).filter.is_some());
        assert!(e.check_network_request(&all_doc).filter.is_some());
        assert!(e.check_network_request(&ad_other).filter.is_some());
        assert!(e.check_network_request(&clean).filter.is_none());
        assert!(e.check_network_request(&doc_only_as_script).filter.is_none());
    }

    #[test]
    fn engine_roundtrip_keeps_working_after_resources() {
        let e = engine_with(&[("||tracker.test^", false)]);
        let bytes = e.serialize();
        let mut e2 = Engine::new_with_filter_set(FilterSet::new(false));
        e2.deserialize(&bytes).unwrap();
        let req = Request::new("https://tracker.test/a.js", "https://site.test/", "script", "GET").unwrap();
        assert!(e2.check_network_request(&req).filter.is_some());
    }

    #[test]
    fn unrolled_galaksion_regex_matches_extensionless_scripts() {
        // uBO's `!#if env_safari` equivalent (no lookaheads, supported by adblock-rust's regex crate).
        let rule218 = r#"/^https?:\/\/[a-z]?[a-z]?\.?[a-z][a-z][a-z][a-z][a-z][a-z]?[a-z]?[a-z]?[a-z]?[a-z]?[a-z]?[a-z]?[a-z]?[a-z]?[a-z]?[a-z]?\.[a-z][a-z][a-z][a-z]?[a-z]?[a-z]?[a-z]?\/[fgprst][0-9A-Za-z][0-9A-Za-z][0-9A-Za-z][0-9A-Za-z][0-9A-Za-z][0-9A-Za-z][0-9A-Za-z][0-9A-Za-z][0-9A-Za-z][0-9A-Za-z]+\/[0-9][0-9][0-9][0-9]?[0-9]?[0-9]?\??[&=0-9A-Z_a-z-]*$/$script,3p,match-case,important"#;
        let e = engine_with(&[(rule218, true)]);
        let ad1 = Request::new("https://dc.regraspduns.com/rrGgpR0E0Woqb/154438", "https://nexdrive.love/", "script", "GET").unwrap();
        let ad2 = Request::new("https://vy.vetoersegues.com/rnMuEQWGM8GWJL1ma/133176", "https://dotmovies.pics/", "script", "GET").unwrap();
        let cdn = Request::new("https://cdn.jsdelivr.net/npm/vue@3/dist/vue.global.js", "https://example.com/", "script", "GET").unwrap();
        assert!(e.check_network_request(&ad1).filter.is_some());
        assert!(e.check_network_request(&ad2).filter.is_some());
        assert!(e.check_network_request(&cdn).filter.is_none());
    }
}
