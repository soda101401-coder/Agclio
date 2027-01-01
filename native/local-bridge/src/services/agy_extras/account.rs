use super::{ensure_hub_for_profile, require_hub_for_profile, reply_err, reply_msg_code, reply_ok, resolve_profile, unary_rpc, AgyExtrasState, LiveHubEndpoint, RPC_TIMEOUT};
use crate::session_runtime::{
    auth_catalog::{AuthPhase, ProviderAuthStatus, QuotaWindow},
    types::ProviderId,
};
use axum::{extract::{Query, State}, http::{HeaderMap, StatusCode}, response::Response};
use chrono::{DateTime, Utc};
use serde::Deserialize;
use serde_json::{json, Value};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct AccountQuery {
    runtime_id: Option<String>,
    generation: Option<u64>,
    #[serde(default)]
    force_refresh: bool,
}

async fn query(hub: &LiveHubEndpoint, method: &str, body: Value) -> Result<Value, String> {
    unary_rpc(&hub.base_url, hub.framed_header.clone(), &hub.csrf, method, &body, RPC_TIMEOUT).await
}

pub(super) async fn get_account(
    State(state): State<AgyExtrasState>,
    headers: HeaderMap,
    Query(req): Query<AccountQuery>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(profile) => profile,
        Err(error) => return reply_err(error),
    };
    let hub = match ensure_hub_for_profile(state.host.as_ref(), req.runtime_id.as_deref(), req.generation, Some(&profile)).await {
        Ok(hub) => hub,
        Err(response) => return response,
    };
    let runtime_scope = (!hub.runtime_id.is_empty()).then_some(hub.runtime_id.as_str());
    let prev_signed_in = state
        .auth_catalog
        .as_ref()
        .and_then(|catalog| catalog.get_for_runtime(&profile, ProviderId::Agy, runtime_scope))
        .map(|s| s.phase == AuthPhase::SignedIn);
    let inventory = state
        .auth_catalog
        .as_ref()
        .map(|catalog| catalog.inventory_revision(&profile, ProviderId::Agy, runtime_scope));
    let auth = match query(&hub, "GetAuthStatus", json!({})).await {
        Ok(auth) => auth,
        Err(_) => return reply_msg_code(StatusCode::BAD_GATEWAY, "AGY_HUB_AUTH_UNAVAILABLE", "AGY Hub authentication state unavailable"),
    };
    let Some((signed_in, mut account)) = project_auth_account(&auth) else {
        return reply_msg_code(StatusCode::BAD_GATEWAY, "AGY_HUB_AUTH_UNCONFIRMED", "AGY Hub did not confirm authentication state");
    };
    let (models, quota, quota_windows) = if signed_in {
        let refresh = json!({"forceRefresh": req.force_refresh});
        let (user, local, models, configs, quota_raw) = tokio::join!(
            query(&hub, "GetUserStatus", json!({"metadata": {}})),
            query(&hub, "GetLocalUserInfo", json!({})),
            query(&hub, "GetAvailableModels", refresh.clone()),
            query(&hub, "GetCascadeModelConfigs", json!({"filter": true})),
            query(&hub, "RetrieveUserQuotaSummary", refresh)
        );
        let user = user.unwrap_or(Value::Null);
        let local = local.unwrap_or(Value::Null);
        let user = &user["userStatus"];
        account = project_account(account, user, &local);
        let configs = configs.unwrap_or(Value::Null);
        let models = models.ok().and_then(|r| project_models(&r["response"], &configs));
        let quota_raw = quota_raw.ok();
        let quota = quota_raw.as_ref().and_then(|r| project_quota(&r["response"]));
        let quota_windows = quota_raw.as_ref().map(project_quota_windows).unwrap_or_default();
        (models, quota, quota_windows)
    } else {
        (None, None, Vec::new())
    };
    let current = match require_hub_for_profile(Some(&hub.runtime_id), Some(hub.generation), Some(&profile)).await {
        Ok(hub) => hub,
        Err(response) => return response,
    };
    if current.base_url != hub.base_url || current.framed_header != hub.framed_header || current.csrf != hub.csrf {
        return reply_msg_code(StatusCode::CONFLICT, "AGY_HUB_BINDING_CHANGED", "AGY Hub account binding changed");
    }
    if let (Some(catalog), Some(observed)) = (state.auth_catalog.as_ref(), inventory) {
        let mut status = ProviderAuthStatus::unknown(&profile, ProviderId::Agy);
        status.runtime_id = runtime_scope.map(str::to_owned);
        status.phase = if signed_in { AuthPhase::SignedIn } else { AuthPhase::SignedOut };
        let mut ext = json!({"generation": hub.generation});
        if signed_in {
            let label = text(&account["fullName"]);
            if !label.is_empty() { status.account_label = Some(label.to_owned()); }
            let email = text(&account["email"]);
            if !email.is_empty() { status.email = Some(email.to_owned()); }
            let plan = text(&account["planName"]);
            if !plan.is_empty() { status.plan = Some(plan.to_owned()); }
            status.quotas = quota_windows;
            if let Some(summary) = quota.as_ref() {
                ext["agyQuotaSummary"] = summary.clone();
            }
        }
        status.native_ext = ext;
        let _ = catalog.upsert_observed(status, observed);
    }
    if prev_signed_in != Some(signed_in) || req.force_refresh {
        crate::agy_hub_host::notify_auth_changed(runtime_scope);
    }
    reply_ok(&json!({"success":true,"account":account,"models":models,"quotaSummary":quota}))
}

