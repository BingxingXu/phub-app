//! Stateless, credential-free request construction for all runtime front ends.
//! Transport and permission prompts belong to the host, outside the sync ABI.
use rig_core::completion::message::{DocumentSourceKind, Image, ImageMediaType, UserContent};
use rig_core::image_generation::ImageGenerationRequestBuilder;
use serde::Deserialize;
use serde_json::{Value, json};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Request {
    version: u8,
    operation: String,
    model: String,
    prompt: String,
    png: String,
}
fn build(bytes: &[u8]) -> Option<Value> {
    let Request {
        version,
        operation,
        model,
        prompt,
        png,
    } = serde_json::from_slice(bytes).ok()?;
    if version != 1
        || prompt.trim().is_empty()
        || prompt.chars().count() > 3000
        || model.is_empty()
        || model.len() > 128
        || !model
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"-_./:".contains(&b))
        || !png.starts_with("iVBORw0KGgo")
        || png.len() % 4 != 0
        || !png
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"+/=".contains(&b))
    {
        return None;
    }
    let photo = Image {
        data: DocumentSourceKind::base64(png),
        media_type: Some(ImageMediaType::PNG),
        detail: None,
        native: None,
    };
    match operation.as_str() {
        "analyze" => {
            let parts = [UserContent::text(prompt), UserContent::Image(photo)];
            let content: Vec<_> = parts.into_iter().map(|part| match part {
                UserContent::Text(t) => Some(json!({"type":"text","text":t.text})),
                UserContent::Image(Image { data: DocumentSourceKind::Base64(s), .. }) =>
                    Some(json!({"type":"image_url","image_url":{"url":format!("data:image/png;base64,{s}")}})),
                _ => None
            }).collect::<Option<_>>()?;
            Some(json!({"model":model,"messages":[{"role":"user","content":content}]}))
        }
        "edit" => {
            // OpenAI's generations encoder rejects references. Send these fields to /images/edits as multipart.
            let r = ImageGenerationRequestBuilder::new(prompt)
                .image(photo)
                .width(1024)
                .height(1024)
                .build();
            let DocumentSourceKind::Base64(data) = &r.images.first()?.data else {
                return None;
            };
            Some(
                json!({"model":model,"prompt":r.prompt,"size":format!("{}x{}",r.width,r.height),"image":data}),
            )
        }
        _ => None,
    }
}

/// # Safety
/// The caller owns disjoint input (len bytes) and output (cap bytes) for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_rig_image(
    input: *const u8,
    len: usize,
    out: *mut u8,
    cap: usize,
) -> isize {
    if input.is_null() || out.is_null() || len > 8 * 1024 * 1024 {
        return -1;
    }
    std::panic::catch_unwind(|| {
        let Some(value) = build(unsafe { std::slice::from_raw_parts(input, len) }) else {
            return -1;
        };
        let bytes = value.to_string();
        if bytes.len() > cap {
            return -1;
        }
        unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len()) };
        bytes.len() as isize
    })
    .unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn reference_is_required_and_survives_both_encoders() {
        let mut r = json!({"version":1,"operation":"edit","model":"image","prompt":"abc","png":"iVBORw0KGgo="});
        let encode = |v: &Value| build(v.to_string().as_bytes());
        assert_eq!(encode(&r).unwrap()["image"], r["png"]);
        r["operation"] = json!("analyze");
        assert_eq!(
            encode(&r).unwrap()["messages"][0]["content"][1]["image_url"]["url"],
            "data:image/png;base64,iVBORw0KGgo="
        );
        r["url"] = json!("https://example.org");
        assert!(encode(&r).is_none());
        r.as_object_mut().unwrap().remove("url");
        r["png"] = json!("file:///example");
        assert!(encode(&r).is_none());
    }
}
