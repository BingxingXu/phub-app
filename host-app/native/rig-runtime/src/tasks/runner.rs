use super::*;
use std::ffi::c_void;

const BUILTIN: [(&str, &str, &[&str]); 8] = [
    ("file_read", "Read an application text file by ID.", &["id"]),
    (
        "file_write",
        "Save a text file for this application.",
        &["id", "text"],
    ),
    ("file_list", "List this application's text files.", &[]),
    (
        "web_search",
        "Search using the configured search provider.",
        &["query"],
    ),
    (
        "generate_image",
        "Generate one image. Return its artifact ID.",
        &["prompt"],
    ),
    ("edit_image", "Edit the attached image once.", &["prompt"]),
    (
        "inspect_image",
        "Answer a question about the attached image.",
        &["question"],
    ),
    (
        "video_inspect",
        "Inspect attached time-stamped frames in order.",
        &["question"],
    ),
];

#[derive(PartialEq, Clone, Copy)]
enum Kind {
    Local,
    Callback,
    Mcp,
}
struct Run {
    task: Arc<Task>,
    req: Value,
    files: Value,
    store: Store,
    outputs: Vec<Value>,
    defs: Vec<Value>,
    tools: HashMap<String, Kind>,
    rpc: u32,
    stream: Option<Replies>,
    failure: Option<&'static str>,
}
impl Run {
    fn callback(&self, tool: &str, args: Value) -> Result<Value> {
        let rx = self
            .task
            .start(json!({"type":"call","name":tool,"args":args}), true)?;
        Ok(self.task.receive(&rx, true)?["result"].take())
    }
    fn rpc(&mut self, method: &str, params: Value) -> Result<Value> {
        self.rpc += 1;
        let mut reply = self.callback(
            "mcp",
            json!({"jsonrpc":"2.0","id":self.rpc,"method":method,"params":params}),
        )?;
        if reply["jsonrpc"] != "2.0"
            || reply["id"] != self.rpc
            || !reply["error"].is_null()
            || !reply["result"].is_object()
        {
            return Err("mcp_protocol");
        }
        Ok(reply["result"].take())
    }
    fn register(&mut self, kind: Kind, def: &Value) -> Result<()> {
        let id = name(&def["name"])?;
        if matches!(id, "mcp" | "skill_reference")
            || kind != Kind::Local && BUILTIN.iter().any(|(n, _, _)| *n == id)
            || self.tools.insert(id.to_owned(), kind).is_some()
        {
            return Err("tool_conflict");
        }
        let desc = if kind == Kind::Mcp && def["description"].is_null() {
            id
        } else {
            text(&def["description"], 2048)?
        };
        if def["inputSchema"]["type"] != "object" || def["inputSchema"].to_string().len() > 8192 {
            return Err("invalid_schema");
        }
        self.defs
            .push(json!({"name":id,"description":desc,"inputSchema":def["inputSchema"]}));
        Ok(())
    }
    fn discover(&mut self) -> Result<()> {
        let mut allowed = std::collections::HashSet::new();
        if let Some(raw) = self.req.get("tools") {
            for entry in raw.as_array().ok_or("invalid_request")? {
                allowed.insert(name(entry)?.to_owned());
            }
        }
        if allowed.len() > 16 {
            return Err("tool_limit");
        }
        let frames = self.req["frames"].as_array().map_or(0, Vec::len);
        if frames > 12 {
            return Err("invalid_frame");
        }
        if !self.req["image"].is_null() {
            name(&self.req["image"])?;
        }
        for (id, desc, args) in BUILTIN {
            if !allowed.contains(id)
                || matches!(id, "edit_image" | "inspect_image") && self.req["image"].is_null()
                || id == "video_inspect" && frames == 0
            {
                continue;
            }
            let mut props = json!({});
            for key in args {
                props[*key] = json!({"type":"string"});
            }
            self.register(Kind::Local,&json!({"name":id,"description":desc,"inputSchema":{"type":"object","properties":props,"additionalProperties":false,"required":args}}))?;
        }
        if let Some(raw) = self.req.get_mut("callbacks") {
            for def in raw.take().as_array().ok_or("invalid_request")? {
                if allowed.contains(name(&def["name"])?) {
                    self.register(Kind::Callback, def)?;
                }
            }
        }
        if self.req["mcp"] == true {
            self.task.emit(json!({"type":"discovery"}))?;
            let init=self.rpc("initialize",json!({"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"phub-rig","version":"1"}}))?;
            if init["protocolVersion"] != "2025-06-18" || init["capabilities"]["tools"].is_null() {
                return Err("mcp_version");
            }
            self.callback(
                "mcp",
                json!({"jsonrpc":"2.0","method":"notifications/initialized"}),
            )?;
            let mut params = json!({});
            for page in 0..8 {
                let list = self.rpc("tools/list", params)?;
                for def in list["tools"].as_array().ok_or("mcp_protocol")? {
                    if def["name"].as_str().is_some_and(|s| allowed.contains(s)) {
                        self.register(Kind::Mcp, def)?;
                    }
                }
                if list["nextCursor"].is_null() {
                    break;
                }
                if page == 7 {
                    return Err("mcp_limit");
                }
                params = json!({"cursor":text(&list["nextCursor"],2048)?});
            }
        }
        if self.tools.len() != allowed.len() {
            return Err("unavailable_tool");
        }
        Ok(())
    }
    fn tool(&mut self, n: &str, a: &Value) -> Result<Value> {
        match self.tools.get(n).ok_or("denied")? {
            Kind::Callback => self.callback(n, a.clone()),
            Kind::Mcp => {
                let mut result = self.rpc("tools/call", json!({"name":n,"arguments":a}))?;
                if result["isError"] == true {
                    return Err("mcp_tool_error");
                }
                Ok(if result["structuredContent"].is_null() {
                    result["content"].take()
                } else {
                    result["structuredContent"].take()
                })
            }
            Kind::Local => match n {
                "file_list" => Ok(json!(self.store.list("note")?)),
                "file_read" => self.store.note(name(&a["id"])?),
                "file_write" => {
                    let id = name(&a["id"])?;
                    self.store.save_note(id, text(&a["text"], 32768)?)?;
                    Ok(json!({"saved":id}))
                }
                "web_search" => {
                    let rx = self
                        .task
                        .start(json!({"op":"search","query":text(&a["query"],480)?}), false)?;
                    let result = self.task.receive(&rx, false)?;
                    Ok(json!(
                        text(&result["text"], 48000).map_err(|_| "search_unavailable")?
                    ))
                }
                _ => super::media::invoke(
                    &self.task,
                    &self.store,
                    &self.req,
                    &mut self.outputs,
                    n,
                    a,
                ),
            },
        }
    }
    // A tool call may be decoded before the network adapter closes its SSE
    // request. Drain the final acknowledgement before starting another job.
    fn drain(&mut self) -> Result<()> {
        if let Some(rx) = self.stream.take() {
            while self.task.receive(&rx, false)?["chunk"] == true {}
        }
        Ok(())
    }
    fn exchange(&mut self, mut e: Value) -> Result<Value> {
        self.task.alive()?;
        if e.get("skill").is_some() && e["skill"] != self.req["skill"] {
            return Err("denied");
        }
        match e["op"].as_str() {
            Some("skill_read") => {
                let path = text(&e["path"], 256)?;
                self.task.emit(json!({"type":"read","path":path}))?;
                Ok(json!({"text":self.files.get(path).ok_or("missing_file")?}))
            }
            Some("tools_list") => Ok(json!({"tools":self.defs})),
            Some("model") => {
                self.drain()?;
                self.task.emit(json!({"type":"model"}))?;
                let stream = self.req["stream"] == true;
                let mut body = e["body"].take();
                body["model"] = json!("gpt-6-luna");
                body["stream"] = json!(stream);
                let rx=self.task.start(json!({"op":if stream{"stream"}else{"chat"},"mime":"application/json","body":B64.encode(body.to_string())}),false)?;
                if stream {
                    self.stream = Some(rx);
                    return Ok(json!({}));
                }
                let data = self.task.receive(&rx, false)?;
                let bytes = B64
                    .decode(data["data"].as_str().ok_or("model_failed")?)
                    .map_err(|_| "model_failed")?;
                serde_json::from_slice(&bytes).map_err(|_| "model_failed")
            }
            Some("next") => {
                let reply = self
                    .task
                    .receive(self.stream.as_ref().ok_or("stream")?, false)?;
                if reply["chunk"] == true {
                    Ok(json!({"sse":reply["text"]}))
                } else {
                    self.stream = None;
                    Ok(json!({}))
                }
            }
            Some("delta") => {
                self.task.emit(json!({"type":"delta","text":e["text"]}))?;
                Ok(json!({"continue":true}))
            }
            Some("tool") => {
                self.drain()?;
                let n = name(&e["name"])?;
                self.task
                    .emit(json!({"type":"tool","phase":"start","name":n}))?;
                let result = self.tool(n, &e["args"])?;
                self.task
                    .emit(json!({"type":"tool","phase":"end","name":n}))?;
                Ok(json!({"result":result}))
            }
            _ => Err("denied"),
        }
    }
    fn run(&mut self, histories: Histories) -> Result<()> {
        self.discover()?;
        let mut history = self
            .task
            .chat
            .as_ref()
            .and_then(|key| {
                histories
                    .lock()
                    .unwrap()
                    .iter()
                    .find(|(k, _)| k == key)
                    .map(|p| p.1.clone())
            })
            .unwrap_or_default();
        let input=json!({"mode":"skill","skill":self.req["skill"],"prompt":self.req["prompt"],"history":history,"stream":self.req["stream"]==true}).to_string();
        // The callback borrows this stack only for the synchronous Rig turn.
        let mut out = vec![0; crate::LIMIT];
        let count = unsafe {
            crate::phub_rig_run(
                input.as_ptr(),
                input.len(),
                std::ptr::from_mut(self).cast(),
                forward,
                out.as_mut_ptr(),
                out.len(),
            )
        };
        if let Some(e) = self.failure {
            return Err(e);
        }
        if count <= 0 {
            return Err("failed");
        }
        let reply: Value = serde_json::from_slice(&out[..count as usize]).map_err(|_| "failed")?;
        self.drain()?;
        let answer = text(&reply["text"], 24576).map_err(|_| "failed")?;
        self.task.alive()?;
        self.task.finish(
            json!({"type":"done","text":answer,"artifacts":self.outputs}),
            || {
                if let Some(key) = &self.task.chat {
                    history.push_back([
                        self.req["prompt"].as_str().unwrap().to_owned(),
                        answer.into(),
                    ]);
                    while history.len() > 12
                        || history.iter().flatten().map(String::len).sum::<usize>() > 49152
                    {
                        history.pop_front();
                    }
                    let mut all = histories.lock().unwrap();
                    all.retain(|(k, _)| k != key);
                    if all.len() >= 16 {
                        all.pop_front();
                    }
                    all.push_back((key.clone(), history));
                }
            },
        );
        Ok(())
    }
}
unsafe extern "C" fn forward(
    ctx: *mut c_void,
    p: *const u8,
    n: usize,
    out: *mut u8,
    cap: usize,
) -> isize {
    std::panic::catch_unwind(|| {
        let run = unsafe { &mut *ctx.cast::<Run>() };
        if run.failure.is_some() {
            return -1;
        }
        let data = unsafe { std::slice::from_raw_parts(p, n) };
        match serde_json::from_slice(data)
            .map_err(|_| "invalid_request")
            .and_then(|e| run.exchange(e))
        {
            Ok(reply) => {
                let bytes = reply.to_string();
                if bytes.len() > cap {
                    return -1;
                }
                unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len()) };
                bytes.len() as isize
            }
            Err(code) => {
                run.failure = Some(code);
                -1
            }
        }
    })
    .unwrap_or(-1)
}
pub(super) fn launch(
    task: Arc<Task>,
    req: Value,
    files: Value,
    store: Store,
    histories: Histories,
) -> Result<()> {
    std::thread::Builder::new()
        .name("rig-task".into())
        .stack_size(4 << 20)
        .spawn(move || {
            let mut run = Run {
                task: task.clone(),
                req,
                files,
                store,
                outputs: vec![],
                defs: vec![],
                tools: HashMap::new(),
                rpc: 0,
                stream: None,
                failure: None,
            };
            if let Err(code) =
                std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| run.run(histories)))
                    .unwrap_or(Err("failed"))
            {
                task.cancel(code)
            }
        })
        .map_err(|_| "busy")?;
    Ok(())
}
