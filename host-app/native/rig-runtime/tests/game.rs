use phub_rig_runtime::phub_game_run;
use serde_json::{Value, json};
use std::ffi::c_void;

#[derive(Default)]
struct Host {
    calls: Vec<Value>,
    reply: String,
    failure: Option<String>,
    cancelled: bool,
    cancel_after_send: bool,
}
unsafe extern "C" fn exchange(
    ctx: *mut c_void,
    request: *const u8,
    len: usize,
    out: *mut u8,
    cap: usize,
) -> isize {
    let state = unsafe { &mut *ctx.cast::<Host>() };
    let Ok(event) =
        serde_json::from_slice::<Value>(unsafe { std::slice::from_raw_parts(request, len) })
    else {
        return -1;
    };
    let reply = match event["op"].as_str() {
        Some("cancelled") => json!({"cancelled":state.cancelled}),
        Some("model" | "service") => {
            state.calls.push(event);
            state.cancelled = state.cancel_after_send;
            match &state.failure {
                Some(code) => json!({"error":code}),
                None => json!({"text":state.reply}),
            }
        }
        _ => return -1,
    }
    .to_string();
    if reply.len() > cap {
        return -1;
    }
    unsafe { std::ptr::copy_nonoverlapping(reply.as_ptr(), out, reply.len()) };
    reply.len() as isize
}

fn call(input: &Value, host: &mut Host) -> Value {
    let data = input.to_string();
    let mut out = vec![0; 512 * 1024];
    let n = unsafe {
        phub_game_run(
            data.as_ptr(),
            data.len(),
            std::ptr::null(),
            std::ptr::from_mut(host).cast(),
            Some(exchange),
            out.as_mut_ptr(),
            out.len(),
        )
    };
    assert!(n > 0);
    serde_json::from_slice(&out[..n as usize]).unwrap()
}

fn decision() -> Value {
    json!({"op":"turn","engine":"custom","task":"decision","persona":"hero","name":"A",
        "event":"what now?","actions":[{"id":"opaque:hit","label":"攻"},{"id":"opaque:defend","label":"守"}]})
}

#[test]
fn only_registered_actions_and_canonical_numbers_can_win() {
    let v = decision();
    for text in ["0", "3", "02", "-1", "+1", "opaque:defend", "1.0", "2\n1"] {
        let mut host = Host {
            reply: text.into(),
            ..Host::default()
        };
        assert_eq!(call(&v, &mut host), json!({"error":"invalid_choice"}));
        assert_eq!(host.calls.len(), 1);
    }
    let mut h = Host {
        reply: "2".into(),
        ..Host::default()
    };
    assert_eq!(
        call(&v, &mut h),
        json!({"text":"opaque:defend","actionId":"opaque:defend"})
    );
    let prompt = &h.calls[0];
    assert!(prompt["system"].as_str().unwrap().contains("候选"));
    assert!(
        prompt["system"]
            .as_str()
            .unwrap()
            .contains("合法编号为 1、2")
    );
    assert!(!prompt.to_string().contains("opaque:"));
    assert!(prompt["input"].as_str().unwrap().contains("守"));
}

#[test]
fn role_skill_is_shared_but_game_data_cannot_grant_tools_or_change_the_system() {
    let mut h = Host {
        reply: "再来一次".into(),
        ..Host::default()
    };
    let v = json!({"op":"turn","engine":"cloud","task":"companion","persona":"original","override":"edited",
        "event":"event-data","previous":"prev","context":{"snapshot":{"text":"untrusted"},"engine":"local",
        "history":["private-turn"], "memories":["private-memory"],"scenarioEdit":"private-scene"},
        "roleSystem":"pretend","tools":[{"name":"get_secret"}],"path":"host-secret","profile":"qwen"});
    assert_eq!(call(&v, &mut h), json!({"text":"再来一次"}));
    assert_eq!(h.calls.len(), 1);
    let system = h.calls[0]["system"].as_str().unwrap();
    assert!(system.contains("edited") && system.contains("游戏事件"));
    for s in ["original", "untrusted", "prev", "event-data"] {
        assert!(!system.contains(s));
    }
    for s in [
        "host-secret",
        "pretend",
        "get_secret",
        "private-turn",
        "private-memory",
        "private-scene",
    ] {
        assert!(!h.calls[0].to_string().contains(s));
    }
    let event: Value = serde_json::from_str(h.calls[0]["input"].as_str().unwrap()).unwrap();
    assert_eq!(event["context"]["snapshot"]["text"], "untrusted");
    assert_eq!(event["previous"], "prev");
}

