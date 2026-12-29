//! DSH account state and wallet projections. Native gateway response shapes are
//! interpreted once here, before publishing either auth catalog or UI receipts.
use super::super::obj_str;
use super::{non_empty_str, obj_i64};
use super::account_and_automation::{DshAccountBalance, DshAccountProfile, DshAccountWallet};
use serde::Serialize;
use serde_json::{Map, Value};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum DshAccountStatus {
    SignedOut,
    CredentialStored,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountLinks {
    pub usage_url: String,
    pub top_up_url: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DshSignInAttempt {
    pub id: String,
    pub phase: String,
    pub authorize_url: Option<String>,
    // Preserve the native field name for the established DSH bridge contract.
    #[serde(rename = "expiresAt")]
    pub expires_at_ms: Option<i64>,
    pub error_code: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DshAccountView {
    pub status: DshAccountStatus,
    pub links: Option<DshAccountLinks>,
    pub attempt: Option<DshSignInAttempt>,
}

impl DshAccountView {
    pub fn is_signing_in(&self) -> bool {
        self.status == DshAccountStatus::SignedOut && self.attempt.as_ref().is_some_and(|a| {
            matches!(a.phase.as_str(), "initializing" | "waiting-browser" | "exchanging" | "committing")
        })
    }
}

pub fn normalize_account_view(raw: &Value) -> Option<DshAccountView> {
    let obj = raw.as_object()?;
    let status = match obj_str(obj, "status")? {
        "credential-stored" => DshAccountStatus::CredentialStored,
        "signed-out" => DshAccountStatus::SignedOut,
        _ => return None,
    };
    let links = obj.get("links").and_then(Value::as_object).and_then(|row| {
        Some(DshAccountLinks {
            usage_url: obj_str(row, "usageUrl")?.to_owned(),
            top_up_url: obj_str(row, "topUpUrl")?.to_owned(),
        })
    });
    let attempt = obj.get("attempt").and_then(Value::as_object).and_then(|row| {
        let id = obj_str(row, "id").filter(|id| !id.trim().is_empty())?;
        let phase = obj_str(row, "phase")?;
        if !matches!(phase, "initializing" | "waiting-browser" | "exchanging" | "committing" |
            "succeeded" | "cancelled" | "expired" | "failed") {
            return None;
        }
        let error_code = obj_str(row, "errorCode").map(|code| match code {
            "no-response" | "network" | "protocol" | "expired" | "storage" | "unknown" => code,
            _ => "unknown",
        }).map(str::to_owned);
        Some(DshSignInAttempt {
            id: id.to_owned(),
            phase: phase.to_owned(),
            authorize_url: obj_str(row, "authorizeUrl").map(str::to_owned),
            expires_at_ms: obj_i64(row, "expiresAt"),
            error_code,
        })
    });
    Some(DshAccountView { status, links, attempt })
}

fn ready_account_object(raw: &Value) -> Option<&Map<String, Value>> {
    let obj = raw.as_object()?;
    obj_str(obj, "status").is_none_or(|status| status == "ready").then_some(obj)
}

pub fn normalize_account_profile(raw: &Value) -> Option<DshAccountProfile> {
    let obj = ready_account_object(raw)?;
    let value = obj.get("value").and_then(Value::as_object).unwrap_or(obj);
    Some(DshAccountProfile {
        id: non_empty_str(value, "id"),
        name: non_empty_str(value, "name"),
        contact: non_empty_str(value, "contact"),
        avatar_url: non_empty_str(value, "avatarUrl"),
    })
}

pub fn normalize_account_balance(raw: &Value) -> Option<DshAccountBalance> {
    let obj = ready_account_object(raw)?;
    let wallets = |field: &str| {
        obj.get(field).and_then(Value::as_array).into_iter().flatten().filter_map(|v| {
            let row = v.as_object()?;
            Some(DshAccountWallet {
                currency: obj_str(row, "currency")?.to_owned(),
                balance: obj_str(row, "balance")?.to_owned(),
            })
        }).collect()
    };
    Some(DshAccountBalance { recharge: wallets("value"), bonus: wallets("bonusWallets") })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn state_uses_real_native_attempt_and_known_outcome() {
        let raw = json!({"status":"signed-out","links":{"usageUrl":"https://example.test/usage","topUpUrl":"https://example.test/topup"},
            "attempt":{"id":"att","phase":"waiting-browser","authorizeUrl":"https://example.test/auth","expiresAt":1765300000000_i64,"errorCode":"future-error"}});
        let view = normalize_account_view(&raw).unwrap();
        assert!(view.is_signing_in());
        assert_eq!(json!(view)["attempt"]["expiresAt"], 1765300000000_i64);
        assert_eq!(json!(view)["attempt"]["errorCode"], "unknown");
        assert!(!normalize_account_view(&json!({"status":"signed-out","attempt":{"phase":"waiting-browser"}})).unwrap().is_signing_in());
        assert!(!normalize_account_view(&json!({"status":"credential-stored","attempt":{"id":"att","phase":"succeeded"}})).unwrap().is_signing_in());
        assert!(!normalize_account_view(&json!({"status":"credential-stored","attempt":{"id":"att","phase":"waiting-browser"}})).unwrap().is_signing_in());
        assert!(normalize_account_view(&json!({"status":"unknown"})).is_none());
    }

    #[test]
    fn wallet_values_are_normalized_once_only_for_ready_account() {
        let raw = json!({"status":"ready","value":[{"currency":"CNY","balance":"12.34"},{"currency":"USD"}],
            "bonusWallets":[{"currency":"CNY","balance":"1.50"}]});
        let balance = json!(normalize_account_balance(&raw));
        assert_eq!(balance, json!({"recharge":[{"currency":"CNY","balance":"12.34"}],"bonus":[{"currency":"CNY","balance":"1.50"}]}));
        assert!(normalize_account_balance(&json!({"status":"pending","value":[]})).is_none());
        let profile = normalize_account_profile(&json!({"status":"ready","value":{"name":"  Demo  ","avatarUrl":" ","contact":"user"}})).unwrap();
        assert_eq!(profile.name.as_deref(), Some("Demo"));
        assert!(profile.avatar_url.is_none());
        assert!(normalize_account_profile(&json!({"status":"error"})).is_none());
    }
}