fn project_auth_account(response: &Value) -> Option<(bool, Value)> {
    let signed_in = crate::agy_hub_rpc::auth_result(response)?;
    Some((signed_in, json!({
        "isLoggedIn": signed_in,
        "grantedScopes": response["authResult"]["grantedScopes"].as_array().cloned().unwrap_or_default()
    })))
}

fn text(value: &Value) -> &str {
    value.as_str().filter(|v| *v != "null").unwrap_or_default()
}

fn project_account(mut account: Value, user: &Value, local: &Value) -> Value {
    let tier = &user["userTier"];
    let plan = &user["planStatus"];
    let plan_info = plan.get("planInfo").filter(|v| v.is_object()).unwrap_or(&user["planInfo"]);
    account["fullName"] = json!(text(&user["name"]));
    account["email"] = json!(text(&user["email"]));
    account["username"] = json!(text(&local["username"]));
    account["homeDir"] = json!(text(&local["homeDirUri"]));
    account["userTier"] = json!(tier["name"].as_str().filter(|v| !v.is_empty()).unwrap_or_else(|| text(&tier["description"])));
    account["userTierId"] = json!(text(&tier["id"]));
    account["userTierDescription"] = json!(text(&tier["description"]));
    account["planName"] = json!(text(&plan_info["planName"]));
    account["teamsTier"] = json!(text(&plan_info["teamsTier"]));
    account["availablePromptCredits"] = json!(signed_number(&plan["availablePromptCredits"]));
    account["availableFlowCredits"] = json!(signed_number(&plan["availableFlowCredits"]));
    account["upgradeSubscriptionUri"] = json!(text(&tier["upgradeSubscriptionUri"]));
    account["upgradeSubscriptionText"] = json!(text(&tier["upgradeSubscriptionText"]));
    account["profilePictureUrl"] = json!(user["profilePictureUrl"].as_str().filter(|v| !v.is_empty() && *v != "null"));
    account
}

fn signed_number(value: &Value) -> Option<i64> {
    value.as_i64().or_else(|| value.as_str()?.parse().ok())
}

