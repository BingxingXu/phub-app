//! Same on-disk namespace and quotas as the Flutter Rig store. Only trusted
//! launch metadata selects a directory. File and upload IDs are never paths.
use super::*;
use sha2::{Digest, Sha256};
use std::{
    fs,
    io::{Cursor, Write},
    path::{Path, PathBuf},
};

const SKILL: usize = 2 << 20;
pub(super) const IMAGE: usize = 12 << 20;
static WRITES: Mutex<()> = Mutex::new(());
fn hash(s: &str) -> String {
    Sha256::digest(s.as_bytes())
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}
fn path(v: &Value) -> Result<&str> {
    let s = v.as_str().ok_or("invalid_path")?;
    if s == "SKILL.md" {
        return Ok(s);
    }
    let tail = s
        .strip_prefix("references/")
        .and_then(|p| p.strip_suffix(".md"))
        .ok_or("invalid_path")?;
    if s.len() > 256 || !tail.split('/').all(crate::skill::identifier) {
        return Err("invalid_path");
    }
    Ok(s)
}
fn validate(id: &str, files: &Value) -> Result<()> {
    let map = files
        .as_object()
        .filter(|m| m.contains_key("SKILL.md") && m.len() <= 128)
        .ok_or("invalid_skill")?;
    for (key, v) in map {
        path(&json!(key))?;
        let s = text(v, 65536)?;
        if key == "SKILL.md" {
            let normalized = s.replace("\r\n", "\n");
            let (meta, body) = normalized
                .strip_prefix("---\n")
                .and_then(|s| s.split_once("\n---\n"))
                .ok_or("invalid_skill")?;
            let mut names = meta
                .lines()
                .filter_map(|s| s.strip_prefix("name:"))
                .map(str::trim);
            if names.next() != Some(id) || names.next().is_some() || body.trim().is_empty() {
                return Err("invalid_skill");
            }
        }
    }
    Ok(())
}
pub(super) fn format(data: &[u8]) -> Result<&'static str> {
    if !(16..=IMAGE).contains(&data.len()) {
        return Err("invalid_image");
    }
    match ::image::guess_format(data) {
        Ok(::image::ImageFormat::Png) => Ok("png"),
        Ok(::image::ImageFormat::Jpeg) => Ok("jpeg"),
        Ok(::image::ImageFormat::WebP) => Ok("webp"),
        _ => Err("invalid_image"),
    }
}
fn preview(data: &[u8]) -> Result<Vec<u8>> {
    let mut reader = ::image::ImageReader::new(Cursor::new(data))
        .with_guessed_format()
        .map_err(|_| "invalid_image")?;
    let mut limits = ::image::Limits::default();
    limits.max_image_width = Some(8192);
    limits.max_image_height = Some(8192);
    limits.max_alloc = Some(96 << 20);
    reader.limits(limits);
    let pic = reader.decode().map_err(|_| "invalid_image")?;
    let mut out = Cursor::new(vec![]);
    pic.thumbnail(288, 288)
        .write_to(&mut out, ::image::ImageFormat::Png)
        .map_err(|_| "invalid_image")?;
    Ok(out.into_inner())
}
fn chunk(data: &[u8], offset: usize) -> Result<Value> {
    if offset > data.len() {
        return Err("offset");
    }
    let end = data.len().min(offset + 24576);
    Ok(json!({"offset":end,"data":B64.encode(&data[offset..end]),"end":end==data.len()}))
}
#[derive(Clone)]
pub(super) struct Store {
    pub(super) root: PathBuf,
    dir: PathBuf,
}
impl Store {
    pub(super) fn new(root: &str, owner: &str, app: &str) -> Result<Self> {
        let root = PathBuf::from(root);
        if !root.is_absolute() {
            return Err("invalid_scope");
        }
        let base = root.join("rig-v1");
        let dir = base.join(hash(&json!([owner, app]).to_string()));
        for p in [&base, &dir] {
            if p.is_symlink() {
                return Err("invalid_scope");
            }
            fs::create_dir_all(p).map_err(|_| "storage")?;
        }
        Ok(Self { root, dir })
    }
    fn slot(&self, kind: &str, id: &str) -> Result<PathBuf> {
        if !crate::skill::identifier(id) {
            return Err("invalid_name");
        }
        Ok(self.dir.join(format!("{kind}-{}", hash(id))))
    }
    fn read(file: &Path, limit: usize) -> Result<Option<Vec<u8>>> {
        let meta = match file.symlink_metadata() {
            Ok(m) if m.is_file() => m,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            _ => return Err("storage"),
        };
        if meta.len() > limit as u64 {
            return Err("too_large");
        }
        Ok(Some(fs::read(file).map_err(|_| "storage")?))
    }
    // Called with WRITES held through quota check and atomic replacement.
    fn save(&self, kind: &str, id: &str, data: &[u8], limit: usize) -> Result<()> {
        if data.len() > limit {
            return Err("too_large");
        }
        let dst = self.slot(kind, id)?;
        let mut size = data.len() as u64;
        let mut count = 0;
        for e in fs::read_dir(&self.dir).map_err(|_| "storage")? {
            let e = e.map_err(|_| "storage")?;
            if e.path() != dst {
                size = size.saturating_add(e.metadata().map_err(|_| "storage")?.len());
                count += 1;
            }
        }
        if count >= 256 || size > 64 << 20 {
            return Err("quota");
        }
        let tmp = dst.with_extension(format!("{}.tmp", token()?));
        let mut file = fs::File::create_new(&tmp).map_err(|_| "storage")?;
        let result = file.write_all(data).and_then(|_| file.sync_all());
        drop(file);
        if result.and_then(|_| fs::rename(&tmp, dst)).is_err() {
            let _ = fs::remove_file(tmp);
            return Err("storage");
        }
        Ok(())
    }
    fn load(&self, kind: &str, id: &str) -> Result<Option<Value>> {
        let Some(bytes) = Self::read(
            &self.slot(kind, id)?,
            if kind == "skill" { SKILL } else { 65536 },
        )?
        else {
            return Ok(None);
        };
        let data: Value = serde_json::from_slice(&bytes).map_err(|_| "storage")?;
        if data["id"] != id {
            return Err("storage");
        }
        Ok(Some(data))
    }
    pub(super) fn skill(&self, id: &str) -> Result<Value> {
        let mut data = self.load("skill", id)?.ok_or("missing_skill")?;
        validate(id, &data["files"])?;
        Ok(data["files"].take())
    }
    fn install(&self, id: &str, files: Value) -> Result<()> {
        validate(id, &files)?;
        self.save(
            "skill",
            id,
            json!({"id":id,"files":files}).to_string().as_bytes(),
            SKILL,
        )
    }
    fn write(&self, id: &str, key: &Value, s: &Value) -> Result<()> {
        let mut files = self
            .load("skill", id)?
            .map(|mut m| m["files"].take())
            .unwrap_or(json!({}));
        let key = path(key)?;
        files
            .as_object_mut()
            .ok_or("invalid_skill")?
            .insert(key.to_owned(), s.clone());
        self.install(id, files)
    }
    pub(super) fn list(&self, kind: &str) -> Result<Vec<String>> {
        let mut ids = vec![];
        for e in fs::read_dir(&self.dir).map_err(|_| "storage")? {
            let file = e.map_err(|_| "storage")?.path();
            if !file
                .file_name()
                .and_then(|s| s.to_str())
                .is_some_and(|n| n.starts_with(&format!("{kind}-")) && !n.ends_with(".tmp"))
            {
                continue;
            }
            let Some(b) = Self::read(&file, SKILL)? else {
                continue;
            };
            let v: Value = serde_json::from_slice(&b).map_err(|_| "storage")?;
            let id = name(&v["id"])?;
            if self.slot(kind, id)? == file {
                ids.push(id.to_owned())
            }
        }
        ids.sort();
        Ok(ids)
    }
    pub(super) fn note(&self, id: &str) -> Result<Value> {
        Ok(self
            .load("note", id)?
            .map(|mut v| v["text"].take())
            .unwrap_or(Value::Null))
    }
    pub(super) fn save_note(&self, id: &str, s: &str) -> Result<()> {
        let _guard = WRITES.lock().map_err(|_| "storage")?;
        self.save(
            "note",
            id,
            json!({"id":id,"text":s}).to_string().as_bytes(),
            65536,
        )
    }
    pub(super) fn picture(&self, id: &str) -> Result<Vec<u8>> {
        Self::read(&self.slot("image", id)?, IMAGE)?.ok_or("missing_image")
    }
    fn latest(&self) -> Result<Vec<u8>> {
        let p = fs::read_dir(&self.dir)
            .map_err(|_| "storage")?
            .flatten()
            .map(|e| e.path())
            .filter(|p| {
                p.file_name()
                    .and_then(|s| s.to_str())
                    .is_some_and(|n| n.starts_with("image-") && !n.ends_with(".tmp"))
            })
            .max_by_key(|p| p.metadata().and_then(|m| m.modified()).ok())
            .ok_or("missing_image")?;
        Self::read(&p, IMAGE)?.ok_or("missing_image")
    }
    pub(super) fn save_image(&self, id: &str, bytes: &[u8]) -> Result<()> {
        format(bytes)?;
        let _guard = WRITES.lock().map_err(|_| "storage")?;
        self.save("image", id, bytes, IMAGE)
    }
}
#[derive(Default)]
pub(super) struct Transfers {
    uploads: HashMap<String, Vec<u8>>,
    previews: VecDeque<(String, Vec<u8>)>,
}
impl Transfers {
    pub(super) fn handle(&mut self, s: &Store, r: &Value) -> Result<Value> {
        let id = || name(&r["id"]);
        let offset = match r.get("offset") {
            None => 0,
            Some(n) => n.as_u64().ok_or("offset")? as usize,
        };
        match r["op"].as_str().ok_or("invalid_request")? {
            "list" => return Ok(json!({"skills":s.list("skill")?})),
            "remove" | "deleteAsset" => {
                let kind = if r["op"] == "remove" {
                    "skill"
                } else {
                    "image"
                };
                let _guard = WRITES.lock().map_err(|_| "storage")?;
                let removed = match fs::remove_file(s.slot(kind, id()?)?) {
                    Ok(()) => true,
                    Err(e) if e.kind() == std::io::ErrorKind::NotFound => false,
                    _ => return Err("storage"),
                };
                return Ok(json!({"removed":removed}));
            }
            "write" | "install" => {
                let _guard = WRITES.lock().map_err(|_| "storage")?;
                if r["op"] == "install" {
                    s.install(id()?, r["files"].clone())?
                } else {
                    s.write(id()?, &r["path"], &r["text"])?
                }
            }
            "read" => {
                let files = s.skill(id()?)?;
                return chunk(
                    files[path(&r["path"])?]
                        .as_str()
                        .ok_or("missing_file")?
                        .as_bytes(),
                    offset,
                );
            }
            "upload" => {
                let key = name(&r["upload"])?;
                if !self.uploads.contains_key(key) && self.uploads.len() >= 2 {
                    return Err("busy");
                }
                let bytes = self.uploads.entry(key.to_owned()).or_default();
                if r["offset"].as_u64() != Some(bytes.len() as u64) {
                    return Err("offset");
                }
                let part = B64
                    .decode(r["data"].as_str().ok_or("invalid_upload")?)
                    .map_err(|_| "invalid_upload")?;
                if bytes.len() + part.len() > IMAGE {
                    self.uploads.remove(key);
                    return Err("too_large");
                }
                bytes.extend(part);
                if r["end"] != true {
                    return Ok(json!({"offset":bytes.len()}));
                }
                let data = self.uploads.remove(key).ok_or("invalid_upload")?;
                if r["kind"] == "image" {
                    let k = token()?;
                    s.save_image(&k, &data)?;
                    return Ok(json!({"id":k}));
                }
                if data.len() > SKILL {
                    return Err("too_large");
                }
                let _guard = WRITES.lock().map_err(|_| "storage")?;
                match r["kind"].as_str() {
                    Some("markdown") => s.write(
                        id()?,
                        &r["path"],
                        &json!(std::str::from_utf8(&data).map_err(|_| "invalid_text")?),
                    )?,
                    Some("skill") => s.install(
                        id()?,
                        serde_json::from_slice(&data).map_err(|_| "invalid_skill")?,
                    )?,
                    _ => return Err("invalid_upload"),
                }
                return Ok(json!({"id":id()?}));
            }
            "discard" => {
                self.uploads.remove(name(&r["upload"])?);
            }
            "asset" => return chunk(&s.picture(id()?)?, offset),
            "preview" => {
                let key = if offset == 0 {
                    let k = token()?;
                    let bytes = if r["id"].is_null() {
                        s.latest()?
                    } else {
                        s.picture(id()?)?
                    };
                    if self.previews.len() >= 4 {
                        self.previews.pop_front();
                    }
                    self.previews.push_back((k.clone(), preview(&bytes)?));
                    k
                } else {
                    name(&r["preview"])?.to_owned()
                };
                let i = self
                    .previews
                    .iter()
                    .position(|(k, _)| k == &key)
                    .ok_or("missing_preview")?;
                let mut result = chunk(&self.previews[i].1, offset)?;
                if result["end"] == true {
                    self.previews.remove(i);
                }
                result["preview"] = json!(key);
                return Ok(result);
            }
            _ => return Err("unsupported"),
        }
        Ok(json!({}))
    }
}
