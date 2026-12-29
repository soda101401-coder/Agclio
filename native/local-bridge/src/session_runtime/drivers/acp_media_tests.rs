use super::*;

#[test]
fn actual_native_media_mime_and_binary_resource_links_are_preserved() {
    let attachments = [
        SessionAttachment { mime_type:Some("audio/wav".into()), base64:Some("AA==".into()), ..Default::default() },
        SessionAttachment { mime_type:Some("video/mp4".into()), is_audio:true, base64:Some("AQ==".into()), ..Default::default() },
        SessionAttachment { mime_type:Some("application/pdf".into()), url:Some("file:///uploads/doc.pdf".into()),
            name:"doc.pdf".into(), ..Default::default() },
        SessionAttachment { mime_type:Some("image/png".into()), base64:Some("Ag==".into()), ..Default::default() },
    ];
    let blocks=build_prompt_blocks(&json!("Inspect"),&attachments).unwrap();
    assert_eq!(blocks[1],json!({"type":"audio","mimeType":"audio/wav","data":"AA=="}));
    assert_eq!(blocks[2]["type"],"resource");
    assert_eq!(blocks[2]["resource"]["mimeType"],"video/mp4");
    assert_eq!(blocks[2]["resource"]["blob"],"AQ==");
    assert_eq!(blocks[3],json!({"type":"resource_link","uri":"file:///uploads/doc.pdf","name":"doc.pdf","mimeType":"application/pdf"}));
    assert_eq!(blocks[4],json!({"type":"image","mimeType":"image/png","data":"Ag=="}));
}