pub(crate) fn project_models(response: &Value, configs: &Value) -> Option<Vec<Value>> {
    let models = response["models"].as_object()?;
    let mut keys = Vec::new();
    let mut seen = std::collections::HashSet::new();
    let sort = response["agentModelSorts"].as_array().filter(|s| !s.is_empty())
        .or_else(|| response["battleModeModelSorts"].as_array());
    for group in sort.into_iter().flatten().flat_map(|sort| sort["groups"].as_array().into_iter().flatten()) {
        for key in group["modelIds"].as_array().into_iter().flatten().filter_map(Value::as_str) {
            if !key.is_empty() && seen.insert(key) { keys.push(key); }
        }
    }
    if keys.is_empty() {
        keys.extend(models.iter().filter(|(_, model)| !text(&model["displayName"]).is_empty()).map(|(key, _)| key.as_str()));
    }
    Some(keys.into_iter().filter_map(|key| {
        let model = models.get(key)?;
        if model["disabled"] == true || model["isInternal"] == true { return None; }
        let label = model["displayName"].as_str().filter(|s| !s.is_empty()).unwrap_or(key);
        let raw_model = text(&model["model"]);
        let id = if raw_model.is_empty() || raw_model == "MODEL_UNSPECIFIED" { key } else { raw_model };
        let mut candidates = configs["clientModelConfigs"].as_array().into_iter().flatten().filter(|cfg| {
            cfg["modelId"] == key && cfg["disabled"] != true &&
                cfg["modelOrAlias"]["model"].as_str().is_none_or(|value| value == raw_model || value == "MODEL_UNSPECIFIED")
        });
        let config = candidates.next().filter(|_| candidates.next().is_none());
        let mut seen_contexts = std::collections::HashSet::new();
        let native_context_options = config.into_iter().flat_map(|cfg| cfg["contextWindowOptions"].as_array().into_iter().flatten())
            .filter_map(|option| {
                let name = text(&option["name"]);
                (!name.is_empty() && seen_contexts.insert(name)).then(|| {
                    json!({"name":name,"description":text(&option["description"]),"expensive":option["expensive"]==true})
                })
            }).collect::<Vec<_>>();
        let (base_name, tier, tier_key) = tiered_label(label);
        let lower = format!("{label} {key}").to_ascii_lowercase();
        let family = if lower.contains("claude") { "CLAUDE" } else if lower.contains("gemini") { "GEMINI" } else { "OTHER" };
        let image = model["supportsImages"] == true || config.is_some_and(|c| c["supportsImages"] == true);
        let limit = |name| signed_number(&model[name]).filter(|n| *n > 0 && i32::try_from(*n).is_ok());
        Some(json!({
            "id":id,"key":key,"displayName":label,"family":family,"baseName":base_name,"tier":tier,"labelKey":tier_key,
            "supportsThinking":model["supportsThinking"]==true,"supportsImages":image.then_some(true),
            "description":text(&model["description"]),"isDefault":response["defaultAgentModelId"]==key,
            "nativeMaxTokens":limit("maxTokens"),"nativeMaxOutputTokens":limit("maxOutputTokens"),
            "nativeContextOptions":native_context_options
        }))
    }).collect())
}

fn tiered_label(label: &str) -> (&str, Option<&'static str>, Option<&'static str>) {
    let Some((base, tier)) = label.strip_suffix(')').and_then(|label| label.rsplit_once(" (")) else {
        return (label, None, None);
    };
    let (tier, key) = match tier.to_ascii_lowercase().as_str() {
        "extra low" => ("Extra Low", "effort.extra_low"),
        "extra high" => ("Extra High", "effort.extra_high"),
        "xhigh" => ("XHigh", "effort.xhigh"),
        "extra" => ("Extra", "effort.extra"),
        "max" => ("Max", "effort.max"),
        "high" => ("High", "effort.high"),
        "medium" => ("Medium", "effort.medium"),
        "low" => ("Low", "effort.low"),
        "med" => ("Med", "effort.med"),
        "thinking" => ("Thinking", "mode.thinking"),
        _ => return (label, None, None),
    };
    (base.trim(), Some(tier), Some(key))
}

