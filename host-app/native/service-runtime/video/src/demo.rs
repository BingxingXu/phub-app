//! One verified page and its declared service, without account, storage or BLE access.
//! The host asks for permission before presenting the pinned miniapp.
use super::{Worker, send, valid};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{ptr, slice};
use uuid::Uuid;

const PAGE: &[u8] =
    include_bytes!("../../../../../shared/fixtures/android/example-miniapp/main.lynx.bundle");
const DEPENDENCIES: &[u8] = include_bytes!(
    "../../../../../shared/fixtures/android/example-miniapp/service-dependencies.json"
);
const MANIFEST: &[u8] =
    include_bytes!("../../../../../shared/fixtures/android/example-service/manifest.json");
const API: &[u8] =
    include_bytes!("../../../../../shared/fixtures/android/example-service/api.json");
const CODE: &[u8] =
    include_bytes!("../../../../../shared/fixtures/android/example-service/service.js");
const CODE_SHA: &str = "f325a573231e8f8401ba2738f83ff7e0c12d1168f70a403d83508dcdd97fed5a";

fn digest(bytes: &[u8]) -> String {
    Sha256::digest(bytes)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

fn verified() -> Option<&'static str> {
    static IDENTITY: std::sync::OnceLock<Option<String>> = std::sync::OnceLock::new();
    IDENTITY
        .get_or_init(|| verify(MANIFEST, DEPENDENCIES))
        .as_deref()
}

fn verify(manifest: &[u8], dependencies: &[u8]) -> Option<String> {
    valid(
        digest(PAGE) == "6d999862a13d63148040d75ea024119018b503d5c5327329ac67e6692d28c673"
            && digest(manifest)
                == "61b212f698dcd6cdf077e9b8ecc9481de9941db04aaa6d987fac57019551de8c"
            && digest(CODE) == CODE_SHA,
    )?;
    let dependencies: Value = serde_json::from_slice(dependencies).ok()?;
    let m: Value = serde_json::from_slice(manifest).ok()?;
    let service_id = m["serviceId"].as_str()?;
    let api = digest(API);
    valid(
        Uuid::parse_str(service_id).ok()?.to_string() == service_id
            && m["version"] == "1.0.0"
            && m["apiVersion"] == 1
            && m["files"][0]["sha256"] == CODE_SHA
            && m["files"][1]["sha256"] == api
            && dependencies
                == json!({"schemaVersion":1,"dependencies":[{
                    "serviceId":service_id, "apiVersion":1, "versionRange":"^1.0.0",
                    "methods":["getState","stop"],"events":["stateChanged"],"digest":api
                }]}),
    )?;
    Some(service_id.to_owned())
}

// Only the native owner passes this launch frame. It is never an argument
// of a Lynx method. Keep both a wall-clock deadline and a monotonic limit.
struct Binding {
    source: Vec<u8>,
    sha: String,
    version: String,
    expires: u64,
    deadline: std::time::Instant,
}

impl Binding {
    fn now() -> Option<u64> {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .ok()?
            .as_millis()
            .try_into()
            .ok()
    }

    fn parse(frame: &[u8]) -> Option<Self> {
        let sep = frame.iter().take(1024).position(|&c| c == 10)?;
        let header: Value = serde_json::from_slice(&frame[..sep]).ok()?;
        let code = &frame[sep + 1..];
        let version = header["version"].as_str()?;
        let mut parts = version.split('.');
        valid(parts.next() == Some("1"))?;
        for _ in 0..2 {
            let part = parts.next()?;
            valid(part.len() <= 9 && part.parse::<u32>().ok()?.to_string() == part)?;
        }
        let sha = header["sha256"].as_str()?;
        valid(
            parts.next().is_none()
                && header["serviceId"] == verified()?
                && header["apiVersion"] == 1
                && header["api"] == digest(API)
                && (1..=2097152).contains(&code.len())
                && std::str::from_utf8(code).is_ok()
                && sha == digest(code),
        )?;
        let expires = header["expires"].as_u64()?;
        let remaining = expires.checked_sub(Self::now()?)?;
        valid(remaining > 0 && remaining <= 900000)?;
        Some(Self {
            source: code.to_vec(),
            sha: sha.into(),
            version: version.into(),
            expires,
            deadline: std::time::Instant::now() + std::time::Duration::from_millis(remaining),
        })
    }

    fn live(&self) -> bool {
        Self::now().is_some_and(|now| now < self.expires)
            && std::time::Instant::now() < self.deadline
    }
}

pub struct Page {
    binding: Option<Binding>,
    worker: Option<Worker>,
    session: String,
    instance: String,
    seen: std::collections::HashSet<Uuid>,
}

impl Page {
    fn new() -> Self {
        Self {
            binding: None,
            worker: None,
            session: String::new(),
            instance: String::new(),
            seen: Default::default(),
        }
    }

