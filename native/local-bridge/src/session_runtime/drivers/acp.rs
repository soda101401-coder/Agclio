//! Minimal native ACP JSON-RPC 2.0 ProviderDriver & event projector.

use crate::session_runtime::{
    driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
    store::SessionStore,
    types::{
        now_ms, ApprovalItem, ConfigOption, ProviderId, RunPhase, RunState, SessionDelta,
        SessionKey, SessionSnapshot, SessionSummary,
    },
};
use serde_json::{json, Value};

pub struct AcpDriver {
    store: SessionStore,
}

impl AcpDriver {
    pub fn new(store: SessionStore) -> Self {
        Self { store }
    }
}

impl ProviderDriver for AcpDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Acp
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let keys = self.store.list_keys_for(&ctx.profile, Some(ProviderId::Acp));
            Ok(keys
                .into_iter()
                .map(|key| {
                    let phase = self
                        .store
                        .snapshot(&key)
                        .map_or(RunPhase::Idle, |s| s.run_state.phase);
                    SessionSummary {
                        title: key.conversation_id.clone(),
                        key,
                        cwd: None,
                        updated_at_ms: now_ms(),
                        phase,
                        native_ext: Value::Null,
                    }
                })
                .collect())
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let id = params["sessionId"]
                .as_str()
                .or_else(|| params["conversationId"].as_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::bad_request("ACP create requires sessionId"))?;
            let key = SessionKey::validated(&ctx.profile, ProviderId::Acp, id)
                .map_err(DriverError::bad_request)?;
            Ok(self.store.replace_snapshot(SessionSnapshot::empty(key)))
        })
    }

    fn resume_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move { Ok(self.store.snapshot_or_empty(key)) })
    }

    fn send_turn<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        _input: Value,
        _attachments: Vec<crate::session_runtime::types::SessionAttachment>,
        _params: Value,
        _timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Running,
                        active_turn_id: None,
                        status_text: None,
                        error: None,
                    },
                },
            );
            Ok(json!({ "dispatched": true }))
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState::default(),
                },
            );
            Ok(json!({ "cancelled": true }))
        })
    }

    fn respond_approval<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        _result: Option<Value>,
        _error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.store.apply_delta(
                key,
                SessionDelta::ApprovalResolved {
                    request_id: request_id.to_owned(),
                },
            );
            Ok(json!({ "resolved": request_id }))
        })
    }

    fn set_config<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "lastConfigPatch": patch }),
                },
            );
            Ok(json!({ "updated": true }))
        })
    }
}

/// Projects a standard ACP `session/update` notification directly into `SessionStore`.
/// Covers message/thought chunks, tool_call/tool_call_update, plan, available_commands_update,
/// current_mode_update, session_info_update, config_option_update, and permission_request.
pub(crate) fn project_acp_update(store: &SessionStore, key: &SessionKey, update: &Value) {
    let msg_id = update["messageId"]
        .as_str()
        .filter(|s| !s.is_empty())
        .unwrap_or("acp-live")
        .to_owned();
    match update["sessionUpdate"].as_str() {
        Some("agent_message_chunk") => {
            if let Some(delta) = update["content"]["text"].as_str() {
                store.apply_delta(
                    key,
                    SessionDelta::MessageAppend {
                        message_id: msg_id,
                        role: "assistant".to_owned(),
                        turn_id: None,
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        Some("user_message_chunk") => {
            if let Some(delta) = update["content"]["text"].as_str() {
                store.apply_delta(
                    key,
                    SessionDelta::MessageAppend {
                        message_id: update["messageId"].as_str().unwrap_or("acp-user").to_owned(),
                        role: "user".to_owned(),
                        turn_id: None,
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        Some("agent_thought_chunk") => {
            if let Some(delta) = update["content"]["text"].as_str() {
                store.apply_delta(
                    key,
                    SessionDelta::ThoughtAppend {
                        message_id: msg_id,
                        turn_id: None,
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        Some("tool_call") | Some("tool_call_update") => {
            let Some(tool_id) = update["toolCallId"]
                .as_str()
                .or_else(|| update["id"].as_str())
                .filter(|s| !s.is_empty())
            else {
                return;
            };
            let status = match update["status"].as_str() {
                Some("completed" | "success") => "SUCCESS",
                Some("failed" | "error") => "FAILED",
                Some("cancelled") => "TERMINATED",
                _ => "RUNNING",
            }
            .to_owned();
            let raw_kind = update["kind"].as_str().unwrap_or("mcp");
            let kind = match raw_kind {
                "execute" | "bash" => "bash",
                "edit" | "write" => "edit_file",
                "read" => "view_file",
                "search" | "fetch" => "search_web",
                _ => "mcp",
            }
            .to_owned();
            let output = update["content"]
                .as_array()
                .map(|arr| {
                    arr.iter()
                        .filter_map(|c| c["content"]["text"].as_str().or_else(|| c["text"].as_str()))
                        .collect::<Vec<_>>()
                        .join("\n")
                })
                .or_else(|| update["rawOutput"].as_str().map(str::to_owned))
                .unwrap_or_default();
            store.apply_delta(
                key,
                SessionDelta::ToolRecordUpsert {
                    message_id: msg_id,
                    turn_id: None,
                    tool: crate::session_runtime::types::ToolRecord {
                        id: tool_id.to_owned(),
                        kind,
                        name: update["title"].as_str().unwrap_or(raw_kind).to_owned(),
                        status,
                        command: update["rawInput"]["command"]
                            .as_str()
                            .or_else(|| update["title"].as_str())
                            .map(str::to_owned),
                        output,
                        exit_code: None,
                        meta: update.clone(),
                    },
                },
            );
        }
        Some("config_option_update") => {
            if let Some(options) = update["configOptions"].as_array() {
                let parsed = options
                    .iter()
                    .filter_map(|opt| {
                        Some(ConfigOption {
                            id: opt["id"].as_str()?.to_owned(),
                            category: opt["category"].as_str().unwrap_or("other").to_owned(),
                            label: opt["name"].as_str().unwrap_or("").to_owned(),
                            value: opt["currentValue"].clone(),
                            choices: opt["options"].as_array().cloned().unwrap_or_default(),
                        })
                    })
                    .collect();
                store.apply_delta(
                    key,
                    SessionDelta::ConfigUpdated {
                        config_options: parsed,
                    },
                );
            }
        }
        Some("plan") => {
            store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "plan": update["entries"] }),
                },
            );
        }
        Some("available_commands_update") => {
            store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "availableCommands": update["availableCommands"] }),
                },
            );
        }
        Some("current_mode_update") => {
            store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "currentMode": update["currentModeId"] }),
                },
            );
        }
        Some("session_info_update") => {
            store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "sessionInfo": update }),
                },
            );
        }
        Some("permission_request") => {
            if let Some(request_id) = update["requestId"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    key,
                    SessionDelta::ApprovalAdded {
                        approval: ApprovalItem {
                            request_id: request_id.to_owned(),
                            kind: "acp_permission".to_owned(),
                            title: update["title"].as_str().unwrap_or("Permission").to_owned(),
                            payload: update.clone(),
                        },
                    },
                );
            }
        }
        _ => {}
    }
}
