use serde::Serialize;
use serde_json::Value;

use super::{ApprovalItem, ApprovalOption, ConfigOption};

fn approval_option_label_key(id: &str, kind: Option<&str>) -> Option<&'static str> {
    match id {
        "accept" | "allow" | "once" => Some("approval.option.allow"),
        "acceptForSession" | "always" => Some("approval.option.allow_session"),
        "decline" => Some("approval.option.decline"),
        "cancel" => Some("approval.option.cancel_turn"),
        "deny" | "reject" => Some("approval.option.deny"),
        "scope:PERMISSION_SCOPE_ONCE" => Some("approval.option.allow_once"),
        "scope:PERMISSION_SCOPE_CONVERSATION" => Some("approval.option.allow_conversation"),
        "scope:PERMISSION_SCOPE_WORKSPACE" => Some("approval.option.allow_workspace"),
        "scope:PERMISSION_SCOPE_GLOBAL" => Some("approval.option.allow_global"),
        _ => match kind {
            Some("allow_once") => Some("approval.option.allow"),
            Some("allow_always") => Some("approval.option.allow_session"),
            Some("reject_once") => Some("approval.option.deny"),
            Some("reject_always") => Some("approval.option.cancel_turn"),
            _ => None,
        },
    }
}

fn approval_item_label_key(kind: &str) -> Option<&'static str> {
    match kind {
        "item/commandExecution/requestApproval" | "execCommandApproval" | "run_command" => {
            Some("approval.title.run_command")
        }
        "item/fileChange/requestApproval" | "applyPatchApproval" | "file_permission" => {
            Some("approval.title.apply_file_changes")
        }
        "item/permissions/requestApproval" | "permission" => {
            Some("approval.title.grant_permissions")
        }
        "mcp_tool" | "mcp" => Some("approval.title.mcp_tool"),
        "browser" | "browser_action" => Some("approval.title.browser_action"),
        "ask_question" | "elicitation" => Some("approval.title.user_input"),
        _ => None,
    }
}

fn config_option_label_key(id: &str) -> Option<&'static str> {
    match id {
        "model" => Some("config.model"),
        "effort" | "reasoningEffort" => Some("config.reasoning_effort"),
        "approvalPolicy" | "permission_mode" | "permissionMode" => Some("config.approval_policy"),
        "sandboxMode" | "sandbox" => Some("config.sandbox"),
        "permissionProfile" => Some("config.permission_profile"),
        "collaborationMode" | "mode" => Some("config.mode"),
        "serviceTier" | "speed" => Some("config.service_tier"),
        "approvalsReviewer" => Some("config.approvals_reviewer"),
        "verbosity" => Some("config.verbosity"),
        "reasoningSummary" => Some("config.reasoning_summary"),
        "webSearch" => Some("config.web_search"),
        "thinking" => Some("config.thinking"),
        _ => None,
    }
}

impl Serialize for ApprovalOption {
    fn serialize<S: serde::Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        #[derive(Serialize)]
        #[serde(rename_all = "camelCase")]
        struct Wire<'a> {
            id: &'a str,
            label: &'a str,
            #[serde(skip_serializing_if = "Option::is_none")]
            label_key: Option<&'static str>,
            #[serde(skip_serializing_if = "Option::is_none")]
            kind: Option<&'a str>,
        }
        Wire {
            id: &self.id,
            label: &self.label,
            label_key: approval_option_label_key(&self.id, self.kind.as_deref()),
            kind: self.kind.as_deref(),
        }
        .serialize(serializer)
    }
}

impl Serialize for ApprovalItem {
    fn serialize<S: serde::Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        #[derive(Serialize)]
        #[serde(rename_all = "camelCase")]
        struct Wire<'a> {
            request_id: &'a str,
            kind: &'a str,
            title: &'a str,
            #[serde(skip_serializing_if = "Option::is_none")]
            label_key: Option<&'static str>,
            #[serde(skip_serializing_if = "Option::is_none")]
            preview: Option<&'a str>,
            #[serde(skip_serializing_if = "<[ApprovalOption]>::is_empty")]
            options: &'a [ApprovalOption],
            #[serde(skip_serializing_if = "Value::is_null")]
            payload: &'a Value,
        }
        Wire {
            request_id: &self.request_id,
            kind: &self.kind,
            title: &self.title,
            label_key: approval_item_label_key(&self.kind),
            preview: self.preview.as_deref(),
            options: &self.options,
            payload: &self.payload,
        }
        .serialize(serializer)
    }
}

impl Serialize for ConfigOption {
    fn serialize<S: serde::Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        #[derive(Serialize)]
        #[serde(rename_all = "camelCase")]
        struct Wire<'a> {
            id: &'a str,
            category: &'a str,
            label: &'a str,
            #[serde(skip_serializing_if = "Option::is_none")]
            label_key: Option<&'static str>,
            #[serde(skip_serializing_if = "Option::is_none")]
            description: Option<&'a str>,
            #[serde(skip_serializing_if = "Option::is_none")]
            control_type: Option<&'a str>,
            value: &'a Value,
            #[serde(skip_serializing_if = "<[Value]>::is_empty")]
            choices: &'a [Value],
        }
        Wire {
            id: &self.id,
            category: &self.category,
            label: &self.label,
            label_key: config_option_label_key(&self.id),
            description: self.description.as_deref(),
            control_type: self.control_type.as_deref(),
            value: &self.value,
            choices: &self.choices,
        }
        .serialize(serializer)
    }
}
