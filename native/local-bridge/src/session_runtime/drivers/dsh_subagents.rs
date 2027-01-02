//! DSH reports child identity on the parent and turn timing on the child.
use super::*;
use crate::session_runtime::subagent_types::SessionSubagent;

// A child's previously opened address, or its parent's native catalog, is the actual durable navigation address.
// Never treat a fork-inherited descriptor, a tool ID, or the current UI model as that address.
pub(super) fn is_native_child(store: &SessionStore, key: &SessionKey) -> bool {
    store.inspect_snapshot(key, |snapshot| snapshot.native_ext["dshSubagentAddress"]["kind"] == "subagent").unwrap_or(false)
}

pub(super) fn child_parent(store: &SessionStore, key: &SessionKey, endpoint: &EndpointOwner) -> Option<(String,String)> {
    if session_owner(store, key).as_ref() == Some(endpoint) {
        if let Some(address) = store.inspect_snapshot(key, |snapshot| {
            let address = &snapshot.native_ext["dshSubagentAddress"];
            (address["kind"] == "subagent" && address["childSessionId"].as_str() == Some(key.conversation_id.as_str()))
                .then(|| Some((address["parentSessionId"].as_str()?.to_owned(), address["mode"].as_str()?.to_owned()))).flatten()
        }).flatten() {
            return Some(address);
        }
    }
    store.list_keys_for(&key.profile, Some(ProviderId::Dsh)).into_iter().find_map(|parent| {
        if parent == *key || session_owner(store, &parent).as_ref() != Some(endpoint) { return None; }
        let child_mode = store.inspect_snapshot(&parent, |snapshot| {
            snapshot.native_ext["dshSubagentCatalog"].as_array()?.iter()
                .find(|entry| entry["id"].as_str()==Some(key.conversation_id.as_str()) && entry["mode"]!="external")
                .map(|entry| match entry["mode"].as_str() { Some("continuable") => "continuable", Some("one-shot") => "one-shot", _ => "unknown" }.to_owned())
        }).flatten()?;
        Some((parent.conversation_id,child_mode))
    })
}

pub(super) fn project_tool(store: &SessionStore, key: &SessionKey, ev: &Value) {
    let ev = if ev.get("toolId").or_else(|| ev.get("id")).is_some() {
        ev
    } else {
        &ev["data"]
    };
    let Some(tool_id) = ev["toolId"].as_str().or_else(|| ev["id"].as_str()) else {
        return;
    };
    let tool = ToolRecord {
        id: tool_id.to_owned(),
        kind: ev["kind"].as_str().unwrap_or("mcp").to_owned(),
        name: ev["name"].as_str().unwrap_or("tool").to_owned(),
        status: ev["status"].as_str().unwrap_or("RUNNING").to_owned(),
        command: ev["command"].as_str().map(str::to_owned),
        output: ev["output"].as_str().unwrap_or("").to_owned(),
        exit_code: ev["exitCode"].as_i64().map(|v| v as i32),
        meta: ev["meta"].clone(),
    };
    let turn = ev["requestId"].as_str();
    super::super::subagent_projection::project_tool_subagent(store, key, &tool, turn);
    store.apply_delta(
        key,
        SessionDelta::ToolRecordUpsert {
            message_id: ev["messageId"].as_str().unwrap_or("dsh-live").to_owned(),
            turn_id: turn.map(str::to_owned),
            tool,
        },
    );
}

// Control baseline may arrive before session/follow. Keep catalog and timing facts
// for this mux generation, never infer activity from catalog membership.
#[derive(Default)]
pub(super) struct Children {
    catalogs: HashMap<SessionKey, (u64, Vec<Value>)>,
    timing: HashMap<String, (u64, &'static str, i64)>,
}

impl Children {
    fn observe(&mut self, id: &str, seq: u64, timing: &Value) -> bool {
        let (state, at) = if let Some(since) = timing["active"]["since"].as_i64() {
            ("running", since)
        } else if let Some(end) = timing["lastTurnEndedAt"].as_i64() {
            // A non-completed turn does not distinguish failure from interruption.
            (
                if timing["lastTurnCompleted"] == true {
                    "completed"
                } else {
                    "inactive"
                },
                end,
            )
        } else {
            return false;
        };
        if let Some((seen, prev, time)) = self.timing.get_mut(id) {
            if seq <= *seen {
                return false;
            }
            *seen = seq;
            if (*prev, *time) == (state, at) {
                return false;
            }
        }
        self.timing.insert(id.to_owned(), (seq, state, at));
        true
    }

