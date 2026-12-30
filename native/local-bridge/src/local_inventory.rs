//! Live local service owners, residency reservations and restart targets.
use super::*;

#[derive(Clone)]
pub(super) struct LocalServicesInventory {
    pub(super) codex: codex_host::Host,
    pub(super) claude: Option<claude_stdio::Host>,
    pub(super) opencode: Option<opencode_host::Host>,
    pub(super) agy_hub: Option<agy_hub_host::LocalInventory>,
    pub(super) dsh: dsh_host::Host,
    pub(super) acp: acp_host::Host,
    pub(super) team_control: Option<services::team_control::TeamControlPlane>,
}

impl LocalServicesInventory {
    // These real native owners occupy capacity even when their individual lease
    // cannot be retired safely (login, private MCP work, unknown/remote jobs).
    // A reservation never grants stop authority for that provider.
    pub(super) async fn residency_reservations(&self, keys: &[session_runtime::residency::Key]) -> usize {
        use session_runtime::types::ProviderId;
        let eligible = |p| keys.iter().filter(|key| key.provider == p).count();
        let acp = self.acp.snapshot()["instances"].as_array().map_or(0, Vec::len);
        let agy = if let Some(h) = &self.agy_hub {
            h.snapshot().await.as_array().map_or(0, |rows| rows.iter()
                .filter(|row| row["bound"] == true || row["phase"] == "failed").count())
        } else { 0 };
        acp + agy
            + self.dsh.occupied_count().saturating_sub(eligible(ProviderId::Dsh))
            + self.codex.active_count().saturating_sub(eligible(ProviderId::Codex))
            + self.claude.as_ref().map_or(0, |h| h.active_count()).saturating_sub(eligible(ProviderId::Claude))
            + self.opencode.as_ref().map_or(0, |h| h.active_count()).saturating_sub(eligible(ProviderId::Opencode))
    }
}

pub(super) async fn local_services_inventory(State(services): State<LocalServicesInventory>) -> Json<serde_json::Value> {
    let claude = services.claude.as_ref().map(|host| {
        host.snapshot().unwrap_or_else(|error| serde_json::json!({"success": false, "error": error}))
    });
    let opencode = services.opencode.as_ref().map(opencode_host::Host::snapshot);
    let (codex, agy_hub, dsh) = tokio::join!(
        services.codex.snapshot(),
        async {
            match &services.agy_hub {
                Some(hub) => Some(hub.snapshot().await),
                None => None,
            }
        },
        services.dsh.snapshot(),
    );
    let recovery = native_recovery_targets(&codex, agy_hub.as_ref(), opencode.as_ref());
    Json(serde_json::json!({
        "success": true,
        "recovery": recovery,
        "codex": codex,
        "claude": claude,
        "opencode": opencode,
        "agyHub": agy_hub,
        "dsh": dsh,
        "acp": services.acp.snapshot(),
        "teamControl": services.team_control.as_ref().map(|tc| tc.health_snapshot_json()),
    }))
}

// The native owner tables determine restart targets; an empty successful
// inventory is authoritative, and an unavailable inventory stays unknown.
fn native_recovery_targets(codex: &serde_json::Value, hub: Option<&serde_json::Value>,
    opencode: Option<&serde_json::Value>) -> serde_json::Value {
    use serde_json::{Value, json};
    fn ids(rows: Option<&Vec<Value>>, key: &str, recover: impl Fn(&Value) -> bool) -> Value {
        match rows {
            Some(rows) => json!(rows.iter().filter(|row| recover(row))
                .filter_map(|row| row[key].as_str().filter(|id| !id.is_empty()))
                .collect::<Vec<_>>()),
            None => Value::Null,
        }
    }
    json!({
        "codex": ids(codex["instances"].as_array(), "instanceId", |row| {
            row["bound"] == true && row["reaped"] != true && row["stopping"] != true
        }),
        "agy": ids(hub.and_then(Value::as_array), "runtimeId", |row| {
            row["bound"] == true && row["phase"] == "starting"
        }),
        "opencode": ids(opencode.and_then(|value| value["instances"].as_array()), "runtimeId", |row| {
            matches!(row["phase"].as_str(), Some("live" | "starting" | "unknown"))
        }),
    })
}

#[cfg(test)]
mod recovery_tests {
    use super::native_recovery_targets;
    use serde_json::json;

    #[test]
    fn native_recovery_uses_owner_inventory_not_android_projections() {
        let codex = json!({"instances":[
            {"instanceId":"ubuntu","bound":true,"running":true},
            {"instanceId":"debian","bound":true,"phase":"unknown"},
            {"instanceId":"termux","bound":true,"stopping":true},
            {"instanceId":"rocky","bound":true,"reaped":true}
        ]});
        let hub = json!([
            {"runtimeId":"termux","bound":false,"phase":"stopped"},
            {"runtimeId":"ubuntu","bound":true,"phase":"starting"},
            {"runtimeId":"fedora","bound":true,"phase":"failed"}
        ]);
        let opencode = json!({"instances":[
            {"runtimeId":"ubuntu","phase":"live"},
            {"runtimeId":"debian","phase":"unknown"},
            {"runtimeId":"termux","phase":"failed"}
        ]});
        assert_eq!(native_recovery_targets(&codex, Some(&hub), Some(&opencode)),
            json!({"codex":["ubuntu","debian"],"agy":["ubuntu"],"opencode":["ubuntu","debian"]}));
        assert_eq!(native_recovery_targets(&json!({"instances":[]}), Some(&json!([])), None),
            json!({"codex":[],"agy":[],"opencode":null}));
    }
}