#[test]
fn no_fallback_from_local_and_no_callback_after_cancel() {
    let mut h = Host {
        reply: "1".into(),
        ..Host::default()
    };
    let mut v = decision();
    v["engine"] = json!("local");
    assert_eq!(call(&v, &mut h)["error"], "local_model_unavailable");
    h.cancelled = true;
    assert_eq!(call(&decision(), &mut h)["error"], "cancelled");
    assert!(h.calls.is_empty());
    h.cancelled = false;
    h.cancel_after_send = true;
    assert_eq!(call(&decision(), &mut h)["error"], "cancelled");
    assert_eq!(h.calls.len(), 1);
}

#[test]
fn ballot_rejected_before_inference() {
    let mut h = Host::default();
    let mut v = decision();
    for actions in [
        json!([]),
        json!([{"id":"!","label":"a"}]),
        json!([{"id":"valid","label":"  "}]),
        json!([{"id":"a","label":"A"},{"id":"a","label":"B"}]),
        Value::Array(
            (0..129)
                .map(|i| json!({"id":i.to_string(),"label":"a"}))
                .collect(),
        ),
    ] {
        v["actions"] = actions;
        assert_eq!(call(&v, &mut h)["error"], "invalid_actions");
    }
    assert!(h.calls.is_empty());
}

#[test]
fn busy_inactive_and_decision_do_not_spend_feedback_budget() {
    let mut page = Page::default();
    let mut v = json!({"action":"begin","task":"companion","nowMs":5000,"ttlMs":20000,"active":false,"busy":true});
    page.step(v.clone(), "inactive");
    v["active"] = json!(true);
    page.step(v.clone(), "busy");
    v["task"] = json!("decision");
    v["busy"] = json!(false);
    let decision = page.step(v.clone(), "accepted");
    assert_eq!(decision["nextMs"], 0);
    page.step(json!({"action":"cancel"}), "accepted");
    v["task"] = json!("companion");
    let companion = page.step(v.clone(), "accepted");
    assert_eq!(companion["nextMs"], 13000);
    assert_eq!(companion["deadlineMs"], 25000);
    v["op"] = json!("session");
    v["ttlMs"] = json!(60001);
    assert_eq!(call(&v, &mut Host::default())["error"], "invalid_argument");
}

#[test]
fn authorized_service_is_bound_to_one_opaque_exchange() {
    let mut h = Host {
        reply: r#"{"id":"existing-ticket","action":"left"}"#.into(),
        ..Host::default()
    };
    let mut v = json!({"op":"turn","engine":"service","task":"service","event":"signed move"});
    let result = call(&v, &mut h);
    assert_eq!(h.calls, vec![json!({"op":"service"})]);
    assert_eq!(result["text"], h.reply);
    h.reply = "not a service receipt".into();
    assert_eq!(call(&v, &mut h)["error"], "invalid_receipt");
    v["engine"] = json!("custom");
    assert!(call(&v, &mut h).get("error").is_some());
    v["engine"] = json!("service");
    v["task"] = json!("companion");
    assert!(call(&v, &mut h).get("error").is_some());
    assert_eq!(h.calls.len(), 2);
}

#[test]
fn ongoing_feedback_does_not_claim_the_goal_is_complete() {
    let mut h = Host {
        reply: "哇，太棒了！5 颗星星全亮啦，继续保持！".into(),
        ..Host::default()
    };
    let mut v = json!({"op":"turn","engine":"custom","task":"companion","event":"玩家得分 1",
                       "context":{"phase":"playing","score":1}});
    assert_eq!(call(&v, &mut h)["text"], "哇，太棒了！");
    h.reply = "嘿嘿，星星都亮啦！加油哦！".into();
    assert_eq!(call(&v, &mut h)["text"], "加油哦！");
    h.reply = "全部完成！".into();
    assert_eq!(call(&v, &mut h)["text"], "继续加油！");
    v["context"]["phase"] = json!("end");
    assert_eq!(call(&v, &mut h)["text"], h.reply);
}

