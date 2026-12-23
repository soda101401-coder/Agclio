//! ACP native usage and cost projection. Context percentages are fractional on the shared wire.

use crate::session_runtime::{store::SessionStore, types::{SessionDelta, SessionKey}};
use serde_json::{Value, json};

pub(super) fn project_usage(store: &SessionStore, key: &SessionKey, update: &Value) {
        if let (Some(used), Some(size)) = (update["used"].as_u64(), update["size"].as_u64()) {
            let percent = (size > 0).then(|| (used as f64 / size as f64).min(1.0) as f32);
            store.apply_delta(
                key,
                SessionDelta::ContextUpdated {
                    context_state: crate::session_runtime::types::ContextWindowState {
                        used_tokens: used,
                        max_tokens: size,
                        percent,
                    },
                },
            );
        }
        if let Some(cost) = update.get("cost").filter(|v| v.is_object()) {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "cost": cost }) });
        }
}
