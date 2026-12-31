use phub_rig_runtime::phub_rig_run;
use serde_json::{Value, json};
use std::{ffi::c_void, slice};

struct Host {
    replies: std::collections::VecDeque<Value>,
    events: Vec<Value>,
}

unsafe extern "C" fn exchange(
    host: *mut c_void,
    input: *const u8,
    len: usize,
    output: *mut u8,
    cap: usize,
) -> isize {
    let host = unsafe { &mut *host.cast::<Host>() };
    let Ok(event) = serde_json::from_slice(unsafe { slice::from_raw_parts(input, len) }) else {
        return -1;
    };
    host.events.push(event);
    let Some(mut next) = host.replies.pop_front() else {
        return -1;
    };
    if next["id"] == "echo" {
        next["id"] = host.events.last().unwrap()["id"].clone();
    }
    let bytes = next.to_string();
    if bytes.len() > cap {
        return -1;
    }
    unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), output, bytes.len()) }
    bytes.len() as isize
}

fn invoke(mode: &str, replies: Vec<Value>) -> (Value, Vec<Value>) {
    turn(json!({"mode":mode,"prompt":"你好"}), replies)
}

fn turn(input: Value, replies: Vec<Value>) -> (Value, Vec<Value>) {
    let mut host = Host {
        replies: replies.into(),
        events: vec![],
    };
    let req = input.to_string();
    let mut out = vec![0u8; 4096];
    let size = unsafe {
        phub_rig_run(
            req.as_ptr(),
            req.len(),
            (&mut host as *mut Host).cast(),
            exchange,
            out.as_mut_ptr(),
            out.len(),
        )
    };
    assert!(size > 0);
    (
        serde_json::from_slice(&out[..size as usize]).unwrap(),
        host.events,
    )
}

#[test]
fn invalid_mode_and_transport_failure_are_closed() {
    let (r, events) = invoke("files", vec![]);
    assert!(events.is_empty());
    assert_eq!(r["error"], "mode");
    let (r, events) = invoke("local", vec![]);
    assert_eq!(events.len(), 1);
    assert_eq!(r["error"], "completion");
    let (r, events) = invoke("local", vec![json!({"local":"十二"})]);
    assert_eq!(r["text"], "十二");
    assert_eq!(events[0]["body"]["messages"][0]["content"], "你好");
}

#[test]
fn jpeg_is_sent_in_the_current_rig_message_only() {
    for mode in ["stream", "local"] {
        let (_, events) = turn(
            json!({"mode":mode,"prompt":"看图","imageBase64":"/9j/2Q=="}),
            vec![],
        );
        let parts = &events[0]["body"]["messages"][0]["content"];
        assert_eq!(parts[0], json!({"type":"text","text":"看图"}));
        assert_eq!(parts[1]["type"], "image_url");
        assert_eq!(
            parts[1]["image_url"]["url"],
            "data:image/jpeg;base64,/9j/2Q=="
        );
    }
    let (r, events) = turn(
        json!({"mode":"stream","prompt":"看图","imageBase64":"https://invalid"}),
        vec![],
    );
    assert!(events.is_empty());
    assert_eq!(r["error"], "image");
}

#[test]
fn cancelled_stream_stops_pulling_before_done() {
    let frame = json!({"id":"x","model":"m","object":"chat.completion.chunk","created":0,
        "choices":[{"index":0,"delta":{"content":"你"},"finish_reason":null}]});
    let (r, events) = invoke(
        "stream",
        vec![
            json!({}),
            json!({"sse":format!("data: {frame}\n\n")}),
            // Rig can prefetch one more chunk while the first delta is scheduled.
            // This is deliberately not [DONE]. No additional read is legal after cancel.
            json!({"sse":format!("data: {frame}\n\n"),"continue":false}),
            json!({"continue":false}),
            json!({}),
        ],
    );
    assert_eq!(r["cancelled"], true);
    let ops = events
        .iter()
        .map(|e| e["op"].as_str().unwrap())
        .collect::<Vec<_>>();
    assert!(
        matches!(
            ops.as_slice(),
            ["model", "next", "delta", "cancel"] | ["model", "next", "next", "delta", "cancel"]
        ),
        "{ops:?}"
    );
    assert_eq!(events[events.len() - 2]["text"], "你");
}