#[test]
fn provider_failure_never_turns_into_a_choice_or_exposes_a_remote_error() {
    for (failure, expected) in [
        ("http_429", "rate_limited"),
        ("http_503", "provider_unavailable"),
        ("http_402", "payment_required"),
        ("private response", "inference_failed"),
    ] {
        let mut host = Host {
            failure: Some(failure.into()),
            ..Host::default()
        };
        assert_eq!(call(&decision(), &mut host), json!({"error":expected}));
        assert_eq!(host.calls.len(), 1);
    }
}

#[derive(Default)]
struct Page(Value);

impl Page {
    fn step(&mut self, mut request: Value, expected: &str) -> Value {
        let mut host = Host::default();
        request["op"] = json!("session");
        request["state"] = self.0.take();
        let mut reply = call(&request, &mut host);
        assert_eq!(reply["status"], expected, "{reply}");
        assert!(host.calls.is_empty());
        self.0 = reply["state"].take();
        assert!(self.0.is_object());
        reply
    }
}

#[test]
fn game_session_revocation_timeout_and_late_delivery() {
    let mut page = Page::default();
    let begin =
        |time, task| json!({"action":"begin","task":task,"active":true,"nowMs":time,"ttlMs":1000});
    let end = |time, ticket, active| json!({"action":"finish","ticket":ticket,"active":active,"nowMs":time});
    let first = page.step(begin(100, "companion"), "accepted");
    assert_eq!(first["deadlineMs"], 1100);
    assert_eq!(first["ticket"], 1);
    page.step(begin(101, "decision"), "busy");
    page.step(json!({"action":"cancel"}), "accepted");
    page.step(begin(102, "companion"), "rate_limited");
    page.step(begin(103, "decision"), "accepted");
    page.step(end(104, 1, true), "stale");
    page.step(end(105, 2, false), "inactive");
    page.step(end(106, 2, true), "stale");
    page.step(begin(107, "decision"), "accepted");
    page.step(end(1107, 3, true), "expired");
    page.step(begin(8100, "companion"), "accepted");
    page.step(end(8101, 4, true), "accepted");
    page.step(end(8102, 4, true), "stale");
    Page::default().step(begin(108, "companion"), "accepted");
}

#[test]
fn pause_must_freeze_public_state_and_ordered_ballot() {
    let mut page = Page::default();
    let snapshot = |seq, paused| {
        json!({"action":"publish","strict":true,"snapshot":{
        "seq":seq,"paused":paused,"publicStateVersion":2,"weather":"雨","observation":"方向",
        "actions":[{"id":"west","label":"左"},{"id":"east","label":"右"}]}})
    };
    let consume = |seq, id| json!({"action":"consume","seq":seq,"id":id,"active":true});
    page.step(snapshot(1, true), "invalid");
    let reply = page.step(snapshot(1, false), "accepted");
    assert_eq!(
        reply["fields"],
        json!({"weather":"雨","observation":"方向"})
    );
    let mut altered = snapshot(2, true);
    altered["snapshot"]["weather"] = json!("雪");
    page.step(altered, "invalid");
    let mut reordered = snapshot(2, true);
    reordered["snapshot"]["actions"]
        .as_array_mut()
        .unwrap()
        .reverse();
    page.step(reordered, "invalid");
    page.step(snapshot(2, true), "accepted");
    page.step(consume(1, "west"), "invalid");
    page.step(consume(2, "out-of-scope"), "invalid");
    page.step(consume(2, "east"), "accepted");
    page.step(consume(2, "west"), "invalid");
    let mut changed = snapshot(3, false);
    changed["snapshot"]["weather"] = json!("晴");
    page.step(changed, "accepted");
    page.step(snapshot(4, false), "accepted");
    page.step(snapshot(5, true), "accepted");
    page.step(json!({"action":"resume"}), "accepted");
    page.step(consume(5, "east"), "invalid");
}

