//! v3 media tools. Only an image provider response can create a download job.
//! Script and model input selects neither a network origin nor an attachment path.
use super::*;
use url::Url;

const POST_LIMIT: usize = 8 << 20;
const RESPONSE_LIMIT: usize = 18 << 20;

fn decode(encoded: &str, limit: usize) -> Result<Vec<u8>> {
    if encoded.len() > limit.div_ceil(3) * 4 {
        return Err("too_large");
    }
    let data = B64.decode(encoded).map_err(|_| "invalid_data")?;
    if data.len() > limit {
        return Err("too_large");
    }
    Ok(data)
}

fn exchange(task: &Task, job: Value, limit: usize) -> Result<Vec<u8>> {
    let rx = task.start(job, false)?;
    let response = task.receive(&rx, false)?;
    decode(response["data"].as_str().ok_or("invalid_data")?, limit)
}

fn post(task: &Task, op: &str, mime: &str, body: Vec<u8>) -> Result<Value> {
    if body.len() > POST_LIMIT {
        return Err("too_large");
    }
    let job = json!({"op":op,"mime":mime,"body":B64.encode(body)});
    let bytes = exchange(task, job, RESPONSE_LIMIT)?;
    serde_json::from_slice(&bytes).map_err(|_| "invalid_response")
}

// Match rig_media.dart. Validate a parsed URL and pass only the canonical form to
// the platform's credential-free transport. Redirects are forbidden there.
fn signed_image_url(raw: &str) -> Result<String> {
    if raw.len() > 8192
        || raw.contains('\\')
        || raw.chars().any(char::is_control)
        || !raw
            .get(..8)
            .is_some_and(|prefix| prefix.eq_ignore_ascii_case("https://"))
        || raw[8..].starts_with('/')
    {
        return Err("image_origin");
    }
    let url = Url::parse(raw).map_err(|_| "image_origin")?;
    let tenant = url
        .host_str()
        .and_then(|host| host.strip_suffix(".r2.cloudflarestorage.com"))
        .ok_or("image_origin")?;
    if url.scheme() != "https"
        || url.port_or_known_default() != Some(443)
        || !url.username().is_empty()
        || url.password().is_some()
        || url.fragment().is_some()
        || tenant.len() != 32
        || !tenant.bytes().all(|b| b.is_ascii_hexdigit())
        || !url.query_pairs().any(|(key, _)| key == "X-Amz-Signature")
        || url.as_str().len() > 8192
    {
        return Err("image_origin");
    }
    Ok(url.into())
}

fn generated(task: &Task, response: &Value) -> Result<Vec<u8>> {
    let item = response["data"]
        .get(0)
        .filter(|v| v.is_object())
        .ok_or("missing_image_data")?;
    match &item["url"] {
        Value::Null => decode(
            item["b64_json"].as_str().ok_or("missing_image_data")?,
            store::IMAGE,
        ),
        Value::String(link) if link.starts_with("data:image/") => {
            let (_, data) = link.split_once(";base64,").ok_or("invalid_image")?;
            decode(data, store::IMAGE)
        }
        Value::String(link) => {
            let url = signed_image_url(link)?;
            exchange(task, json!({"op":"download","url":url}), store::IMAGE)
        }
        _ => Err("image_origin"),
    }
}

fn edit_form(prompt: &str, image: &[u8]) -> Result<(String, Vec<u8>)> {
    let format = store::format(image)?;
    if image.len() > POST_LIMIT {
        return Err("too_large");
    }
    let boundary = format!("phub-{}", token()?);
    let mut body = Vec::new();
    for (field, value) in [
        ("model", "gpt-image-2"),
        ("prompt", prompt),
        ("size", "1024x1024"),
    ] {
        body.extend_from_slice(format!("--{boundary}\r\nContent-Disposition: form-data; name=\"{field}\"\r\n\r\n{value}\r\n").as_bytes());
    }
    body.extend_from_slice(format!("--{boundary}\r\nContent-Disposition: form-data; name=\"image\"; filename=\"reference.{format}\"\r\nContent-Type: image/{format}\r\n\r\n").as_bytes());
    body.extend_from_slice(image);
    body.extend_from_slice(format!("\r\n--{boundary}--\r\n").as_bytes());
    Ok((format!("multipart/form-data; boundary={boundary}"), body))
}