pub(crate) fn project_quota_windows(quota: &Value) -> Vec<QuotaWindow> {
    let mut out = Vec::new();
    for (g, group) in quota["response"]["groups"].as_array().into_iter().flatten().enumerate() {
        for (b, bucket) in group["buckets"].as_array().into_iter().flatten().enumerate() {
            let Some(remaining) = bucket["remainingFraction"].as_f64().filter(|n| (0.0..=1.0).contains(n)) else {
                continue;
            };
            let window = bucket["window"].as_str().unwrap_or("");
            let reset = &bucket["resetTime"];
            let reset_ms = reset.as_str()
                .and_then(|s| DateTime::parse_from_rfc3339(s).ok())
                .map(|d| d.timestamp_millis())
                .or_else(|| {
                    let sec = signed_number(&reset["seconds"])?;
                    let nanos = signed_number(&reset["nanos"]).unwrap_or(0);
                    sec.checked_mul(1000)?.checked_add(nanos / 1_000_000)
                });
            let marker = window.to_ascii_lowercase();
            out.push(QuotaWindow {
                id: format!("{}:{}:{g}:{b}", group["displayName"].as_str().unwrap_or("group"), window),
                label: bucket["displayName"].as_str().map(str::to_owned),
                used_percent: Some((1.0 - remaining) * 100.0),
                remaining_percent: Some(remaining * 100.0),
                window_duration_mins: if marker.contains("5h") { Some(300) }
                    else if marker.contains("7d") || marker.contains("week") { Some(10080) }
                    else { None },
                resets_at_ms: reset_ms,
                delta_used_percent:None,observed_at_ms:None,
            });
        }
    }
    out
}

