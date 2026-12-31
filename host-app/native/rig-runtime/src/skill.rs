//! The caller selects a skill. Only the trusted exchange can resolve a file
//! or register tools. A document, model output or prompt cannot grant access.
use super::*;
use rig_agent::tool::{DynamicTool, ToolExecutionError, ToolOutput};
use rig_core::message::ToolName;
use std::{
    collections::HashSet,
    sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    },
};

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct Turn {
    mode: String,
    skill: String,
    prompt: String,
    #[serde(default)]
    stream: bool,
    #[serde(default)]
    history: Vec<[String; 2]>,
}

pub(super) fn identifier(id: &str) -> bool {
    (1..=64).contains(&id.len())
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}

fn read(id: &str, path: &str) -> Option<String> {
    let reply = exchange(json!({"op":"skill_read","skill":id,"path":path})).ok()?;
    let text = reply["text"].as_str()?;
    (text.len() <= 64 * 1024 && !text.trim().is_empty() && !text.contains('\0'))
        .then(|| text.replace("\r\n", "\n"))
}

fn load(id: &str) -> Option<String> {
    let doc = read(id, "SKILL.md")?;
    let (meta, body) = doc.strip_prefix("---\n")?.split_once("\n---\n")?;
    let mut names = meta
        .lines()
        .filter_map(|s| s.strip_prefix("name:"))
        .map(str::trim);
    (names.next()? == id && names.next().is_none() && !body.trim().is_empty())
        .then(|| body.trim().to_owned())
}

const REFERENCE: &str = "skill_reference";

fn invoke(id: &str, name: &str, args: Value) -> Option<String> {
    let obj = args.as_object()?;
    if name == REFERENCE {
        let path = args["path"].as_str()?;
        if obj.len() != 1
            || path.len() > 256
            || !path.starts_with("references/")
            || !path.ends_with(".md")
            || !path
                .split('/')
                .all(|part| identifier(part.strip_suffix(".md").unwrap_or(part)))
        {
            return None;
        }
        return read(id, path);
    }
    if args.to_string().len() > 8192 {
        return None;
    }
    let reply = exchange(json!({"op":"tool","skill":id,"name":name,"args":args})).ok()?;
    let text = reply.get("result")?.to_string();
    (text.len() <= 64 * 1024).then_some(text)
}

pub(super) async fn run(input: Value) -> Result<Value, &'static str> {
    dispatch(input, false).await
}

// Only the private host entry may select the built-in game registry.
// In particular, setting a document's name to a built-in ID grants nothing.
pub(super) async fn dispatch(input: Value, game: bool) -> Result<Value, &'static str> {
    let Turn {
        mode,
        skill,
        prompt,
        stream,
        history,
    } = serde_json::from_value(input).map_err(|_| "request")?;
    if mode != "skill"
        || !identifier(&skill)
        || prompt.trim().is_empty()
        || prompt.len() > if game { 128 * 1024 } else { 16384 }
    {
        return Err("request");
    }
    use rig_core::completion::message::Message;
    if history.len() > 12 || history.iter().flatten().map(String::len).sum::<usize>() > 49152 {
        return Err("history");
    }
    let history = history
        .into_iter()
        .flat_map(|[q, a]| [Message::user(q), Message::assistant(a)]);
    let body = load(&skill).ok_or("skill")?;
    let list = exchange(json!({"op":"tools_list","skill":skill})).map_err(|_| "registry")?;
    let defs = list["tools"]
        .as_array()
        .filter(|d| d.len() <= 16)
        .ok_or("registry")?;
    let reference = json!({"name":REFERENCE,"description":"Read a Markdown reference from this skill by relative path, e.g. references/guide.md","inputSchema":{"type":"object","properties":{"path":{"type":"string"}},"required":["path"],"additionalProperties":false}});
    let mut names = HashSet::new();
    let budget = Arc::new(AtomicUsize::new(0));
    let mut tools = vec![];
    for def in std::iter::once(&reference).filter(|_| !game).chain(defs) {
        let name = def["name"]
            .as_str()
            .filter(|n| identifier(n))
            .ok_or("name")?
            .to_string();
        let desc = def["description"]
            .as_str()
            .filter(|s| !s.is_empty() && s.len() <= 2048)
            .ok_or("description")?;
        let schema = &def["inputSchema"];
        if !names.insert(name.clone())
            || schema["type"] != "object"
            || schema.to_string().len() > 8192
        {
            return Err("registry");
        }
        let id = skill.clone();
        let calls = budget.clone();
        tools.push(DynamicTool::new(
            ToolName::new(&name).map_err(|_| "name")?,
            desc,
            schema.clone(),
            move |args| {
                let result = if calls.fetch_add(1, Ordering::Relaxed) < 8 {
                    invoke(&id, &name, args)
                } else {
                    None
                };
                Box::pin(async move {
                    result
                        .map(ToolOutput::text)
                        .ok_or_else(|| ToolExecutionError::refused("tool unavailable"))
                })
            },
        ));
    }
    let model = OpenAIConfig::new("host")
        .with_base_url("https://host.invalid/v1")
        .connect(Native)
        .chat("phub");
    // Only the trusted host registry may opt its bundled role skill into a
    // system message. Documents and miniapp requests cannot set this field.
    let mut builder = AgentBuilder::new(model).dynamic_tools(tools);
    let mut message = json!({"skill":skill,"request":prompt});
    if let Some(system) = list.get("roleSystem") {
        let system = system
            .as_str()
            .filter(|s| {
                (skill == "role-chat"
                    || (game
                        && matches!(
                            skill.as_str(),
                            "game-companion" | "game-decision" | "game-service"
                        )))
                    && !s.trim().is_empty()
                    && s.len() <= 65536
                    && !s.contains('\0')
            })
            .ok_or("registry")?;
        builder = builder.preamble(format!("{system}\n{body}"));
    } else {
        message["instructions"] = Value::String(body);
    }
    let agent = builder.build();
    // A text-only provider cannot choose a tool. A trusted registry may bind
    // one explicit user request to a read-only tool before the first inference.
    // This field never comes from the skill document or the run request.
    if let Some(call) = list.get("contextTool") {
        let name = call["name"].as_str().ok_or("name")?;
        if name == REFERENCE || !names.contains(name) {
            return Err("registry");
        }
        let result = invoke(&skill, name, call["args"].clone()).ok_or("tool")?;
        message["observation"] = json!({"name":name,"result":result});
    }
    let run = agent
        .prompt(message.to_string())
        .history(history)
        .max_turns(if game { 1 } else { 5 });
    if stream {
        let mut items = run.stream();
        while let Some(item) = items.next().await {
            match item.map_err(|_| "stream")? {
                MultiTurnStreamItem::StreamAssistantItem(Item::Event(StreamEvent::Text {
                    text,
                    ..
                })) => {
                    if exchange(json!({"op":"delta","text":text})).map_err(|_| "delta")?["continue"]
                        != true
                    {
                        return Ok(json!({"cancelled":true}));
                    }
                }
                MultiTurnStreamItem::FinalResponse(r) => return Ok(json!({"text":r.output()})),
                _ => {}
            }
        }
        return Err("truncated");
    }
    let result = run.await.map_err(|_| "completion")?;
    Ok(json!({"text":result.output()}))
}