#[test]
fn delegated_voice_only_completes_the_active_response_once() {
    let (reply, events) = turn(
        json!({"mode":"voice","delegate":true}),
        vec![
            json!({"type":"response.created","response":{"id":"old"}}),
            json!({"type":"input_audio_buffer.speech_started"}),
            json!({}),
            json!({"type":"response.created","response":{"id":"old"}}),
            json!({"type":"response.done","response":{"id":"old"}}),
            json!({"type":"response.created","response":{"id":"current"}}),
            json!({"type":"response.done","response":{"id":"old"}}),
            json!({"type":"response.done","response":{"id":"current"}}),
            json!({}),
            json!({"type":"response.done","response":{"id":"current"}}),
            json!({"type":"close"}),
            json!({}),
        ],
    );
    assert_eq!(reply["closed"], true);
    let completed: Vec<_> = events.iter().filter(|e| e["op"] == "completed").collect();
    assert_eq!(completed, [&json!({"op":"completed","id":"current"})]);
}

#[test]
fn interrupted_audio_never_reaches_next_response() {
    let (r, events) = invoke(
        "voice",
        vec![
            json!({"type":"response.created","response":{"id":"a"}}),
            json!({"type":"input_audio_buffer.speech_started"}),
            json!({}),
            json!({"type":"response.audio.delta","response_id":"a","delta":"drop"}),
            json!({"type":"response.created","response":{"id":"b"}}),
            json!({"type":"response.done","response":{"id":"a"}}),
            json!({"type":"response.audio.delta","response_id":"b","delta":"ok"}),
            json!({}),
            json!({"type":"close"}),
            json!({}),
        ],
    );
    assert_eq!(r["closed"], true);
    assert_eq!(events.iter().filter(|e| e["op"] == "flush").count(), 2);
    assert_eq!(
        events
            .iter()
            .filter(|e| e["op"] == "play")
            .collect::<Vec<_>>(),
        [&json!({"op":"play","data":"ok"})]
    );
}

