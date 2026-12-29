use super::*;

#[test]
fn forwards_exact_native_media_and_does_not_move_shared_refs() {
    let media = |mime: &str, path: &str| SessionAttachment {
        mime_type: Some(mime.into()), path: path.into(),
        reference: true, base64: Some("AA==".into()), ..Default::default()
    };
    let attachments = vec![
        media("image/png", "/uploads/frame.png"),
        media("audio/mpeg", "/uploads/song.mp3"),
        media("video/mp4", "/uploads/clip.mp4"),
        media("application/pdf", "/uploads/document.pdf"),
        SessionAttachment { mime_type:Some("audio/wav".into()), path:"/uploads/large.wav".into(),
            reference:true, ..Default::default() },
        SessionAttachment { mime_type:Some("text/plain".into()), base64:Some("YQ==".into()), ..Default::default() },
        SessionAttachment { mime_type:Some("audio/wav".into()), name:"unavailable.wav".into(), ..Default::default() },
    ];
    let (_, request) = build_send_message_request("cas", &json!("Inspect"), &attachments, &json!({}),
        &SessionCascadeConfig::default(), None);
    let media = request["media"].as_array().unwrap();
    assert_eq!(media.len(), 4);
    for (item,mime) in media.iter().zip(["image/png","audio/mpeg","video/mp4","application/pdf"]) {
        assert_eq!(item["mimeType"],mime);
        assert_eq!(item["inlineData"],"AA==");
        assert!(item.get("uri").is_none(), "shared physical path must never be moved by native Media");
    }
}

#[test]
fn preserves_explicit_native_uri_when_no_inline_payload() {
    let attachment = SessionAttachment { mime_type:Some("application/pdf".into()),
        url:Some("file:///owned/document.pdf".into()), ..Default::default() };
    let (_, request) = build_send_message_request("cas", &json!("Read it"), &[attachment],
        &json!({}), &SessionCascadeConfig::default(), None);
    assert_eq!(request["media"][0]["uri"], "file:///owned/document.pdf");
}