fn inspect_body(store: &Store, request: &Value, video: bool, question: &str) -> Result<Value> {
    let mut prompt = question.to_owned();
    let mut ids = Vec::new();
    if video {
        let frames = request["frames"]
            .as_array()
            .filter(|v| (1..=12).contains(&v.len()))
            .ok_or("invalid_frame")?;
        let mut times = Vec::new();
        let mut previous = None;
        for frame in frames {
            let ms = frame["ms"].as_u64().ok_or("invalid_frame")?;
            if previous.is_some_and(|prev| prev >= ms) {
                return Err("invalid_frame");
            }
            previous = Some(ms);
            times.push(ms.to_string());
            ids.push(name(&frame["id"])?);
        }
        prompt.push_str("\nFrame timestamps (ms): ");
        prompt.push_str(&times.join(", "));
    } else {
        ids.push(name(&request["image"])?);
    }
    let mut content = vec![json!({"type":"text","text":prompt})];
    let mut total = 0;
    for id in ids {
        let data = store.picture(id)?;
        total += data.len();
        if (video && total > 5 << 20) || total > POST_LIMIT * 3 / 4 {
            return Err("too_large");
        }
        let url = format!(
            "data:image/{};base64,{}",
            store::format(&data)?,
            B64.encode(data)
        );
        content.push(json!({"type":"image_url","image_url":{"url":url}}));
    }
    Ok(json!({"model":"gpt-6-luna","messages":[{"role":"user","content":content}]}))
}

pub(super) fn invoke(
    task: &Task,
    store: &Store,
    request: &Value,
    outputs: &mut Vec<Value>,
    tool: &str,
    args: &Value,
) -> Result<Value> {
    task.alive()?;
    let field = match tool {
        "inspect_image" | "video_inspect" => "question",
        "generate_image" | "edit_image" => "prompt",
        _ => return Err("unavailable_tool"),
    };
    if args.as_object().is_none_or(|a| a.len() != 1) || !args[field].is_string() {
        return Err("invalid_arguments");
    }
    let value = text(&args[field], 3000)?;
    if field == "question" {
        let body = inspect_body(store, request, tool == "video_inspect", value)?;
        let answer = post(
            task,
            "chat",
            "application/json",
            body.to_string().into_bytes(),
        )?;
        return Ok(json!(text(
            &answer["choices"][0]["message"]["content"],
            48000
        )?));
    }
    if !outputs.is_empty() {
        return Err("generation_limit");
    }
    let prompt = value;
    let response = if tool == "edit_image" {
        let image = store.picture(name(&request["image"])?)?;
        let (mime, body) = edit_form(prompt, &image)?;
        post(task, "edit", &mime, body)?
    } else {
        let body = json!({"model":"gpt-image-2","prompt":prompt,"size":"1024x1024"});
        post(
            task,
            "generate",
            "application/json",
            body.to_string().into_bytes(),
        )?
    };
    let data = generated(task, &response)?;
    let mime = format!("image/{}", store::format(&data)?);
    let id = token()?;
    task.alive()?;
    store.save_image(&id, &data)?;
    let item = json!({"type":mime,"id":id,"bytes":data.len()});
    task.emit(json!({"type":"artifact","artifact":item}))?;
    outputs.push(item.clone());
    Ok(item)
}

#[cfg(test)]
mod tests {
    use super::*;

    // The store validates the image format before accepting any provider answer.
    const IMAGE: &[u8] = b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR";
    const LINK: &str = "https://0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com/file?X-Amz-Signature=a%2Bb";

    #[test]
    fn only_signed_r2_urls_can_be_downloaded() {
        assert_eq!(signed_image_url(LINK).unwrap(), LINK);
        for bad in [
            LINK.replace("https:", "http:"),
            LINK.replace("https://", "https:"),
            LINK.replace("https://", "https:///"),
            LINK.replace("https://", "https://user:pass@"),
            LINK.replace(".com/", ".com:8443/"),
            LINK.replace(".com/", ".com.evil.org/"),
            LINK.replace("0123", "xyz0"),
            LINK.replace("0123", "abc"),
            LINK.replace("Signature", "Other"),
            format!("{LINK}#fragment"),
            format!("{LINK}{}", "x".repeat(8192)),
        ] {
            assert_eq!(signed_image_url(&bad), Err("image_origin"));
        }
        assert_eq!(decode("AAAA", 2), Err("too_large"));
    }

