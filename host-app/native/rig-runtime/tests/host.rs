use phub_rig_runtime::{phub_task_call, phub_task_free};
use serde_json::{Value, json};
use std::ffi::CStr;

fn core(op: &str, mut req: Value) -> Value {
    req["cmd"] = json!("hostCore");
    req["op"] = json!(op);
    let buf = serde_json::to_vec(&req).unwrap();
    unsafe {
        let ptr = phub_task_call(buf.as_ptr(), buf.len());
        assert!(!ptr.is_null());
        let reply = serde_json::from_slice(CStr::from_ptr(ptr).to_bytes()).unwrap();
        phub_task_free(ptr);
        reply
    }
}
const ID: &str = "ff391f09-2ab1-4623-84a0-66fa45aa920c";

#[test]
fn grants_keep_password_exact_and_never_echo_on_failure() {
    let req = core(
        "grant",
        json!({"action":"password","email":" a@b.com ","password":" p "}),
    );
    assert_eq!(req["path"], "auth/v1/token?grant_type=password");
    assert_eq!(req["body"], json!({"email":"a@b.com","password":" p "}));
    assert_eq!(
        core(
            "grant",
            json!({"action":"recover","email":"a@b.com","password":"secret"})
        )["body"],
        json!({"email":"a@b.com"})
    );
    assert_eq!(
        core("grant", json!({"action":"bad","password":"secret"})),
        json!({"ok":false,"error":"invalid"})
    );
}
#[test]
fn rotation_preserves_identity_and_rejects_invalid_tokens() {
    let mut input = json!({"now":10,"response":{"access_token":"a","refresh_token":"b","expires_in":100,"user":{"id":ID,"user_metadata":{"name":" Bob "}}}});
    let previous = core("session", input.clone());
    assert_eq!(previous["name"], "Bob");
    assert_eq!(previous["expiry"], 110);
    input["previous"] = previous;
    input["response"]["user"] = Value::Null;
    assert_eq!(core("session", input.clone())["id"], ID);
    input["response"]["user"] = json!({"id":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"});
    assert_eq!(core("session", input.clone())["ok"], false);
    input["response"]["user"] = Value::Null;
    input["response"]["access_token"] = json!("x\r\ny");
    assert_eq!(core("session", input)["ok"], false);
}
#[test]
fn refresh_once_even_after_concurrent_rotation() {
    for (expiry, force, rotated, refresh) in [
        (160, false, false, true),
        (161, false, false, false),
        (161, true, false, true),
        (161, true, true, false),
    ] {
        assert_eq!(
            core(
                "refresh",
                json!({"expiry":expiry,"now":100,"force":force,"rotated":rotated})
            )["refresh"],
            refresh
        );
    }
    for (status, code) in [
        (401, "unauthorized"),
        (429, "rate_limited"),
        (500, "failed"),
    ] {
        assert_eq!(core("authStatus", json!({"status":status}))["code"], code);
    }
}
#[test]
fn bounded_catalog_for_public_and_owner() {
    let page = |next: Value, seen: Value, private: bool| {
        core(
            "catalog",
            json!({"next":next,"visited":seen,"private":private,"count":50}),
        )
    };
    assert_eq!(page(json!("a"), json!([]), false)["cursor"], "a");
    assert_eq!(page(json!("a"), json!(["a"]), false)["ok"], false);
    assert_eq!(page(json!("a"), json!([]), true)["ok"], false);
    assert_eq!(page(json!(ID), json!([]), true)["cursor"], ID);
    assert_eq!(page(json!("a"), json!(vec!["b"; 99]), false)["ok"], false);
    assert_eq!(page(Value::Null, json!([]), false)["ok"], true);
}
#[test]
fn replay_only_exports_public_turns() {
    let mut req = json!({"turns":["first","last"],"result":"won","step":9,"evidence":[0,0,2],"private":"secret"});
    let reply = core("replay", req.clone());
    assert_eq!(reply["step"], 2);
    assert_eq!(reply["text"], "won");
    assert_eq!(reply["evidence"], json!([0]));
    req["full"] = json!(true);
    assert_eq!(
        core("replay", req)["text"],
        "第 1 步\nfirst\n第 2 步\nlast\nwon"
    );
}

#[test]
fn replay_archive_only_reads_public_captions() {
    let raw = json!({"events":[[{"line":"start","hidden":"secret","highlight":true}],[{"summary":"end"}]],"outcome":{"label":"won","key":"secret"},"step":0});
    let page = core("replay", raw);
    assert_eq!(page["text"], "start");
    assert_eq!(page["evidence"], json!([0]));
    assert!(!page.to_string().contains("secret"));
}

#[test]
fn market_copy_requires_the_current_verified_revision() {
    for (valid, key, digest, installed) in [
        (true, "k", "d", true),
        (true, "other", "d", false),
        (true, "k", "old", false),
        (false, "k", "d", false),
    ] {
        let state = core(
            "copy",
            json!({"valid":valid,"key":key,"digest":digest,"wantedKey":"k","wantedDigest":"d"}),
        );
        assert_eq!(state["installed"], installed);
    }
    assert_eq!(
        core("copy", json!({"valid":true,"key":"","wantedKey":""}))["installed"],
        false
    );
    assert_eq!(
        core(
            "copy",
            json!({"valid":true,"key":"release","wantedKey":"release","digest":"build","wantedDigest":"build","private":true})
        )["installed"],
        false
    );
}

#[test]
fn role_memory_commit_checks_owner_scoped_snapshot_and_validates_replacement() {
    let mut v = json!({"memory":"id","expectedText":"old","expectedApproval":true,
        "current":{"id":"id","text":"old","approved":true},"approved":true,"text":" new "});
    assert_eq!(
        core("memoryCommit", v.clone())["value"],
        json!({"text":"new","approved":true})
    );
    v["current"]["id"] = json!("other");
    assert_eq!(core("memoryCommit", v.clone())["conflict"], true);
    v["current"]["id"] = json!("id");
    v["current"]["approved"] = json!(false);
    assert_eq!(core("memoryCommit", v.clone())["conflict"], true);
    v["current"]["approved"] = json!(true);
    v["text"] = json!(" ");
    assert_eq!(core("memoryCommit", v.clone())["ok"], false);
    v["delete"] = json!(true);
    assert_eq!(
        core("memoryCommit", v.clone()),
        json!({"ok":true,"delete":true})
    );
    v["current"]["text"] = json!("replaced");
    assert_eq!(core("memoryCommit", v)["conflict"], true);
}

#[test]
fn market_role_install_keeps_only_user_changes_and_ignores_remote_overrides() {
    let mut input = json!({"card":{"name":"New","greeting":"hello","persona":"","description":"base","scenarioEdit":"remote"},
        "previous":{"name":"Old","greeting":"custom","promptEdit":"mine","scenarioEdit":"local"},
        "baseline":{"name":"Old","greeting":"original"}});
    let saved = core("roleInstall", input.clone());
    assert_eq!(saved["name"], "New");
    assert_eq!(saved["greeting"], "custom");
    assert_eq!(saved["original"], "base");
    assert_eq!(saved["persona"], "mine");
    assert_eq!(saved["scenarioEdit"], "local");
    input["previous"] = Value::Null;
    let fresh = core("roleInstall", input);
    assert_eq!(fresh["scenarioEdit"], "");
    assert_eq!(fresh["persona"], "base");
    assert_eq!(fresh["greeting"], "hello");
}

#[test]
fn role_store_uses_editor_limits_defaults_and_removal_policy() {
    let mut request = json!({"name":" Ada ","prompt":"changed","original":"base","greeting":" hi ","scenario":"scene","originalScenario":"scene"});
    let edit = core("roleSave", request.clone());
    assert_eq!(edit["name"], "Ada");
    assert_eq!(edit["scenarioEdit"], "");
    assert_eq!(edit["promptEdit"], "changed");
    let mut blank = request.clone();
    blank["original"] = json!("");
    blank["prompt"] = json!(" \t ");
    assert_eq!(core("roleSave", blank)["ok"], false);
    request["name"] = json!("a\nb");
    assert_eq!(core("roleSave", request)["ok"], false);
    for (id, reset, retain) in [
        ("market", false, true),
        ("market", true, false),
        ("local:1", false, false),
    ] {
        assert_eq!(
            core("roleRemove", json!({"id":id,"reset":reset}))["retain"],
            retain
        );
    }
    assert_eq!(core("roleRemove", json!({"id":"market"}))["ok"], false);
}

#[test]
fn model_catalog_rejects_disabled_and_non_chat_defaults_before_stable_ranking() {
    let reply = core(
        "chatModels",
        json!({"rows":[
            {"type":"tts","model_id":"voice","tags":["recommended"]},
            {"type":"chat","model_id":"gone","enabled":false},
            {"type":"chat","model_id":"a","display_name":" A "},
            {"type":"chat","model_id":"b"},
            {"type":"vision","model_id":"b","display_name":" Photo ","tags":["recommended"]},
            {"type":"vision","model_id":"c","display_name":" "},
            {"type":"chat","model_id":"bad\nmodel"},
            {"type":"chat","model_id":"z".repeat(513)}
        ]}),
    );
    assert_eq!(
        reply["models"],
        json!([{"id":"b","label":"Photo"},{"id":"a","label":"A"},{"id":"c","label":"c"}])
    );
    assert_eq!(reply["default"], "b");
    assert_eq!(core("chatModels", json!({"rows":[]}))["models"], json!([]));
}

#[test]
fn model_access_is_bound_to_the_current_role_engine_and_session() {
    let mut req = json!({"role":"public","requested":"cloud","engine":"cloud","signedIn":true,
        "refresh":true,"model":" selected "});
    let read = |v: &Value| core("modelAccess", v.clone());
    assert_eq!(read(&req)["source"], "cloud");
    assert_eq!(read(&req)["refresh"], true);
    assert_eq!(read(&req)["model"], "selected");
    req["signedIn"] = json!(false);
    assert_eq!(read(&req)["deny"], "unauthorized");
    req["signedIn"] = json!(true);
    req["role"] = json!("local:test");
    assert_eq!(read(&req)["deny"], "unauthorized");
    req["engine"] = json!("custom");
    assert_eq!(read(&req)["deny"], "cancelled");
    req["requested"] = json!("custom");
    assert_eq!(
        read(&req),
        json!({"ok":true,"source":"custom","refresh":false})
    );
    req["engine"] = json!("local");
    req["requested"] = json!("local");
    assert_eq!(read(&req)["source"], "local");
    assert_eq!(read(&req)["refresh"], false);
    req["engine"] = json!("other");
    req["requested"] = json!("other");
    assert_eq!(read(&req)["deny"], "invalid");
}

#[test]
fn session_machine_retries_once_and_never_replays_rejected_refresh_or_mail() {
    let flow = |v| core("sessionStep", v);
    assert_eq!(
        flow(json!({"phase":"read","expiry":160,"now":100}))["next"],
        "refresh"
    );
    assert_eq!(
        flow(json!({"phase":"read","expiry":161,"now":100}))["next"],
        "use"
    );
    for (rotated, inflight, next) in [
        (false, false, "refresh"),
        (false, true, "join"),
        (true, false, "use"),
    ] {
        assert_eq!(
            flow(
                json!({"phase":"read","expiry":300,"now":100,"rejected":true,"rotated":rotated,"inflight":inflight})
            )["next"],
            next
        );
    }
    for (status, attempt, next) in [
        (401, 0, "refresh"),
        (401, 1, "fail"),
        (403, 0, "fail"),
        (429, 0, "fail"),
        (200, 0, "accept"),
    ] {
        assert_eq!(
            flow(json!({"phase":"authorized","status":status,"attempt":attempt}))["next"],
            next
        );
    }
    for (grant, status, next) in [
        ("password", 200, "persist"),
        ("signup", 200, "discard"),
        ("recover", 200, "discard"),
        ("refresh_token", 401, "clear"),
        ("refresh_token", 429, "fail"),
        ("password", 401, "fail"),
    ] {
        assert_eq!(
            flow(json!({"phase":"exchange","grant":grant,"status":status}))["next"],
            next
        );
    }
    assert_eq!(
        flow(json!({"phase":"exchange","grant":"refresh_token","status":401,"stale":true}))["next"],
        "cancel"
    );
    assert_eq!(
        flow(json!({"phase":"exchange","grant":"other","status":200}))["ok"],
        false
    );
}

#[test]
fn market_paths_bound_cursors_and_separate_owner_credentials() {
    let id = "11111111-1111-4111-8111-111111111111";
    assert_eq!(
        core("marketRequest", json!({"private":false,"cursor":"a&b+c /"}))["path"],
        "/api/host/market?limit=50&cursor=a%26b%2Bc%20%2F"
    );
    assert_eq!(
        core("marketRequest", json!({"private":true,"cursor":id}))["path"],
        format!("/api/host/market/private?limit=50&after={id}")
    );
    for cursor in ["not-an-id", "../", ""] {
        assert_eq!(
            core("marketRequest", json!({"private":true,"cursor":cursor}))["ok"],
            false
        );
    }
    let item = json!({"id":id,"name":" Test ","private":true,"buildId":id,"releaseId":id,"description":"x".repeat(1150)});
    let rows = core("marketItems", json!({"apps":[item,{"id":"evil"}]}));
    let list = rows["apps"].as_array().unwrap();
    assert_eq!(list.len(), 1);
    assert_eq!(list[0]["name"], "Test");
    assert_eq!(list[0]["description"].as_str().unwrap().len(), 1024);
    assert!(list[0]["private"].is_null());
    assert_eq!(
        core("marketItems", json!({"apps":vec![item;51]}))["ok"],
        false
    );
}

#[test]
fn download_commit_replaces_only_the_expected_revision() {
    let old = json!({"appId":"a","releaseId":"1","buildId":"r","directory":"a/1/r","verifiedAt":5});
    let other =
        json!({"appId":"b","releaseId":"1","buildId":"r","directory":"b/1/r","verifiedAt":2});
    let new = json!({"appId":"a","releaseId":"2","buildId":"s","directory":"a/2/s","verifiedAt":9});
    let mut request = json!({"index":{"downloads":[old,other]},"expected":old,"record":new});
    let commit = core("downloadCommit", request.clone());
    assert_eq!(commit["index"]["downloads"], json!([new, other]));
    request["index"] = commit["index"].clone();
    request["record"] = Value::Null;
    assert_eq!(core("downloadCommit", request.clone())["ok"], false);
    request["expected"] = new.clone();
    assert_eq!(
        core("downloadCommit", request.clone())["index"]["downloads"],
        json!([other])
    );
    request["index"]["downloads"] = json!([new, new]);
    assert_eq!(core("downloadCommit", request)["ok"], false);
}

#[test]
fn replay_actions_distinguish_hidden_visits_from_saved_archives() {
    for (action, done, hidden, ok) in [
        ("hide", false, false, true),
        ("resume", false, false, true),
        ("resume", true, false, false),
        ("replay", true, true, false),
        ("hide", false, true, false),
        ("read", true, true, true),
        ("saveMemory", false, false, false),
        ("delete", false, false, false),
        ("delete", true, true, true),
        ("restore", true, true, true),
        ("restore", false, false, false),
    ] {
        let out = core(
            "replayAction",
            json!({"action":action,"finished":done,"hidden":hidden}),
        );
        assert_eq!(out["ok"], ok, "{action}");
        if ok {
            assert_eq!(out["dropMemory"], false);
        }
    }
    let del = core(
        "replayAction",
        json!({"action":"delete","finished":true,"also":true}),
    );
    assert_eq!(del["dropMemory"], true);
}

#[test]
fn video_job_cannot_cancel_newer_or_unrelated_work() {
    let mut req = json!({"active":true,"id":"media","current":"media","action":"cancel",
        "job":"current","jobId":"current","unified":true,"stage":"prepare"});
    assert_eq!(core("videoJob", req.clone())["allow"], true);
    for (key, value) in [
        ("jobId", json!("old")),
        ("id", json!("other")),
        ("active", json!(false)),
        ("jobId", Value::Null),
        ("action", json!("cancelPrep")),
    ] {
        let mut invalid = req.clone();
        invalid[key] = value;
        assert_eq!(core("videoJob", invalid)["allow"], false);
    }
    req["action"] = json!("cancelPrep");
    req["unified"] = json!(false);
    req["jobId"] = Value::Null;
    assert_eq!(core("videoJob", req.clone())["allow"], true);
    req["stage"] = json!("analysis");
    assert_eq!(core("videoJob", req)["allow"], false);
}

#[test]
fn auth_grants_are_bounded_to_the_selected_permission() {
    let path = |id: &str, scope: &str| {
        core(
            "grantRequest",
            json!({"action":"revoke","appId":id,"permission":scope}),
        )
    };
    assert_eq!(
        core("grantRequest", json!({"action":"read"}))["path"],
        "auth/grants"
    );
    assert_eq!(path(ID, "auth_base")["query"], "");
    assert_eq!(path(ID, "auth_user")["path"], format!("auth/grants/{ID}"));
    assert_eq!(path(ID, "auth_user")["query"], "scope=auth_user");
    assert_eq!(path(ID, "auth_user&scope=auth_base")["error"], "invalid");
    assert_eq!(path("../apps", "auth_base")["error"], "invalid");
}

#[test]
fn video_begin_never_reuses_ai_consent_or_job_ids() {
    let request =
        json!({"id":"v","busy":false,"prepare":false,"analyze":true,"resume":true,"mailbox":false});
    let first = core("videoBegin", request.clone());
    let second = core("videoBegin", request.clone());
    assert_eq!(first["jobId"].as_str().unwrap().len(), 32);
    assert_ne!(first["jobId"], second["jobId"]);
    for k in ["busy", "prepare", "mailbox"] {
        let mut stale = request.clone();
        stale[k] = json!(true);
        assert!(core("videoBegin", stale)["jobId"].is_null());
    }
    let mut combined = request.clone();
    combined["prepare"] = json!(true);
    combined["mailbox"] = json!(true);
    combined["resume"] = json!(false);
    assert_eq!(core("videoBegin", combined.clone())["ok"], true);
    combined["jobId"] = first["jobId"].clone();
    assert_eq!(core("videoBegin", combined)["ok"], false);
    let mut empty = request;
    empty["analyze"] = json!(false);
    assert_eq!(core("videoBegin", empty)["ok"], false);
}

#[test]
fn video_resume_binds_exact_local_plan_and_advances_only_published_tracks() {
    let a = "a".repeat(64);
    let b = "b".repeat(64);
    let raw = format!("1{a}{b}");
    let plan = json!({"sound":true,"plugins":[a,b]});
    let restore = |saved: Value, requested: Value| {
        core("videoRestore", json!({"saved":saved,"requested":requested}))
    };
    assert_eq!(restore(json!(raw), plan.clone())["plan"], plan);
    for saved in [
        json!(format!("1{b}{a}")),
        json!(format!("1{a}{a}")),
        json!(format!("0{a}{b}")),
        json!("1junk"),
        json!({"sound":true,"plugins":[a,b],"cloud":true}),
    ] {
        assert!(restore(saved, plan.clone())["plan"].is_null());
    }
    let advance = |saved: Value, ready: bool, id: &str| {
        core(
            "videoAdvance",
            json!({"saved":saved,"ready":ready,"id":id,"audio":[b]}),
        )
    };
    let scored = advance(plan.clone(), false, "builtin.audio");
    assert_eq!(scored["ready"], true);
    let frames = advance(scored["plan"].clone(), true, &b);
    assert_eq!(frames["plan"], json!({"sound":false,"plugins":[a]}));
    assert!(advance(frames["plan"].clone(), false, &a)["plan"].is_null());
    let reused = json!({"sound":false,"plugins":[a,b],"reuseAudio":true});
    assert_eq!(
        advance(reused.clone(), false, &a)["plan"]["reuseAudio"],
        true
    );
    assert!(
        advance(reused, false, &b)["plan"]
            .get("reuseAudio")
            .is_none()
    );
    assert_eq!(advance(plan, false, "unknown")["ok"], false);
}

#[test]
fn service_release_matches_signed_offer_and_rechecks_admission_before_install() {
    let release = json!({"serviceId":ID,"apiVersion":1,"releaseId":"release","buildId":"build","version":"1.2.3","admission":"public"});
    let mut req = json!({"expected":release,"actual":release,"requested":ID,"range":"^1.0.0","verified":true,"authenticated":true,"state":"active","now":50});
    let check = |v: &Value| core("serviceRelease", v.clone())["code"].clone();
    assert_eq!(check(&req), "ok");
    for key in ["serviceId", "buildId", "releaseId", "version", "apiVersion"] {
        let mut changed = req.clone();
        changed["actual"][key] = json!("changed");
        assert_eq!(check(&changed), "version_mismatch");
    }
    for range in ["1.2.1", "^2.0.0", "~1.1.0", "1.02.3", "*"] {
        req["range"] = json!(range);
        assert_ne!(check(&req), "ok");
    }
    req["range"] = json!("~1.2.1");
    req["actual"]["admission"] = json!("owner-only");
    assert_eq!(check(&req), "permission_denied");
    req["expected"]["admission"] = json!("owner-only");
    assert_eq!(check(&req), "ok");
    for field in ["authenticated", "verified"] {
        req[field] = json!(false);
        assert_eq!(check(&req), "permission_denied");
        req[field] = json!(true);
    }
    req["actual"]["admission"] = json!("allowlist");
    req["expected"]["admission"] = Value::Null;
    assert_eq!(check(&req), "permission_denied");
    req["expected"]["admission"] = json!("allowlist");
    assert_eq!(check(&req), "ok");
    req["installed"] = json!(true);
    req["verified"] = json!(false);
    assert_eq!(check(&req), "permission_denied");
    req["verified"] = json!(true);
    req["actual"]["admission"] = json!("public");
    assert_eq!(check(&req), "permission_denied");
    req["expected"]["admission"] = json!("public");
    req["state"] = json!("revoked");
    assert_eq!(check(&req), "service_revoked");
    req["state"] = json!("active");
    req["until"] = json!(50);
    assert_eq!(check(&req), "policy_expired");
}

#[test]
fn local_video_journal_requires_original_media_and_complete_sample_blocks() {
    let key = "b".repeat(64);
    let journal = json!({"stamp":key,"audioReady":true,"plugins":["a".repeat(64)],"sound":true});
    let restore = |saved: Value| core("videoJournal", json!({"stamp":key,"saved":saved}));
    assert_eq!(restore(journal.clone())["journal"]["audioReady"], true);
    for (name, value) in [
        ("stamp", json!("c".repeat(64))),
        ("destination", json!("cloud")),
        ("sound", json!(false)),
        ("plugins", json!([])),
    ] {
        let mut stale = journal.clone();
        stale[name] = value;
        assert!(restore(stale)["journal"].is_null());
    }
    let track = json!({"source":{"checkpoint":key},"values":vec![0.3;16],"labels":{"15":"last"},"kind":"curve","id":"marker"});
    let sample = |track: &Value| {
        core(
            "videoSamples",
            json!({"track":track,"key":key,"id":"marker","kind":"curve","count":20}),
        )["resume"]
            == true
    };
    assert!(sample(&track));
    for (name, value) in [
        ("source", json!({})),
        ("kind", json!("event")),
        ("id", json!("other")),
        ("labels", json!({"16":"out"})),
        ("values", json!(vec![1.1; 16])),
        ("values", json!(vec![0.0; 15])),
        ("values", json!(vec![0.1; 32])),
    ] {
        let mut stale = track.clone();
        stale[name] = value;
        assert!(!sample(&stale));
    }
}

#[test]
fn cloud_choice_is_shared_by_picker_and_dispatch_and_never_replaces_an_explicit_id() {
    let catalog = core(
        "chatModels",
        json!({"rows":[
          {"type":"chat","model_id":"late","sort_order":30,"tags":["recommended"]},
          {"type":"chat","model_id":"normal","sort_order":1},
          {"type":"vision","model_id":"first","sort_order":5,"tags":["recommended"]},
          {"type":"tts","model_id":"voice","sort_order":0}
        ]}),
    );
    assert_eq!(catalog["default"], "first");
    let ids = json!(["first", "late", "normal"]);
    let choose = |selected: &str, save: bool| {
        core(
            "chatChoice",
            json!({"ids":ids,"model":selected,"save":save}),
        )
    };
    assert_eq!(choose("", false)["model"], "first");
    assert_eq!(choose("", true)["selection"], Value::Null);
    assert_eq!(choose("late", true)["selection"], "late");
    assert_eq!(choose("gone", true)["deny"], "invalid");
    assert_eq!(choose("gone", false)["model"], "gone");
    assert_eq!(
        core("chatChoice", json!({"ids":[],"model":""}))["model"],
        ""
    );
    let req = json!({"role":"role","engine":"cloud","requested":"cloud","signedIn":true,"ids":ids,"model":""});
    assert_eq!(core("modelAccess", req.clone())["model"], "first");
    let mut changed = req;
    changed["ids"] = json!(["new"]);
    assert_eq!(core("modelAccess", changed)["model"], "new");
}

#[test]
fn credentials_have_one_base_and_no_key_in_the_response() {
    for (base, valid) in [
        ("https://example.org/api", true),
        ("https://example.org/api/v1/", true),
        ("https://user@example.org/", false),
        ("http://example.org", false),
        ("https://example.org/?key=q", false),
        ("https://example.org/#part", false),
        ("https://example.org:0", false),
    ] {
        let result = core(
            "cloudCredentials",
            json!({"baseUrl":base,"apiKey":"example-secret"}),
        );
        assert_eq!(result["ok"], valid);
        if valid {
            assert_eq!(result["base"], "https://example.org/api/v1");
        }
        assert!(!result.to_string().contains("example-secret"));
    }
    for key in ["", "a b", "\r\nsecret"] {
        assert_eq!(
            core(
                "cloudCredentials",
                json!({"baseUrl":"https://example.org","apiKey":key})
            )["ok"],
            false
        );
    }
}

#[test]
fn local_model_choice_does_not_replace_an_explicit_missing_weight() {
    let choose = |id: &str, ids: Value| core("localChoice", json!({"model":id,"ids":ids}));
    let installed = json!(["qwen", "mini"]);
    assert_eq!(choose("", installed.clone())["model"], "qwen");
    assert_eq!(choose("mini", installed.clone())["model"], "mini");
    assert_eq!(choose("missing", installed)["deny"], "model_missing");
    assert_eq!(choose("", json!([]))["deny"], "model_missing");
    assert_eq!(choose("../bad", json!(["../bad"]))["deny"], "model_missing");
}

#[test]
fn replay_memory_requires_a_unique_current_binding_and_explicit_approval() {
    let mut v = json!({"title":"试局", "bindings":{"A":{"id":"one","version":"v1"}, "B":"v2"},
        "roles":[{"id":"one","version":"v1","name":"甲"},{"id":"two","seat":"B","version":"v2","name":"乙"}],
        "events":[[{"seat":"A","line":"早"},{"seat":"B","private":"secret"}],{"seat":"A","line":"🌱".repeat(140)}]});
    let page = core("replayMemory", v.clone());
    assert_eq!(
        page["offers"][0]["text"].as_str().unwrap().chars().count(),
        120
    );
    assert_eq!(
        page["offers"][1],
        json!({"seat":"B","name":"乙","text":"在《试局》中，我扮演了 B 席。"})
    );
    assert!(!page.to_string().contains("secret") && page.get("write").is_none());
    v["save"] = json!(true);
    v["seat"] = json!("A");
    v["text"] = json!("  回顾🌱 ");
    assert_eq!(
        core("replayMemory", v.clone())["write"],
        json!({"role":"one","text":"回顾🌱","approved":true})
    );
    for bad in ["", "   ", "a\0b", &"a".repeat(121)] {
        v["text"] = json!(bad);
        assert_ne!(core("replayMemory", v.clone())["ok"], true);
    }
    v["text"] = json!("合法");
    for roles in [
        json!([]),
        json!([{"id":"one","name":"甲","version":"other"}]),
        json!([{"id":"another","name":"甲","version":"v1","seat":"A"}]),
        json!([{"id":"one","name":"甲","version":"v1"},{"id":"one","name":"乙","version":"v1"}]),
    ] {
        v["roles"] = roles;
        assert_ne!(core("replayMemory", v.clone())["ok"], true);
    }
    v["save"] = json!(false);
    v["bindings"] = json!({});
    assert_eq!(core("replayMemory", v)["offers"], json!([]));
}

#[test]
fn replay_seat_binding_requires_matching_version_and_seat() {
    let mut v = json!({"title":"比赛","bindings":{"A":"session"},"roles":[
        {"seat":"B","id":"one","version":"session","name":"甲"}],
        "events":[{"seat":"A","line":"第一次"},{"seat":"A","line":"最后一句"}]});
    assert_eq!(core("replayMemory", v.clone())["offers"], json!([]));
    v["roles"][0]["seat"] = json!("A");
    assert_eq!(
        core("replayMemory", v.clone())["offers"][0]["text"],
        "在《比赛》中，我扮演了 A 席。最后一句"
    );
    v["roles"][0]["version"] = json!("changed");
    assert_eq!(core("replayMemory", v)["offers"], json!([]));
}

#[test]
fn service_plan_uses_numeric_order_and_preserves_explicit_pins() {
    let mut v = json!({"action":"select","versions":["1.10.0","2.1.0","1.9.0"],"range":"^1.0.0"});
    assert_eq!(core("servicePlan", v.clone())["index"], 0);
    v["pinned"] = json!(2);
    assert_eq!(core("servicePlan", v.clone())["index"], 2);
    v["pinned"] = json!(1);
    assert_eq!(core("servicePlan", v.clone())["index"], Value::Null);
    v["pinned"] = Value::Null;
    v["range"] = json!("~1.9.0");
    assert_eq!(core("servicePlan", v.clone())["index"], 2);
    for bad in ["^0.9.2", "1.01.0", "*", "~1.2.3-beta", "^1.2.3 "] {
        v["range"] = json!(bad);
        assert_eq!(core("servicePlan", v.clone())["ok"], false);
    }
}

#[test]
fn service_transaction_never_replaces_or_rolls_back_the_wrong_install() {
    let step =
        |phase: &str, action: &str| core("servicePlan", json!({"phase":phase,"action":action}));
    for (before, action, after) in [
        ("absent", "download", "downloading"),
        ("downloading", "verify", "verifying"),
        ("verifying", "authorize", "authorized"),
        ("authorized", "swap", "swapped"),
        ("swapped", "commit", "installed"),
    ] {
        assert_eq!(step(before, action)["phase"], after);
    }
    for phase in ["absent", "downloading", "verifying", "authorized"] {
        assert_eq!(step(phase, "commit")["ok"], false);
    }
    let rollback = step("swapped", "abort");
    assert_eq!(rollback["restore"], true);
    assert_eq!(rollback["clearGrant"], true);
    assert_eq!(step("installed", "abort")["restore"], false);
    assert_eq!(step("installed", "abort")["clearGrant"], false);
    assert_eq!(step("installed", "abort")["phase"], "installed");
    assert_eq!(step("downloading", "abort")["clearGrant"], false);
    for changed in ["cancelled", "generationChanged", "ownerChanged", "revoked"] {
        let mut v = json!({"phase":"authorized","action":"swap"});
        v[changed] = json!(true);
        assert_eq!(core("servicePlan", v)["ok"], false);
    }
}

#[test]
fn service_manifest_constraints_and_pins_are_enforced_before_io() {
    let mut v = json!({"action":"manifest","keys":["version","files","policy"],"schemaVersion":1,
        "artifactType":"miniservice","version":"1.1.0","apiVersion":1,"androidApi":32,
        "runtime":{"abi":"phub-service-js-v1","minHostServiceProtocol":1,"minAndroidApi":29}});
    assert_eq!(core("servicePlan", v.clone())["code"], "ok");
    v["androidApi"] = json!(28);
    assert_eq!(core("servicePlan", v.clone())["code"], "host_incompatible");
    v["androidApi"] = Value::Null;
    v["keys"][0] = json!("executable");
    assert_eq!(core("servicePlan", v)["code"], "invalid_params");
    let mut v = json!({"action":"resolve","api":1,"range":"^1.0.0","rows":[
        {"release":"old","version":"1.0.0","api":1,"stable":true,"authorized":true},
        {"release":"latest","version":"1.1.0","api":1,"stable":true,"authorized":false}]});
    assert_eq!(core("servicePlan", v.clone())["index"], 0);
    v["active"] = json!("latest");
    assert_eq!(core("servicePlan", v.clone())["deny"], "permission_denied");
    v["active"] = json!("gone");
    assert_eq!(core("servicePlan", v)["conflict"], "version_conflict");
}

#[test]
fn service_rollback_protects_newer_commits_and_recovers_interrupted_swaps() {
    let mut input = json!({"action":"rollback","swapped":true,"target":true,"backup":true,
        "generation":8,"expected":7,"samePath":true,"ownAttempt":false});
    assert_eq!(core("servicePlan", input.clone())["file"], "KEEP_TARGET");
    input["generation"] = json!(7);
    assert_eq!(core("servicePlan", input.clone())["file"], "RESTORE_BACKUP");
    input["swapped"] = json!(false);
    assert_eq!(core("servicePlan", input.clone())["file"], "KEEP_TARGET");
    input["target"] = json!(false);
    assert_eq!(core("servicePlan", input)["file"], "RESTORE_BACKUP");
}

#[test]
fn role_assets_keep_user_changes_and_discard_only_the_unreferenced_package() {
    let mut v = json!({"action":"market","hasModel":true,"custom":true,"incoming":true,"installed":true,"update":true,"changed":true});
    assert_eq!(core("roleAssets", v.clone())["avatar"], "keep");
    v["custom"] = json!(false);
    assert_eq!(core("roleAssets", v.clone())["avatar"], "replace");
    v["changed"] = json!(false);
    assert_eq!(core("roleAssets", v)["ok"], false);
    let create = core(
        "roleAssets",
        json!({"action":"market","hasModel":true,"installed":false,"incoming":true}),
    );
    assert_eq!(create["keepLayout"], false);
    let mut v = json!({"action":"edit","avatar":"replace","hasModel":true,"scale":1.2,"motion":0.5,"live":true});
    let p = core("roleAssets", v.clone());
    assert_eq!(p["releaseOld"], true);
    assert_eq!(p["discardNewOnFailure"], true);
    v["avatar"] = json!("keep");
    assert_eq!(core("roleAssets", v.clone())["releaseOld"], false);
    v["scale"] = json!(2.0);
    assert_eq!(core("roleAssets", v.clone())["ok"], false);
    v["avatar"] = json!("remove");
    assert_eq!(core("roleAssets", v)["discardNewOnFailure"], false);
    assert_eq!(
        core(
            "roleAssets",
            json!({"action":"edit","avatar":"keep","hasModel":false})
        )["ok"],
        false
    );
}

#[test]
fn session_queue_rechecks_generation_and_coalesces_late_responses() {
    let step = |v| core("sessionStep", v)["next"].clone();
    for phase in ["read", "commit", "exchange", "authorized"] {
        for current in ["", "another-login"] {
            assert_eq!(
                step(json!({"phase":phase,"expected":"login","current":current})),
                "cancel"
            );
        }
    }
    assert_eq!(
        step(json!({"phase":"read","expiry":1000,"now":1,"inflight":true})),
        "join"
    );
    for (rotated, action) in [(true, "use"), (false, "accept")] {
        assert_eq!(
            step(json!({"phase":"commit","expected":"a","current":"a","rotated":rotated})),
            action
        );
    }
    assert_eq!(
        step(
            json!({"phase":"exchange","grant":"refresh_token","status":401,
        "expected":"a","current":"a","rotated":true})
        ),
        "use"
    );
}

#[test]
fn market_plan_separates_launch_from_replacement_and_rejects_stale_publication() {
    let step = |v| core("marketPlan", v);
    for (valid, updated, private, installed, launch) in [
        (false, false, false, false, false),
        (true, false, false, true, true),
        (true, true, false, false, true),
        (true, false, true, false, false),
    ] {
        let row = step(json!({"phase":"inventory","supported":true,"valid":valid,
            "updated":updated,"private":private,"exists":true}));
        assert_eq!(row["installed"], installed);
        assert_eq!(row["launch"], launch);
    }
    for (owner, latest, busy, verified, next) in [
        (false, true, false, true, "account_changed"),
        (true, false, false, true, "cancelled"),
        (true, true, true, true, "busy"),
        (true, true, false, false, "failed"),
        (true, true, false, true, "replace"),
    ] {
        assert_eq!(
            step(json!({"phase":"publish","owner":owner,"latest":latest,
            "busy":busy,"verified":verified,"action":"download"}))["next"],
            next
        );
    }
    assert_eq!(
        step(json!({"phase":"publish","owner":true,"latest":true,"busy":false,"action":"remove"}))
            ["next"],
        "remove"
    );
}

#[test]
fn watch_clock_resets_on_seek_bounds_history_and_skips_the_end() {
    let tick = |ms, last| {
        core(
            "watchClock",
            json!({"ms":ms,"last":last,"duration":50000,"next":31000,
        "requested":1000,"history":["a","b","c","d"],"reply":"e"}),
        )
    };
    assert_eq!(tick(30999, 1000)["due"], false);
    assert_eq!(tick(31000, 1000)["next"], 61000);
    assert_eq!(tick(31000, 1000)["due"], true);
    assert_eq!(tick(47000, 1000)["due"], false);
    assert_eq!(tick(13000, 1000)["fresh"], true);
    assert_eq!(tick(13001, 1000)["fresh"], false);
    assert_eq!(tick(3000, 1000)["history"], json!(["b", "c", "d", "e"]));
    assert_eq!(
        core(
            "watchHistory",
            json!({"history":["a","b","c","d"],"reply":"e"})
        )["history"],
        tick(3000, 1000)["history"]
    );
    let seek = tick(2000, 3000);
    assert_eq!(seek["reset"], true);
    assert_eq!(seek["fresh"], false);
    assert_eq!(seek["history"], json!([]));
    assert_eq!(seek["due"], true);
}

#[test]
fn video_dependencies_do_not_reuse_incompatible_materials() {
    let plan = |sound, reuse, audio| {
        core(
            "videoDependencies",
            json!({"sound":sound,"reuse":reuse,
        "audio":audio,"notes":true,"prepare":false}),
        )
    };
    assert_eq!(plan(false, false, true)["sound"], true);
    assert_eq!(plan(false, true, true)["input"], "cached");
    assert_eq!(plan(true, false, true)["input"], "analyze");
    assert_eq!(plan(false, false, false)["input"], "none");
    assert_eq!(plan(true, true, true)["ok"], false);
    assert_eq!(plan(false, true, false)["ok"], false);
    assert_eq!(plan(false, false, true)["requireNotes"], true);
}

#[test]
fn device_ticket_has_one_clock_and_choices_are_unambiguous() {
    for (elapsed, current, allow) in [
        (119999, true, true),
        (120000, true, false),
        (0, false, false),
        (-1, true, false),
    ] {
        assert_eq!(
            core(
                "servicePlan",
                json!({"action":"deviceTicket","elapsed":elapsed,"current":current})
            )["allow"],
            allow
        );
    }
    let choices = json!([
        ["a", "Demo", "1.2.0"],
        ["dup", "A", "1.0.0"],
        ["dup", "B", "1.0.1"],
        ["b", "Demo", "1.10.0"],
        ["bad", "Alpha", "1.0"]
    ]);
    assert_eq!(
        core(
            "servicePlan",
            json!({"action":"deviceOrder","rows":choices})
        )["order"],
        json!([3, 0])
    );
}