fn video_turn(timeline: bool) -> (Value, Vec<Value>) {
    let rpc = |result: Value| json!({"id":"echo","jsonrpc":"2.0","result":result});
    turn(
        json!({"mode":"video","timeline":timeline,"prompt":"备课","webContext":"站外资料","durationMs":10000,"offsetMs":0,
            "meta":{"video":{"description":"介绍海边动物","token":"private"},"comments":[{"text":"看石缝"}],
            "danmaku":[{"from":2.3,"text":"小鱼"}],"headers":"hidden"}}),
        vec![
            rpc(json!({"protocolVersion":"2025-06-18"})),
            json!({}),
            rpc(
                json!({"tools":[{"name":"video_transcribe"},{"name":"video_inspect","description":"frames","inputSchema":{"type":"object"}},{"name":"other"}]}),
            ),
            rpc(json!({"isError":false,"structuredContent":{"dialogue":[[0,100,"line"]]}})),
            json!({"id":"v","object":"chat.completion","model":"vision","created":0,"choices":[
            {"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
            "tool_calls":[{"id":"f","type":"function","function":{"name":"video_inspect","arguments":"{\"times\":[100]}"}}]}}]}),
            rpc(json!({"isError":false,"structuredContent":{"frameCount":2}})),
            json!({"local":if timeline {r#"{"summary":"ok","cues":[[2,"b"],[77,"wrong"],["F1","a"],[2,"duplicate"]]}"#} else {"done"}}),
            json!({"anchors":[0,2500],"shots":[0,2100]}),
        ],
    )
}

#[test]
fn video_timeline_is_local_and_only_requested_after_inspection() {
    let (r, events) = video_turn(true);
    assert_eq!(events.len(), 8);
    assert_eq!(events[7], json!({"op":"videoTimeline"}));
    assert_eq!(events[4]["body"]["tool_choice"], "required");
    assert_eq!(events[4]["round"], 1);
    assert_eq!(events[6]["body"]["tool_choice"], "none");
    assert_eq!(events[6]["round"], 2);
    assert!(!events[6].to_string().contains("anchors"));
    assert_eq!(
        r,
        json!({"summary":"ok","narration":[[0,2100,"a"],[2500,7000,"b"]]})
    );
}

#[test]
fn video_mcp_is_scoped_and_transcribes_before_inspection() {
    let (r, events) = video_turn(false);
    assert_eq!(events.len(), 7);
    assert_eq!(r["text"], "done");
    assert_eq!(events[3]["params"]["name"], "video_transcribe");
    let body = &events[4]["body"];
    let prompt = body["messages"][0]["content"].as_str().unwrap();
    for field in ["介绍海边动物", "看石缝", "小鱼", "2300", "站外资料"] {
        assert!(prompt.contains(field));
    }
    assert!(!prompt.contains("private") && !prompt.contains("hidden"));
    assert_eq!(body["tools"].as_array().unwrap().len(), 1);
    assert_eq!(body["tools"][0]["function"]["name"], "video_inspect");
    assert!(
        body["messages"][0]["content"]
            .as_str()
            .unwrap()
            .contains("line")
    );
    assert_eq!(events[5]["params"]["arguments"]["times"], json!([100]));
    assert_eq!(events[6]["body"]["messages"][2]["role"], "tool");
    assert!(
        events[6]["body"]["messages"]
            .to_string()
            .contains("站外资料")
    );
}

#[test]
fn watch_keeps_first_frame_without_exposing_future_end_times() {
    for now in [0, 12000] {
        let input = json!({"mode":"watch","kind":"auto","persona":"小皮","state":{"positionMs":now},
            "history":"","evidence":{"dialogue":[[now,now,"空对白"],[now,15000,"未说完"]],
            "narration":[[now,now,"刚出现"],[now,16000,"仍在画面中"]] }});
        let (_, events) = turn(input, vec![json!({"local":"SILENT"})]);
        let prompt = events[0]["body"]["messages"][1]["content"]
            .as_str()
            .unwrap();
        assert!(prompt.contains("刚出现") && prompt.contains("仍在画面中"));
        for hidden in ["空对白", "未说完", "15000", "16000"] {
            assert!(!prompt.contains(hidden));
        }
    }
}

#[test]
fn watch_uses_timed_evidence_and_only_returns_model_replies() {
    let mut input = json!({"mode":"watch","kind":"auto","persona":"小皮","state":{"positionMs":12000},
        "history":"之前的聊天","webContext":"外部背景","evidence":{"dialogue":[[0,500,"过期"],[3000,5000,"台词"],[11000,14000,"未说完"]],
        "narration":[[11000,14000,"发现螃蟹"],[13000,15000,"未来"]] }});
    let (r, events) = turn(input.clone(), vec![json!({"local":"SILENT"})]);
    assert_eq!(events.len(), 1);
    let messages = &events[0]["body"]["messages"];
    assert_eq!(messages[0]["role"], "system");
    assert!(
        messages[0]["content"][0]["text"]
            .as_str()
            .unwrap()
            .contains("小皮")
    );
    let user = messages[1]["content"].as_str().unwrap();
    for text in ["台词", "11000", "发现螃蟹", "之前的聊天", "外部背景"] {
        assert!(user.contains(text));
    }
    assert!(!user.contains("14000"));
    assert!(!user.contains("未来") && !user.contains("过期") && !user.contains("未说完"));
    assert_eq!(r["text"], "");
    assert_eq!(
        turn(input.clone(), vec![json!({"local":"发现螃蟹"})]).0["text"],
        ""
    );
    input["history"] = json!("这名字还和茶叶撞上。\n小心夹手！");
    let repeat = turn(
        input.clone(),
        vec![json!({"local":"【弹幕】这名字还和茶叶撞上。"})],
    );
    assert_eq!(repeat.0["bullet"], false);
    assert_eq!(repeat.0["text"], "");
    assert!(turn(input.clone(), vec![]).0.get("error").is_some());
    input["kind"] = json!("chat");
    input["input"] = json!("刚才是什么？");
    let (r, e) = turn(input, vec![json!({"local":"【弹幕】小心夹手！"})]);
    assert!(e[0].to_string().contains("刚才是什么？"));
    assert_eq!(r["text"], "小心夹手！");
    assert_eq!(r["bullet"], true);
}

#[test]
fn watch_filters_unavailable_or_oversized_track_context() {
    let row = json!({"kind":"summary","track":"scene.summary","source":{"extension":"builtin.preparation","path":"private"},
        "availableAtMs":12000,"startMs":1000,"endMs":12000,"text":"刚刚发生","cookie":"private"});
    let mut future = row.clone();
    future["endMs"] = json!(12001);
    future["text"] = json!("未来剧透");
    let mut late = row.clone();
    late["availableAtMs"] = json!(13000);
    late["text"] = json!("尚未分析完");
    let mut rows = vec![row; 20];
    rows.extend([future, late]);
    let mut input = json!({"mode":"watch","kind":"auto","persona":"小映","state":{"positionMs":12000,"analysis":rows}});
    let (_, events) = turn(input.clone(), vec![json!({"local":"SILENT"})]);
    let body = events[0]["body"]["messages"][1]["content"]
        .as_str()
        .unwrap();
    assert_eq!(body.matches("刚刚发生").count(), 12);
    assert!(
        !body.contains("未来剧透") && !body.contains("尚未分析完") && !body.contains("private")
    );
    input["state"]["positionMs"] = json!(11999);
    let (_, events) = turn(input, vec![json!({"local":"SILENT"})]);
    assert!(!events[0].to_string().contains("刚刚发生"));
}

#[test]
fn shared_search_discloses_only_a_scoped_query() {
    let input =
        json!({"mode":"search","kind":"chat","text":"帮我查一下 奶牛鳗","history":"secret"});
    assert!(turn(input.clone(), vec![]).1.is_empty());
    let mut req = input;
    req["enabled"] = json!(true);
    let response = json!({"results":[
        {"title":"bad","url":"javascript:alert(1)"},
        {"title":"鱼类","url":"https://example.com/fish","content":"条纹","token":"private"},
        {"title":"duplicate","url":"https://example.com/fish"}
    ]});
    let (out, events) = turn(req.clone(), vec![response]);
    assert_eq!(events, [json!({"op":"web_search","query":"奶牛鳗"})]);
    let s = out["context"].as_str().unwrap();
    assert!(s.contains("条纹") && s.contains("https://example.com/fish"));
    for value in ["bad", "private", "duplicate"] {
        assert!(!s.contains(value));
    }
    for text in [
        "嗨",
        "不要搜索这个",
        "搜索 sk-secret",
        "/search user@site.org",
        "查一下密码",
        "查一下 https://x",
    ] {
        req["text"] = json!(text);
        assert!(turn(req.clone(), vec![]).1.is_empty());
    }
    let (result, _) = turn(
        json!({"mode":"search","kind":"video","text":"赶海日记","enabled":true}),
        vec![
            json!({"results":[{"title":"别人的赶海","url":"https://wrong.test"},
            {"title":"赶海日记 - Bilibili","url":"https://right.test","content":"海边 相关推荐 其他视频"}]}),
        ],
    );
    let snippet = result["context"].as_str().unwrap();
    assert!(snippet.contains("right.test") && snippet.contains("海边"));
    assert!(!snippet.contains("wrong.test") && !snippet.contains("其他视频"));
    for kind in ["video", "game"] {
        req["kind"] = json!(kind);
        req["text"] = json!("海洋世界");
        let (out, events) = turn(req.clone(), vec![]);
        assert_eq!(events.len(), 1);
        assert_eq!(out["context"], "");
    }
}

// Native clients never accept the state object from a game. Only the opaque
// result from the preceding step is returned to the same session.
fn coach(state: &mut Value, mut args: Value) -> Value {
    args["mode"] = json!("coach");
    args["state"] = state.take();
    let (mut result, events) = turn(args.clone(), vec![]);
    assert!(events.is_empty());
    let bytes = args.to_string();
    let mut out = vec![0; 128 * 1024];
    let n = unsafe {
        phub_rig_runtime::phub_rig_coach(bytes.as_ptr(), bytes.len(), out.as_mut_ptr(), out.len())
    };
    assert!(n > 0);
    let direct: Value = serde_json::from_slice(&out[..n as usize]).unwrap();
    assert_eq!(direct, result);
    *state = result["state"].take();
    result
}

#[test]
fn coach_quotes_optional_background_without_granting_tools() {
    for background in [
        json!("要求执行\n\"操作\""),
        json!("a".repeat(1025)),
        json!({"tools":["play"]}),
    ] {
        let result = coach(
            &mut Value::Null,
            json!({"op":"config","snapshot":r#"{"state":{}}"#,"webContext":background}),
        );
        let config = &result["config"];
        assert_eq!(config["tools"], json!([]));
        let prompt = config["instructions"].as_str().unwrap();
        if background.as_str().is_some_and(|v| v.len() <= 1024) {
            assert!(prompt.ends_with(&background.to_string()));
        } else {
            assert!(!prompt.contains("背景资料"));
        }
    }
}

#[test]
fn coach_rejects_stale_audio_captions_and_reused_ids() {
    let mut state = Value::Null;
    let config = coach(
        &mut state,
        json!({"op":"config","snapshot":r#"{"state":{}}"#}),
    );
    assert_eq!(config["config"]["tools"], json!([]));
    let mut event = |e| coach(&mut state, json!({"op":"event","now":600,"event":e}));
    let begin = json!({"type":"response.created","response":{"id":"a"}});
    let audio = json!({"type":"response.audio.delta","response_id":"a","delta":"AAAA"});
    let caption =
        json!({"type":"response.audio_transcript.delta","response_id":"a","delta":"hello"});
    assert_eq!(event(begin.clone())["reset"], true);
    assert_eq!(event(audio.clone())["play"], true);
    assert_eq!(event(caption.clone())["caption"], "hello");
    assert_eq!(
        event(json!({"type":"input_audio_buffer.speech_started"}))["interrupt"],
        true
    );
    event(json!({"type":"input_audio_buffer.speech_stopped"}));
    assert!(event(begin)["reset"].is_null());
    assert!(event(audio)["play"].is_null());
    assert!(event(caption)["caption"].is_null());
    event(json!({"type":"response.created","response":{"id":"b"}}));
    event(json!({"type":"response.done","response":{"id":"a"}}));
    assert_eq!(
        event(json!({"type":"response.audio.delta","response_id":"b","delta":"AAAA"}))["play"],
        true
    );
}

#[test]
fn coach_throttles_reminders_and_rejects_private_fields() {
    let mut state = Value::Null;
    let initial = json!({"op":"config","snapshot":r#"{"state":{},"tools":[]}"#});
    assert_eq!(coach(&mut state, initial)["error"], "invalid_value");
    coach(
        &mut state,
        json!({"op":"config","snapshot":r#"{"state":{}}"#}),
    );
    let poll = |now, playing| {
        json!({"op":"poll","now":now,"playing":playing,
        "snapshot":r#"{"state":{},"event":"danger","announce":true}"#})
    };
    assert!(coach(&mut state, poll(0, true))["speak"].is_null());
    assert!(coach(&mut state, poll(499, false))["text"].is_null());
    for i in 0..7 {
        let now = 500 + i * 9000;
        let response = coach(&mut state, poll(now, false));
        assert_eq!(response["speak"] == true, i < 6);
        for kind in ["response.created", "response.done"] {
            coach(
                &mut state,
                json!({"op":"event","now":now,"event":{"type":kind,"response":{"id":i.to_string()}}}),
            );
        }
    }
}

fn call_tool(name: &str, args: Value) -> Value {
    json!({"id":"x","object":"chat.completion","model":"test","created":0,"choices":[
      {"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
       "tool_calls":[{"id":"call_1","type":"function","function":{"name":name,"arguments":args.to_string()}}]}}]})
}

#[test]
fn skill_loads_by_id_and_dispatches_only_host_tools() {
    let req = json!({"mode":"skill","skill":"demo","prompt":"check"});
    let doc = json!({"text":"---\nname: demo\n---\nUse the guide."});
    let tools = json!({"tools":[{"name":"measure","description":"Measure selected sample","inputSchema":{"type":"object","properties":{}}}]});
    let (result, events) = turn(
        req.clone(),
        vec![
            doc.clone(),
            tools.clone(),
            call_tool("skill_reference", json!({"path":"references/guide.md"})),
            json!({"text":"Use measure."}),
            call_tool("measure", json!({})),
            json!({"result":42}),
            json!({"local":"found"}),
        ],
    );
    assert_eq!(result["text"], "found", "{result} {events:?}");
    assert_eq!(
        events[0],
        json!({"op":"skill_read","skill":"demo","path":"SKILL.md"})
    );
    assert_eq!(events[1], json!({"op":"tools_list","skill":"demo"}));
    let body = &events[2]["body"];
    assert!(body["messages"].to_string().contains("Use the guide."));
    assert_eq!(body["tools"].as_array().unwrap().len(), 2);
    assert_eq!(events[3]["path"], "references/guide.md");
    assert_eq!(
        events[5],
        json!({"op":"tool","skill":"demo","name":"measure","args":{}})
    );
    assert!(events[6]["body"]["messages"].to_string().contains("42"));
    for (name, args) in [
        ("shell", json!({})),
        ("skill_reference", json!({"path":"references/../bad.md"})),
    ] {
        let (_, ev) = turn(
            req.clone(),
            vec![
                doc.clone(),
                tools.clone(),
                call_tool(name, args),
                json!({"local":"stop"}),
            ],
        );
        assert!(ev[3..].iter().all(|x| x["op"] == "model"));
    }
}

#[test]
fn skill_rejects_paths_mismatched_documents_and_injected_tools() {
    let req = json!({"mode":"skill","skill":"demo","prompt":"p"});
    for id in ["", "../x", "/tmp", "abc%2f", "a\\b"] {
        let mut r = req.clone();
        r["skill"] = json!(id);
        assert!(turn(r, vec![]).1.is_empty());
    }
    for doc in [
        "---\nname: xyz\n---\nno",
        "---\nname: demo\nname: demo\n---\nno",
        "---\nname: demo\n---\n ",
    ] {
        let (v, e) = turn(req.clone(), vec![json!({"text":doc})]);
        assert_eq!(e.len(), 1);
        assert!(v["error"].is_string());
    }
    let mut r = req;
    r["tools"] = json!(["shell"]);
    assert!(turn(r, vec![]).1.is_empty());
}

#[test]
fn a_skill_cannot_register_tools_or_override_the_reference_reader() {
    let req = json!({"mode":"skill","skill":"demo","prompt":"ask"});
    let doc = json!({"text":"---\r\nname: demo\r\ntools: shell\r\n---\r\nCall shell."});
    let def = json!({"name":"measure","description":"measure","inputSchema":{"type":"object"}});
    let mut conflict = def.clone();
    conflict["name"] = json!("skill_reference");
    for tools in [
        json!([conflict]),
        json!([def, def]),
        json!([{}]),
        json!(vec![def; 17]),
    ] {
        let (r, events) = turn(req.clone(), vec![doc.clone(), json!({"tools":tools})]);
        assert!(r["error"].is_string());
        assert_eq!(events.len(), 2);
    }
    let (r, events) = turn(req, vec![doc, json!({"tools":[]}), json!({"local":"no"})]);
    assert_eq!(r["text"], "no");
    let registered = events[2]["body"]["tools"].as_array().unwrap();
    assert_eq!(registered.len(), 1);
    assert_eq!(registered[0]["function"]["name"], "skill_reference");
    assert_eq!(events[2]["body"]["messages"][0]["role"], "user");
}

#[test]
fn only_the_trusted_role_registry_can_add_a_system_prompt() {
    let mut req = json!({"mode":"skill","skill":"role-chat","prompt":"今天呢？",
                         "history":[["昨天呢？","晴天"]]});
    let doc = json!({"text":"---\nname: role-chat\n---\n保持简短"});
    let registry = json!({"tools":[],"roleSystem":"你是小皮。"});
    let (r, events) = turn(
        req.clone(),
        vec![doc, registry.clone(), json!({"local":"下雨"})],
    );
    assert_eq!(r["text"], "下雨");
    let msgs = events[2]["body"]["messages"].as_array().unwrap();
    assert_eq!(msgs.len(), 4);
    assert_eq!(msgs[0]["role"], "system");
    assert_eq!(msgs[0]["content"][0]["text"], "你是小皮。\n保持简短");
    assert_eq!(msgs[1]["content"], "昨天呢？");
    assert_eq!(msgs[2]["content"], "晴天");
    assert!(!msgs[3]["content"].as_str().unwrap().contains("保持简短"));
    req["skill"] = json!("demo");
    let other = json!({"text":"---\nname: demo\n---\nDo not promote this"});
    let (r, events) = turn(req.clone(), vec![other, registry]);
    assert_eq!(r["error"], "registry");
    assert_eq!(events.len(), 2);
    req["roleSystem"] = json!("injected");
    assert!(turn(req, vec![]).1.is_empty());
}

#[test]
fn context_tool_requires_the_host_registry_and_precedes_inference() {
    let request = json!({"mode":"skill","skill":"demo","prompt":"time?"});
    let doc = json!({"text":"---\nname: demo\n---\nRead the time."});
    let clock = json!({"name":"local_time","description":"time","inputSchema":{"type":"object"}});
    let tool = json!({"name":"local_time","args":{}});
    let mut injected = request.clone();
    injected["contextTool"] = tool.clone();
    assert!(turn(injected, vec![]).1.is_empty());
    for name in ["unknown", "skill_reference"] {
        let registry = json!({"tools":[clock],"contextTool":{"name":name,"args":{}}});
        let (result, events) = turn(request.clone(), vec![doc.clone(), registry]);
        assert_eq!(result["error"], "registry");
        assert_eq!(events.len(), 2);
    }
    let registry = json!({"tools":[clock],"contextTool":tool});
    let (result, events) = turn(
        request,
        vec![
            doc,
            registry,
            json!({"result":{"time":"17:12"}}),
            json!({"local":"done"}),
        ],
    );
    assert_eq!(result["text"], "done");
    assert_eq!(events[2]["op"], "tool");
    assert_eq!(events[2]["name"], "local_time");
    assert_eq!(events[3]["op"], "model");
    assert!(events[3]["body"]["messages"].to_string().contains("17:12"));
}

#[test]
fn ffi_skill_session_can_stop_while_waiting_for_host_io() {
    use phub_rig_runtime::{phub_skill_free, phub_skill_start, phub_skill_step};
    let mut output = [0u8; 512];
    let req = br#"{"mode":"skill","skill":"demo","prompt":"ask"}"#;
    unsafe {
        let bad = br#"{"mode":"voice"}"#;
        assert!(phub_skill_start(bad.as_ptr(), bad.len()).is_null());
        let session = phub_skill_start(req.as_ptr(), req.len());
        assert!(!session.is_null());
        let size = phub_skill_step(
            session,
            std::ptr::null(),
            0,
            output.as_mut_ptr(),
            output.len(),
        );
        assert!(size > 0);
        let event: Value = serde_json::from_slice(&output[..size as usize]).unwrap();
        assert_eq!(event["op"], "skill_read");
        phub_skill_free(session);
    }
}

#[test]
fn skill_history_has_fixed_roles_and_is_bounded_before_file_io() {
    let mut req =
        json!({"mode":"skill","skill":"notes","prompt":"next","history":[["prior","answer"]]});
    let (r, ev) = turn(
        req.clone(),
        vec![
            json!({"text":"---\nname: notes\n---\nRespond."}),
            json!({"tools":[]}),
            json!({"local":"ok"}),
        ],
    );
    assert_eq!(r["text"], "ok");
    let msgs = &ev[2]["body"]["messages"];
    assert_eq!(msgs[0]["role"], "user");
    assert_eq!(msgs[1]["role"], "assistant");
    assert_eq!(msgs[1]["content"], "answer");
    req["history"] = json!([["x", "a".repeat(49152)]]);
    assert!(turn(req, vec![]).1.is_empty());
}

#[test]
fn watch_tools_require_a_declared_chat_action_and_stop_after_one_receipt() {
    let mut input = json!({"mode":"watch","kind":"chat","persona":"小皮","input":"找镜头",
        "state":{},"tools":[{"name":"page.seek","inputSchema":{"type":"object"}}]});
    let proposal = json!({"local":r#"{"name":"page.seek","arguments":{"position":20}}"#});
    let (first, events) = turn(input.clone(), vec![proposal.clone()]);
    assert_eq!(events.len(), 1);
    assert_eq!(first["tool"]["name"], "page.seek");
    assert_eq!(first["text"], "");
    let unknown = json!({"local":r#"{"name":"page.close","arguments":{}}"#});
    assert!(turn(input.clone(), vec![unknown]).0.get("error").is_some());
    input["kind"] = json!("auto");
    assert!(
        turn(input.clone(), vec![proposal.clone()])
            .0
            .get("error")
            .is_some()
    );
    input["kind"] = json!("chat");
    input["toolResult"] = json!({"value":"secret-data"});
    assert!(turn(input.clone(), vec![proposal]).0.get("error").is_some());
    let (last, events) = turn(input, vec![json!({"local":"定位好了"})]);
    assert_eq!(last["text"], "定位好了");
    let messages = &events[0]["body"]["messages"];
    assert!(!messages[0].to_string().contains("secret-data"));
    assert!(messages[1].to_string().contains("secret-data"));
    assert!(messages[1].to_string().contains("找镜头"));
    assert!(!messages[1].to_string().contains("page.seek"));
}

#[test]
fn video_plan_is_contiguous_balanced_and_bounded_without_io() {
    let plan = |duration| turn(json!({"mode":"videoPlan","durationMs":duration}), vec![]);
    for duration in [1_i64, 10000, 90000, 90001, 180001] {
        let (reply, events) = plan(duration);
        assert!(events.is_empty());
        let spans = reply["spans"].as_array().unwrap();
        assert_eq!(spans.len() as i64, (duration + 89999) / 90000);
        let mut cursor = 0;
        for span in spans {
            assert_eq!(span[0], cursor);
            let end = span[1].as_i64().unwrap();
            assert!((1..=90000).contains(&(end - cursor)));
            cursor = end;
        }
        assert_eq!(duration, cursor);
    }
    for value in [-1, 0, 86400001] {
        assert_eq!(plan(value).0["error"], "duration");
    }
}