    pub(super) fn catalog(
        &mut self,
        store: &SessionStore,
        key: &SessionKey,
        seq: u64,
        entries: &Value,
    ) {
        let Some(entries) = entries.as_array() else {
            return;
        };
        if self.catalogs.get(key).is_some_and(|(seen, _)| *seen > seq) {
            return;
        }
        let (_, previous) = self
            .catalogs
            .insert(key.clone(), (seq, entries.clone()))
            .unwrap_or_default();
        for row in previous {
            if let Some(id) = row["id"]
                .as_str()
                .filter(|id| !entries.iter().any(|r| r["id"] == *id))
            {
                self.remove(store, key, id);
            }
        }
        let catalog = Value::Array(entries.clone());
        store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch: json!({"dshSubagentCatalog":catalog.clone()}) },
            |current| current.is_some_and(|snapshot| snapshot.native_ext["dshSubagentCatalog"] != catalog));
        for entry in entries {
            self.publish(store, key, entry);
        }
    }

    fn remove(&self, store: &SessionStore, key: &SessionKey, id: &str) {
        store.apply_delta_if(
            key,
            SessionDelta::SubagentRemoved {
                subagent_id: id.into(),
            },
            |s| s.is_some_and(|s| s.subagents.iter().any(|a| a.subagent_id == id)),
        );
    }

    fn publish(&self, store: &SessionStore, key: &SessionKey, entry: &Value) {
        let Some(id) = entry["id"]
            .as_str()
            .filter(|id| !id.is_empty() && *id != key.conversation_id)
        else {
            return;
        };
        if entry["mode"] == "external" {
            return;
        }
        let Some(&(_, status, updated_at_ms)) = self.timing.get(id) else {
            return;
        };
        if status == "inactive" {
            self.remove(store, key, id);
            return;
        }
        let parent_tool_call_id = entry["parentToolCallId"]
            .as_str()
            .or_else(|| entry["toolCallId"].as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        let subagent = SessionSubagent {
            subagent_id: id.into(),
            child_session_id: Some(id.into()),
            parent_tool_call_id,
            role: entry["name"].as_str().map(str::to_owned),
            task_prompt: entry["label"].as_str().map(str::to_owned),
            agent_type: None,
            result_summary: None,
            turn_id: None,
            status: status.into(),
            updated_at_ms,
            can_cancel: false,
            duration_ms: None,
            child_activity: None,
            acp_activity: None,
        };
        if !store
            .inspect_snapshot(key, |s| s.subagents.contains(&subagent))
            .unwrap_or(false)
        {
            store.apply_delta(key, SessionDelta::SubagentUpdated { subagent });
        }
    }

    pub(super) fn control(&mut self, store: &SessionStore, keys: &[SessionKey], frame: &Value) {
        if frame["type"] == "baseline" {
            let Some(all) = frame["value"]["projections"].as_object() else {
                return;
            };
            for (id, block) in all {
                if let Some(seq) = block["asOfSeq"].as_u64() {
                    self.observe(id, seq, &block["values"]["subagentTiming"]);
                }
            }
            for key in keys {
                if let Some(block) = all.get(&key.conversation_id) {
                    self.catalog(
                        store,
                        key,
                        block["asOfSeq"].as_u64().unwrap_or(0),
                        &block["values"]["subagentCatalog"],
                    );
                }
            }
            return;
        }
        if frame["type"] != "projection" {
            return;
        }
        let (Some(id), Some(seq), Some(changes)) = (
            frame["sessionId"].as_str(),
            frame["seq"].as_u64(),
            frame["changes"].as_array(),
        ) else {
            return;
        };
        for change in changes {
            let value = &change["val"];
            if change["key"] == "subagentCatalog" {
                if let Some(key) = keys.iter().find(|k| k.conversation_id == id) {
                    self.catalog(store, key, seq, value);
                }
            } else if change["key"] == "subagentTiming" && self.observe(id, seq, value) {
                for key in keys {
                    if let Some(entry) = self
                        .catalogs
                        .get(key)
                        .and_then(|(_, rows)| rows.iter().find(|r| r["id"] == id))
                    {
                        self.publish(store, key, entry);
                    }
                }
            }
        }
    }
}
