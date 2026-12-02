//! Shared quick permission catalog. Native adapters supply their currently selectable IDs;
//! the catalog never grants permissions or invents a capability.
use axum::Json;
use serde::{Deserialize, Serialize};

#[derive(Deserialize)]
pub(crate) struct Request {
    source: String,
    ids: Vec<String>,
}

#[derive(Debug, PartialEq, Eq, Serialize)]
pub(crate) struct Shortcut {
    id: String,
    kind: &'static str,
}

fn shortcuts(source: &str, ids: &[String]) -> Vec<Shortcut> {
    // Keep named Codex built-ins separate from user-defined profiles and legacy modes.
    // Access scope and approval policy are different: a native full-access profile
    // does not imply never-ask. AGY Hub artifact review and sandbox are independent.
    let mapping: &[(&str, &str)] = match source {
        "codex-native" => &[(":read-only", "read_only"), (":workspace", "auto"), (":danger-full-access", "full_access")],
        "codex-legacy" => &[("read-only", "read_only"), ("ask", "manual"), ("auto", "auto"), ("full", "full_authority")],
        "claude" => &[("default", "manual"), ("acceptEdits", "edit"), ("auto", "smart"), ("plan", "plan")],
        "opencode" => &[("ask", "manual"), ("default", "default"), ("auto", "auto")],
        "agy-hub" => &[("inherit", "inherit"), ("manual", "manual"), ("wide", "full_access"), ("auto", "auto")],
        "acp:agy" => &[("default", "manual"), ("accept-edits", "edit"), ("auto", "smart"), ("plan", "plan")],
        "acp:claude" => &[("default", "manual"), ("acceptEdits", "edit"), ("auto", "smart"), ("plan", "plan")],
        "acp:codex" => &[("agent-full-access", "full_access")],
        "paseo:codex" => &[("read-only", "read_only"), ("auto", "auto"), ("auto-review", "smart"), ("full-access", "full_access")],
        "paseo:claude" => &[("default", "manual"), ("acceptEdits", "edit"), ("auto", "smart"), ("bypassPermissions", "full_authority")],
        "paseo:opencode" => &[("build", "build"), ("plan", "plan"), ("full-access", "auto")],
        "paseo:agy" => &[("full-access", "full_access")],
        _ => &[],
    };
    mapping.iter().filter(|(id, _)| ids.iter().any(|candidate| candidate.as_str() == *id))
        .map(|(id, kind)| Shortcut { id: (*id).to_owned(), kind: *kind })
        .collect()
}

pub(crate) async fn catalog(Json(request): Json<Request>) -> Json<serde_json::Value> {
    Json(serde_json::json!({ "success": true, "shortcuts": shortcuts(&request.source, &request.ids) }))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn ids(values: &[&str]) -> Vec<String> {
        values.iter().map(|v| (*v).to_owned()).collect()
    }

    #[test]
    fn codex_builtin_profiles_are_exact_and_distinguish_approval() {
        let result = shortcuts("codex-native", &ids(&["custom", "workspace", ":workspace", ":danger-full-access", ":read-only"]));
        assert_eq!(result.iter().map(|v| (v.id.as_str(), v.kind)).collect::<Vec<_>>(),
            vec![(":read-only", "read_only"), (":workspace", "auto"), (":danger-full-access", "full_access")]);
        assert_eq!(shortcuts("codex-legacy", &ids(&["full"]))[0].kind, "full_authority");
    }

    #[test]
    fn filters_unavailable_or_unadapted_modes_and_caps_catalog() {
        assert_eq!(shortcuts("claude", &ids(&["default", "acceptEdits", "auto", "plan", "dontAsk", "bypassPermissions"])).len(), 4);
        assert_eq!(shortcuts("claude", &ids(&["default", "acceptEdits", "plan"])).len(), 3);
        assert!(shortcuts("acp:agy", &ids(&["unexpected", "bypassPermissions"])).is_empty());
        assert!(shortcuts("paseo:custom", &ids(&["full-access"])).is_empty());
        assert_eq!(shortcuts("agy-hub", &ids(&["inherit", "manual", "wide", "auto"])).len(), 4);
    }
}