pub(crate) fn project_quota(response: &Value) -> Option<Value> {
    let raw = response["groups"].as_array()?;
    let family = |name: &str| {
        let lower = name.to_ascii_lowercase();
        if lower.contains("argon") { "argon".to_owned() }
        else if lower.contains("claude") || lower.contains("gpt") { "claude_gpt".to_owned() }
        else if lower.contains("gemini") { "gemini".to_owned() } else { lower.replace(' ', "_") }
    };
    let groups = raw.iter().map(|group| {
        let name = text(&group["displayName"]);
        let legacy = family(name);
        // A native identity is authoritative. Without one, retain the old
        // family alias only if it identifies a single distinct quota group.
        let id = group["groupId"].as_str().or_else(||group["id"].as_str())
            .filter(|s|!s.is_empty()).map(str::to_owned).unwrap_or_else(|| {
                if raw.iter().filter(|g|family(text(&g["displayName"]))==legacy).count()==1 {
                    legacy
                } else { name.to_ascii_lowercase().replace(' ', "_") }
            });
        let (mut five_hour, mut weekly) = (None, None);
        for bucket in group["buckets"].as_array().into_iter().flatten() {
            let Some(share) = bucket["remainingFraction"].as_f64().filter(|n| (0.0..=1.0).contains(n)) else { continue; };
            let window = text(&bucket["window"]);
            let label = bucket["displayName"].as_str().filter(|s| !s.is_empty()).unwrap_or(window);
            let reset = &bucket["resetTime"];
            let reset_iso = reset.as_str().and_then(|value| DateTime::parse_from_rfc3339(value).ok().map(|dt| dt.to_utc()))
                .or_else(|| DateTime::<Utc>::from_timestamp(
                    signed_number(&reset["seconds"])?,
                    u32::try_from(signed_number(&reset["nanos"]).unwrap_or(0)).ok()?,
                )).map(|value| value.to_rfc3339());
            let value = json!({"window":window,"displayName":label,"remainingFraction":share,
                "remainingPct":format!("{:.1}%",share*100.0),"usedPct":format!("{:.1}%",(1.0-share)*100.0),
                "resetTime":reset_iso,"description":text(&bucket["description"])});
            let marker = window.to_ascii_lowercase();
            if marker.contains("5h") { five_hour = Some(value); }
            else if marker.contains("week") || marker.contains("7d") { weekly = Some(value); }
        }
        json!({"groupId":id,"groupName":name,"description":text(&group["description"]),"fiveHour":five_hour,"weekly":weekly})
    }).collect::<Vec<_>>();
    Some(json!({"groups":groups}))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn projects_native_proto3_empty_result_as_signed_out_not_unknown() {
        for input in [
            json!({"authResult": {}}),
            json!({"authResult": {"hasValidAuth": false}}),
            json!({"authResult": {"verificationRequired": {"verificationUrl": "https://example.invalid"}}}),
        ] {
            let (signed_in, account) = project_auth_account(&input).unwrap();
            assert!(!signed_in);
            assert_eq!(account, json!({"isLoggedIn": false, "grantedScopes": []}));
        }
        let (signed_in, account) = project_auth_account(&json!({"authResult": {"hasValidAuth": true,"grantedScopes":["scope-a"]}})).unwrap();
        assert!(signed_in);
        assert_eq!(account, json!({"isLoggedIn": true, "grantedScopes": ["scope-a"]}));
        for input in [
            json!({}), json!({"authResult": null}), json!({"authResult": []}),
            json!({"authResult": {"hasValidAuth": "false"}}),
        ] {
            assert!(project_auth_account(&input).is_none());
        }
    }

    #[test]
    fn uses_native_model_order_ids_and_limits() {
        let raw = json!({"agentModelSorts":[{"groups":[{"modelIds":["b","a","b","hidden"]}]}],
            "models":{
                "a":{"model":"MODEL_A","displayName":"Gemini A (High)","maxTokens":"1024"},
                "b":{"displayName":"Claude B","supportsImages":true,"supportsThinking":true},
                "hidden":{"displayName":"Unavailable","disabled":true}},
            "defaultAgentModelId":"a"});
        let configs = json!({"clientModelConfigs":[{"modelId":"a","modelOrAlias":{"model":"MODEL_A"},
            "contextWindowOptions":[{"name":"long","description":"native","expensive":true}]}]});
        let models = project_models(&raw, &configs).unwrap();
        assert_eq!(models.len(), 2);
        assert_eq!(models[0]["id"], "b");
        assert_eq!(models[1]["id"], "MODEL_A");
        assert_eq!(models[1]["nativeMaxTokens"], 1024);
        assert_eq!(models[1]["tier"], "High");
        assert_eq!(models[1]["isDefault"], true);
        assert_eq!(models[1]["nativeContextOptions"][0]["name"], "long");
        assert!(project_models(&Value::Null,&configs).is_none());
    }

    #[test]
    fn preserves_distinct_same_family_quota_groups_and_native_catalog_key() {
        let groups = project_quota(&json!({"groups":[
            {"displayName":"Gemini 4 Neon","buckets":[{"window":"5h","remainingFraction":0.4}]},
            {"displayName":"Gemini Flash","buckets":[{"window":"5h","remainingFraction":0.9}]}
        ]})).unwrap();
        assert_ne!(groups["groups"][0]["groupId"], groups["groups"][1]["groupId"]);
        let models=project_models(&json!({"models":{
            "gemini-4-neon-xhigh":{"displayName":"Gemini Neon (XHigh)","model":"MODEL_NATIVE"}}}),&Value::Null).unwrap();
        assert_eq!(models[0]["key"],"gemini-4-neon-xhigh");
        assert_eq!(models[0]["id"],"MODEL_NATIVE");
        let native=project_quota(&json!({"groups":[{"id":"native-id","displayName":"Gemini 4 Neon","buckets":[]}]})).unwrap();
        assert_eq!(native["groups"][0]["groupId"],"native-id");
    }

    #[test]
    fn reports_native_account_and_only_real_quota_windows() {
        let quota = json!({"groups":[{"displayName":"Argon","buckets":[
            {"window":"5h","remainingFraction":1.1},{"window":"week","remainingFraction":0.25,"resetTime":{"seconds":"1700000000"}}]}]});
        let output = project_quota(&quota).unwrap();
        assert!(output["groups"][0]["fiveHour"].is_null());
        assert_eq!(output["groups"][0]["weekly"]["remainingPct"], "25.0%");
        assert_eq!(output["groups"][0]["weekly"]["resetTime"], "2023-11-14T22:13:20+00:00");
        let account = project_account(json!({"isLoggedIn":true}), &json!({"name":"fixture","planStatus":{"availablePromptCredits":"2"}}), &Value::Null);
        assert_eq!(account["fullName"], "fixture");
        assert_eq!(account["availablePromptCredits"], 2);
    }
}