    fn fixture(test: impl FnOnce(&Task, &Store)) {
        let root = std::env::temp_dir().join(format!("rig-media-{}", token().unwrap()));
        let store = Store::new(root.to_str().unwrap(), "user", "app").unwrap();
        let task = Task {
            id: token().unwrap(),
            chat: None,
            deadline: Instant::now() + Duration::from_secs(5),
            inner: Mutex::new(Inner {
                events: VecDeque::new(),
                waiting: None,
                done: false,
                touched: Instant::now(),
            }),
            jobs: Jobs::default(),
        };
        test(&task, &store);
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn attachments_are_local_and_frames_are_strictly_ordered() {
        fixture(|task, store| {
            store.save_image("photo", IMAGE).unwrap();
            let req =
                json!({"image":"photo","frames":[{"ms":0,"id":"photo"},{"ms":500,"id":"photo"}]});
            let body = inspect_body(store, &req, true, "颜色").unwrap();
            let content = &body["messages"][0]["content"];
            assert_eq!(body["model"], "gpt-6-luna");
            assert_eq!(content[0]["text"], "颜色\nFrame timestamps (ms): 0, 500");
            assert_eq!(
                content[1]["image_url"]["url"],
                format!("data:image/png;base64,{}", B64.encode(IMAGE))
            );
            assert_eq!(content[1], content[2]);
            let single = inspect_body(store, &req, false, "颜色").unwrap();
            assert_eq!(
                single["messages"][0]["content"].as_array().unwrap().len(),
                2
            );
            let mut invalid = req.clone();
            invalid["frames"][1]["ms"] = json!(0);
            assert_eq!(
                inspect_body(store, &invalid, true, "颜色"),
                Err("invalid_frame")
            );
            let (mime, bytes) = edit_form("色彩", IMAGE).unwrap();
            let boundary = mime.strip_prefix("multipart/form-data; boundary=").unwrap();
            assert!(bytes.ends_with(format!("\r\n--{boundary}--\r\n").as_bytes()));
            let form = String::from_utf8_lossy(&bytes);
            assert!(form.contains("filename=\"reference.png\"\r\nContent-Type: image/png"));
            assert!(form.contains("gpt-image-2") && form.contains("色彩"));
            let args = json!({"prompt":"draw","url":LINK});
            assert_eq!(
                invoke(task, store, &req, &mut vec![], "generate_image", &args),
                Err("invalid_arguments")
            );
            assert!(task.jobs.lock().unwrap().is_empty());
        });
    }

    #[test]
    fn generation_emits_one_scoped_artifact_without_forwarding_request_urls() {
        fixture(|task, store| {
            for response in [
                json!({"data":[{"b64_json":B64.encode(IMAGE)}]}),
                json!({"data":[{"url":format!("data:image/png;base64,{}", B64.encode(IMAGE))}]}),
            ] {
                assert_eq!(generated(task, &response).unwrap(), IMAGE);
            }
            let mut outputs = vec![];
            let req = json!({"url":"https://untrusted.invalid/"});
            let args = json!({"prompt":"画一幅画"});
            std::thread::scope(|scope| {
                scope.spawn(|| {
                    for (op, data) in [
                        ("generate", json!({"data":[{"url":LINK}]}).to_string().into_bytes()),
                        ("download", IMAGE.to_vec()),
                    ] {
                        let job = loop {
                            if let Some(job) = task.jobs.lock().unwrap().pop_front() { break job; }
                            task.alive().unwrap();
                            std::thread::sleep(Duration::from_millis(1));
                        };
                        assert_eq!(job["op"], op);
                        if op == "download" {
                            assert_eq!(job["url"], LINK);
                            assert!(job.get("body").is_none());
                        } else {
                            let body = B64.decode(job["body"].as_str().unwrap()).unwrap();
                            assert_eq!(serde_json::from_slice::<Value>(&body).unwrap(),
                                json!({"model":"gpt-image-2","prompt":"画一幅画","size":"1024x1024"}));
                        }
                        task.resolve(name(&job["id"]).unwrap(), false, false, json!({"data": B64.encode(data)})).unwrap();
                    }
                });
                invoke(task, store, &req, &mut outputs, "generate_image", &args).unwrap();
            });
            assert_eq!(outputs.len(), 1);
            let item = &outputs[0];
            assert_eq!(item["type"], "image/png");
            assert_eq!(store.picture(name(&item["id"]).unwrap()).unwrap(), IMAGE);
            assert_eq!(
                task.inner.lock().unwrap().events[0],
                json!({"type":"artifact","artifact":item})
            );
            assert_eq!(
                invoke(task, store, &req, &mut outputs, "edit_image", &args),
                Err("generation_limit")
            );
        });
    }
}