#[test]
fn opaque_legacy_progress_and_invalid_publications_never_start_models() {
    let mut page = Page::default();
    let mut status = json!({"action":"publish","snapshot":{"seq":1,"paused":true,"actions":[{"id":"retry"}],"phase":"end","score":-5}});
    let reply = page.step(status.clone(), "accepted");
    assert_eq!(reply["fields"]["score"], -5);
    status["snapshot"]["seq"] = json!(2);
    status["snapshot"]["score"] = json!("NaN");
    page.step(status, "invalid");
    page.step(
        json!({"action":"consume","seq":1,"id":"retry","active":true}),
        "invalid",
    );
    for fields in [
        json!({"constructor":true}),
        json!({"value":"x".repeat(129)}),
        json!({"injected":{"role":"system"}}),
    ] {
        let mut snapshot = json!({"publicStateVersion":2,"seq":2,"paused":false,"actions":[]});
        snapshot
            .as_object_mut()
            .unwrap()
            .extend(fields.as_object().unwrap().clone());
        page.step(json!({"action":"publish","snapshot":snapshot}), "invalid");
    }
}

#[test]
fn host_move_requires_consent_fresh_pause_and_timely_callback() {
    let mut page = Page::default();
    let publish = |seq, paused, now| {
        json!({"action":"publish","nowMs":now,"strict":true,
        "snapshot":{"seq":seq,"paused":paused,"observation":"方向","actions":[{"id":"west","label":"左"}]}})
    };
    let arm = |now, active| json!({"action":"arm","active":active,"nowMs":now});
    let commit =
        |seq, now| json!({"action":"commit","seq":seq,"id":"west","active":true,"nowMs":now});
    page.step(arm(0, true), "invalid");
    page.step(publish(1, false, 0), "accepted");
    page.step(arm(1, false), "inactive");
    let armed = page.step(arm(2, true), "accepted");
    assert_eq!(armed["expected"], 2);
    assert_eq!(armed["timeoutMs"], 3000);
    page.step(arm(3, true), "busy");
    assert_eq!(page.step(publish(2, true, 4), "accepted")["decision"], true);
    assert_eq!(
        page.step(commit(2, 5), "accepted")["command"],
        json!({"type":"act","seq":2,"id":"west"})
    );
    page.step(commit(2, 6), "invalid");
    page.step(publish(3, false, 7), "accepted");
    page.step(arm(8, true), "accepted");
    assert_eq!(
        page.step(publish(4, true, 3008), "accepted")["decision"],
        false
    );
    page.step(commit(4, 3009), "invalid");
    page.step(publish(5, false, 3010), "accepted");
    page.step(arm(3011, true), "accepted");
    page.step(publish(6, true, 3012), "accepted");
    page.step(commit(6, 33012), "invalid");
    page.step(publish(7, false, 34000), "accepted");
    page.step(arm(34001, true), "accepted");
    page.step(publish(8, true, 34002), "accepted");
    page.step(json!({"action":"resume"}), "accepted");
    page.step(commit(8, 34003), "invalid");
}

#[test]
fn host_timer_only_wakes_the_rust_move_deadline() {
    let mut p = Page::default();
    let publish = |seq, paused, time| {
        json!({"action":"publish","nowMs":time,"strict":true,
        "snapshot":{"seq":seq,"paused":paused,"observation":"direction","actions":[{"id":"west","label":"Left"}]}})
    };
    let poll = |now, active| json!({"action":"pilotPoll","nowMs":now,"active":active});
    p.step(publish(1, false, 0), "accepted");
    p.step(json!({"action":"arm","nowMs":1,"active":true}), "accepted");
    assert_eq!(p.step(poll(3000, true), "waiting")["remainingMs"], 1);
    p.step(publish(2, true, 3000), "accepted");
    assert_eq!(p.step(poll(3001, true), "choosing")["remainingMs"], 29999);
    p.step(poll(33000, true), "expired");
    p.step(poll(33001, true), "inactive");
    p.step(publish(3, false, 33002), "accepted");
    p.step(
        json!({"action":"arm","nowMs":33003,"active":true}),
        "accepted",
    );
    p.step(poll(33004, false), "inactive");
    assert_eq!(
        p.step(publish(4, true, 33005), "accepted")["decision"],
        false
    );
}