    fn stop(&mut self) {
        if let Some(mut worker) = self.worker.take() {
            let _ = worker.run(br#"{"op":"close","now":0}"#);
        }
        self.session.clear();
        self.instance.clear();
    }

    fn dispatch(&mut self, method: u32, req: Value) -> Option<Value> {
        if self.binding.as_ref().is_some_and(|b| !b.live()) {
            self.stop();
            return None;
        }
        let service_id = verified()?;
        let operation = *["open", "invoke", "close", "getInstallation"].get(method as usize)?;
        let id = req["requestId"].as_str()?;
        let uuid = Uuid::parse_str(id).ok()?;
        valid(
            req["protocolVersion"] == 1
                && req["operation"] == operation
                && uuid.to_string() == id
                && self.seen.len() < 4096
                && self.seen.insert(uuid),
        )?;
        if matches!(operation, "open" | "getInstallation") {
            valid(
                req["serviceId"] == service_id
                    && req["apiVersion"] == 1
                    && req["versionRange"] == "^1.0.0"
                    && req.get("deviceId").is_none(),
            )?;
        }
        let result = if operation == "getInstallation" {
            // Only the version authorized for this page is visible.
            let version = self
                .binding
                .as_ref()
                .map_or("1.0.0", |b| b.version.as_str());
            json!({"serviceId":service_id,"status":"installed","installedVersions":[version],"compatibleVersion":version})
        } else if operation == "open" {
            valid(self.worker.is_none())?;
            let (mut worker, version) = match &self.binding {
                Some(b) => (Worker::service(&b.source, &b.sha)?, b.version.as_str()),
                None => (Worker::service(CODE, CODE_SHA)?, "1.0.0"),
            };
            let reply: Value =
                serde_json::from_slice(&worker.run(br#"{"op":"start","now":0}"#)?).ok()?;
            valid(reply["pending"] == false && reply["timers"] == false)?;
            self.session = Uuid::new_v4().to_string();
            self.instance = format!("demo_{}", Uuid::new_v4().simple());
            self.worker = Some(worker);
            json!({"sessionId":self.session,"instanceId":self.instance,"serviceId":service_id,
                "deviceId":"virtual","apiVersion":1,"version":version})
        } else {
            valid(
                self.worker.is_some()
                    && req["sessionId"] == self.session
                    && req["instanceId"] == self.instance,
            )?;
            if operation == "close" {
                valid(req["serviceId"] == service_id)?;
                self.stop();
                json!({})
            } else {
                let name = req["method"].as_str()?;
                valid(matches!(name, "getState" | "stop") && req["params"] == json!({}))?;
                let input =
                    serde_json::to_vec(&json!({"op":"invoke","now":0,"sessionId":self.session,
                    "method":name,"requestId":id,"params":{},"deadlineMs":2000}))
                    .ok()?;
                let reply: Value =
                    serde_json::from_slice(&self.worker.as_mut()?.run(&input)?).ok()?;
                valid(reply["pending"] == false && reply["timers"] == false)?;
                if name == "getState" {
                    json!({"ready":reply["result"]["ready"].as_bool()?})
                } else {
                    valid(reply["result"] == json!({}))?;
                    json!({})
                }
            }
        };
        if self.binding.as_ref().is_some_and(|b| !b.live()) {
            self.stop();
            return None;
        }
        Some(json!({"ok":true,"requestId":id,"result":result}))
    }
}

// Each native page owns a single handle and serializes calls and teardown.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_demo_template(size: *mut usize) -> *const u8 {
    if size.is_null() || verified().is_none() {
        return ptr::null();
    }
    unsafe { *size = PAGE.len() };
    PAGE.as_ptr()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_demo_bind(
    data: *const u8,
    size: usize,
    binding: *const u8,
    length: usize,
) -> *mut Page {
    if data.is_null()
        || size != PAGE.len()
        || verified().is_none()
        || unsafe { slice::from_raw_parts(data, size) } != PAGE
    {
        return ptr::null_mut();
    }
    let mut page = Page::new();
    if length > 0 {
        if binding.is_null() || length > 2098176 {
            return ptr::null_mut();
        }
        let Some(installed) = Binding::parse(unsafe { slice::from_raw_parts(binding, length) })
        else {
            return ptr::null_mut();
        };
        page.binding = Some(installed);
    }
    Box::into_raw(Box::new(page))
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_demo_dispatch(
    handle: *mut Page,
    method: u32,
    input: *const u8,
    size: usize,
    out: *mut u8,
    capacity: usize,
) -> usize {
    if handle.is_null() || input.is_null() || size > 65536 {
        return 0;
    }
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let request = serde_json::from_slice(unsafe { slice::from_raw_parts(input, size) }).ok()?;
        let reply = unsafe { &mut *handle }.dispatch(method, request)?;
        serde_json::to_vec(&reply).ok()
    }))
    .ok()
    .flatten();
    unsafe { send(result, out, capacity) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_demo_free(handle: *mut Page) {
    if !handle.is_null() {
        let mut page = unsafe { Box::from_raw(handle) };
        page.stop();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_pinned_service_can_supply_the_demo_identity() {
        let id = verified().unwrap();
        let mut deps: Value = serde_json::from_slice(DEPENDENCIES).unwrap();
        assert_eq!(deps["dependencies"][0]["serviceId"], id);
        deps["dependencies"][0]["serviceId"] = json!(Uuid::new_v4().to_string());
        assert!(verify(MANIFEST, &serde_json::to_vec(&deps).unwrap()).is_none());
        let mut manifest: Value = serde_json::from_slice(MANIFEST).unwrap();
        manifest["serviceId"] = deps["dependencies"][0]["serviceId"].clone();
        assert!(
            verify(
                &serde_json::to_vec(&manifest).unwrap(),
                &serde_json::to_vec(&deps).unwrap()
            )
            .is_none()
        );
    }

    #[test]
    fn installed_dependency_binding() {
        let service_id = verified().unwrap();
        let mut code = CODE.to_vec();
        code.extend_from_slice(b"\n// installed release");
        let header = json!({"serviceId":service_id,"apiVersion":1,"version":"1.2.3",
            "api":digest(API),"sha256":digest(&code),"expires":Binding::now().unwrap()+60000});
        let frame = |meta: &Value| {
            let mut bytes = serde_json::to_vec(meta).unwrap();
            bytes.push(10);
            bytes.extend_from_slice(&code);
            bytes
        };
        for (key, value) in [
            ("serviceId", json!("other")),
            ("api", json!("different")),
            ("version", json!("2.0.0")),
            ("expires", json!(0)),
            ("sha256", json!(CODE_SHA)),
        ] {
            let mut bad = header.clone();
            bad[key] = value;
            assert!(Binding::parse(&frame(&bad)).is_none());
        }
        let mut page = Page::new();
        page.binding = Binding::parse(&frame(&header));
        let request = json!({"requestId":Uuid::new_v4().to_string(),"protocolVersion":1,
            "operation":"open","serviceId":service_id,"apiVersion":1,"versionRange":"^1.0.0"});
        let mut status = request.clone();
        status["operation"] = json!("getInstallation");
        status["requestId"] = json!(Uuid::new_v4().to_string());
        assert_eq!(
            page.dispatch(3, status).unwrap()["result"]["compatibleVersion"],
            "1.2.3"
        );
        assert!(page.worker.is_none());
        let answer = page.dispatch(0, request).unwrap();
        assert_eq!(answer["result"]["version"], "1.2.3");
        page.binding.as_mut().unwrap().deadline = std::time::Instant::now();
        assert!(page.dispatch(1, json!({})).is_none());
        assert!(page.worker.is_none());
    }

    #[test]
    fn page_isolation_and_lifecycle() {
        let service_id = verified().unwrap();
        let mut page = Page::new();
        let open = json!({"requestId":Uuid::new_v4().to_string(), "protocolVersion":1,
            "operation":"open","serviceId":service_id,"apiVersion":1,"versionRange":"^1.0.0"});
        let mut other = open.clone();
        other["serviceId"] = json!("unknown");
        assert!(page.dispatch(0, other).is_none());
        let mut open = open;
        open["requestId"] = json!(Uuid::new_v4().to_string());
        let session = page.dispatch(0, open).unwrap()["result"].clone();
        let request = |method: &str| {
            json!({"requestId":Uuid::new_v4().to_string(),
            "sessionId":session["sessionId"],"instanceId":session["instanceId"],
            "protocolVersion":1,"operation":"invoke","method":method,"params":{}})
        };
        let read = request("getState");
        assert!(Page::new().dispatch(1, read.clone()).is_none());
        assert_eq!(
            page.dispatch(1, read.clone()).unwrap()["result"]["ready"],
            true
        );
        assert!(page.dispatch(1, read).is_none());
        assert!(page.dispatch(1, request("setScore")).is_none());
        page.dispatch(1, request("stop")).unwrap();
        assert_eq!(
            page.dispatch(1, request("getState")).unwrap()["result"]["ready"],
            false
        );
        let close = json!({"requestId":Uuid::new_v4().to_string(),"protocolVersion":1,
            "operation":"close","serviceId":service_id,"sessionId":session["sessionId"],"instanceId":session["instanceId"]});
        page.dispatch(2, close).unwrap();
        assert!(page.dispatch(1, request("getState")).is_none());
    }
}
