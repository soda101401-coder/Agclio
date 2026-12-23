//! Static capability declarations kept separate from the larger provider drivers.

use super::types::{ProviderCapabilities, ProviderId};

pub(super) fn acp() -> ProviderCapabilities {
    ProviderCapabilities {
        provider: ProviderId::Acp,
        protocol: "acp".to_owned(),
        permission_model: "acp_permission_options".to_owned(),
        supports_delete: true,
        supports_rename: true,
        supports_archive: true,
        supports_fork: true,
        supports_compact: false,
        supports_revert: false,
        supports_steer: false,
        supports_queue: false,
        supports_slash_commands: true,
        supports_mcp: true,
        native_actions: vec![
            "session_options".to_owned(),
            "close_session".to_owned(),
            "auth_status".to_owned(),
            "authenticate".to_owned(),
            "logout".to_owned(),
            "extension".to_owned(),
        ],
    }
}

pub(super) fn opencode() -> ProviderCapabilities {
    ProviderCapabilities {
        provider: ProviderId::Opencode,
        protocol: "http-sse".to_owned(),
        permission_model: "opencode_rule_permissions".to_owned(),
        supports_delete: true,
        supports_rename: true,
        supports_archive: true,
        supports_fork: true,
        supports_compact: true,
        supports_revert: true,
        supports_steer: false,
        supports_queue: true,
        supports_slash_commands: true,
        supports_mcp: true,
        native_actions: vec![
            "active".to_owned(),
            "agents".to_owned(),
            "commands".to_owned(),
            "command_run".to_owned(),
            "context".to_owned(),
            "export".to_owned(),
            "move_session".to_owned(),
            "skills".to_owned(),
            "mcp_resources".to_owned(),
            "form_list".to_owned(),
            "form_reply".to_owned(),
            "form_cancel".to_owned(),
            "question_reply".to_owned(),
            "question_reject".to_owned(),
            "inbox_list".to_owned(),
            "inbox_update".to_owned(),
            "inbox_delete".to_owned(),
            "permission_list".to_owned(),
            "permission_saved_list".to_owned(),
            "permission_saved_update".to_owned(),
            "permission_saved_delete".to_owned(),
        ],
    }
}
