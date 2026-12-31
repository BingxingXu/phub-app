use base64::{Engine, engine::general_purpose::STANDARD as B64};
use phub_rig_runtime::{phub_task_call, phub_task_free};
use serde_json::{Value, json};
use std::{
    ffi::CStr,
    path::PathBuf,
    time::{Duration, Instant},
};

struct TestPage {
    root: PathBuf,
    instance: String,
}
impl TestPage {
    fn new() -> Self {
        let id = format!("rig-test-{:x}", getrandom::u64().unwrap());
        Self {
            root: std::env::temp_dir().join(&id),
            instance: id,
        }
    }
    fn command(&self, mut envelope: Value) -> Value {
        envelope["root"] = json!(self.root);
        envelope["instance"] = json!(self.instance);
        envelope["owner"] = json!("one");
        envelope["app"] = json!("game");
        let buf = envelope.to_string();
        unsafe {
            let result = phub_task_call(buf.as_ptr(), buf.len());
            assert!(!result.is_null());
            let v = serde_json::from_slice(CStr::from_ptr(result).to_bytes()).unwrap();
            phub_task_free(result);
            v
        }
    }
    fn request(&self, req: Value) -> Value {
        self.command(json!({"cmd":"request","raw":req.to_string()}))
    }
    fn install(&self) {
        let r=self.request(json!({"op":"install","id":"demo","files":{"SKILL.md":"---\nname: demo\n---\nUse the approved tools."}}));
        assert_eq!(r["ok"], true, "{r}");
    }
}
impl Drop for TestPage {
    fn drop(&mut self) {
        self.command(json!({"cmd":"close"}));
        let _ = std::fs::remove_dir_all(&self.root);
    }
}

#[test]
fn mcp_catalog_and_results_are_scoped_to_one_skill_turn() {
    let app = TestPage::new();
    app.install();
    let req = json!({"op":"run","skill":"demo","prompt":"sample","tools":["measure"],"mcp":true,"conversation":"game"});
    let t = app.request(req.clone())["task"].clone();
    assert!(t.is_string());
    assert_eq!(app.request(req)["error"], "busy");
    let deadline = Instant::now() + Duration::from_secs(6);
    let mut sent = 0;
    let mut called = false;
    loop {
        assert!(Instant::now() < deadline);
        let batch = app.request(json!({"op":"poll","task":t}));
        for event in batch["events"].as_array().unwrap() {
            match event["type"].as_str().unwrap() {
                "call" => {
                    let packet = &event["args"];
                    assert_eq!(event["name"], "mcp");
                    let result = match packet["method"].as_str().unwrap() {
                        "initialize" => {
                            json!({"protocolVersion":"2025-06-18","capabilities":{"tools":{}}})
                        }
                        "notifications/initialized" => Value::Null,
                        "tools/list" => {
                            json!({"tools":[{"name":"measure","inputSchema":{"type":"object","properties":{}}},{"name":"unapproved"}]})
                        }
                        "tools/call" => {
                            assert_eq!(packet["params"]["name"], "measure");
                            called = true;
                            json!({"structuredContent":{"count":42}})
                        }
                        _ => panic!("unknown method"),
                    };
                    let resolve = json!({"op":"resolve","task":t,"call":event["call"],"result":{"jsonrpc":"2.0","id":packet["id"],"result":result}});
                    assert_eq!(app.request(resolve.clone())["ok"], true);
                    assert_eq!(app.request(resolve)["error"], "stale_call");
                }
                "done" => {
                    assert_eq!(sent, 2);
                    assert!(called);
                    assert_eq!(event["text"], "ok");
                    return;
                }
                "error" => panic!("{event}"),
                _ => {}
            }
        }
        let pump = app.command(json!({"cmd":"pump"}));
        if let Some(job) = pump.get("job") {
            assert_eq!(job["op"], "chat");
            let body =
                String::from_utf8(B64.decode(job["body"].as_str().unwrap()).unwrap()).unwrap();
            assert!(body.contains("measure") && !body.contains("unapproved"));
            let (why, msg) = if sent == 0 {
                (
                    "tool_calls",
                    json!({"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"measure","arguments":"{}"}}]}),
                )
            } else {
                assert!(body.contains("42"));
                ("stop", json!({"role":"assistant","content":"ok"}))
            };
            sent += 1;
            let reply = json!({"id":"x","object":"chat.completion","model":"test","created":0,"choices":[{"index":0,"finish_reason":why,"message":msg}]});
            let ack = app.command(
                json!({"cmd":"reply","task":t,"id":job["id"],"data":B64.encode(reply.to_string())}),
            );
            assert_eq!(ack["ok"], true);
        }
        std::thread::sleep(Duration::from_millis(2));
    }
}

#[test]
fn scripts_cannot_set_scope_or_access_control_plane() {
    let page = TestPage::new();
    page.install();
    for op in ["pump", "chunk", "reply", "close"] {
        let ans =
            page.request(json!({"op":op,"cmd":op,"owner":"other","instance":"test","task":"a"}));
        assert_eq!(ans["ok"], false);
        assert!(ans.get("job").is_none());
    }
    for key in [
        "../x",
        "references/../x.md",
        "references/.hidden.md",
        "/tmp/file",
    ] {
        assert_eq!(
            page.request(json!({"op":"write","id":"demo","path":key,"text":"x"}))["error"],
            "invalid_path"
        );
    }
    assert_eq!(
        page.request(json!({"op":"upload","upload":"part","offset":1,"data":"AAAA"}))["error"],
        "offset"
    );
    assert_eq!(
        page.request(json!({"op":"list"}))["skills"],
        json!(["demo"])
    );
}
