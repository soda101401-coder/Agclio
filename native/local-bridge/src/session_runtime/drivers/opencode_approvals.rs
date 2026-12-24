use crate::session_runtime::types::{ApprovalItem, ApprovalOption, SessionSnapshot};
use serde_json::Value;

pub(super) fn pending_approval(ev_type: &str, props: &Value) -> Option<ApprovalItem> {
    match ev_type {
        "permission.asked" | "permission.updated" => {
            let request_id = props["id"].as_str().filter(|s| !s.is_empty())?;
            let title = props["title"]
                .as_str()
                .or_else(|| props["action"].as_str())
                .or_else(|| props["permission"].as_str())
                .unwrap_or("Permission")
                .to_owned();
            let preview = props["message"]
                .as_str()
                .or_else(|| props["pattern"].as_str())
                .or_else(|| props["resources"][0].as_str())
                .or_else(|| props["patterns"][0].as_str())
                .or_else(|| props["metadata"]["command"].as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            let options = vec![
                ApprovalOption {
                    id: "once".to_owned(),
                    label: "Allow once".to_owned(),
                    kind: Some("allow_once".to_owned()),
                },
                ApprovalOption {
                    id: "always".to_owned(),
                    label: "Always allow".to_owned(),
                    kind: Some("allow_always".to_owned()),
                },
                ApprovalOption {
                    id: "reject".to_owned(),
                    label: "Reject".to_owned(),
                    kind: Some("reject_once".to_owned()),
                },
            ];
            Some(ApprovalItem {
                request_id: request_id.to_owned(),
                kind: ev_type.to_owned(),
                title,
                preview,
                options,
                payload: props.clone(),
            })
        }
        "question.asked" => {
            let request_id = props["id"].as_str().filter(|s| !s.is_empty())?;
            let title = props["title"]
                .as_str()
                .or_else(|| props["question"].as_str())
                .or_else(|| props["questions"][0]["question"].as_str())
                .unwrap_or("Question")
                .to_owned();
            let preview = props["question"]
                .as_str()
                .or_else(|| props["questions"][0]["question"].as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            Some(ApprovalItem {
                request_id: request_id.to_owned(),
                kind: "question.asked".to_owned(),
                title,
                preview,
                options: Vec::new(),
                payload: props.clone(),
            })
        }
        "form.created" => {
            let form = if props["form"].is_object() {
                &props["form"]
            } else {
                props
            };
            let request_id = form["id"].as_str().filter(|s| !s.is_empty())?;
            let preview = form["description"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            Some(ApprovalItem {
                request_id: request_id.to_owned(),
                kind: "form.created".to_owned(),
                title: form["title"].as_str().unwrap_or("Form").to_owned(),
                preview,
                options: Vec::new(),
                payload: {let mut raw=form.clone();raw["presentation"]=serde_json::json!({"kind":"form","mode":"nativeForm","fields":form["fields"]});raw},
            })
        }
        _ => None,
    }
}

pub(super) fn session_directory(snapshot: &SessionSnapshot) -> Option<&str> {
    snapshot.native_ext["directory"]
        .as_str()
        .or_else(|| snapshot.native_ext["location"]["directory"].as_str())
        .or(snapshot.canonical_meta.cwd.as_deref())
}

pub(super) fn legacy_location(mut endpoint: String, directory: Option<&str>) -> String {
    if let Some(directory) = directory.filter(|dir| !dir.is_empty()) {
        endpoint.push_str("?directory=");
        endpoint.extend(url::form_urlencoded::byte_serialize(directory.as_bytes()));
    }
    endpoint
}
