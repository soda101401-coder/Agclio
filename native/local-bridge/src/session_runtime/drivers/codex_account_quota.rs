//! Account-wide Codex usage comes from the native account read and sparse notifications.
use super::*;
use crate::session_runtime::auth_catalog::{AuthCatalog, AuthPhase, ProviderAuthStatus, QuotaWindow};
use sha2::{Digest, Sha256};

fn merge_bucket(quotas: &mut Vec<QuotaWindow>, prefix: &str, limits: &Value) {
    for name in ["primary", "secondary"] {
        let w = &limits[name];
        let Some(used) = w["usedPercent"].as_f64().filter(|n| (0.0..=100.0).contains(n)) else { continue; };
        let id = format!("{prefix}:{name}");
        let previous = quotas.iter().position(|q| q.id == id);
        let prior = previous.map(|i| &quotas[i]);
        let window = QuotaWindow {
            id,
            label: limits["limitName"].as_str().map(str::to_owned).or_else(|| prior.and_then(|q| q.label.clone())),
            used_percent: Some(used),
            remaining_percent: Some(100.0 - used),
            window_duration_mins: w["windowDurationMins"].as_i64().or_else(|| prior.and_then(|q| q.window_duration_mins)),
            resets_at_ms: w["resetsAt"].as_i64().and_then(|s| s.checked_mul(1000)).or_else(|| prior.and_then(|q| q.resets_at_ms)),
            delta_used_percent: None,
            observed_at_ms: Some(now_ms()),
        };
        if let Some(i) = previous {
            let old = &mut quotas[i];
            let mut comparable = old.clone(); comparable.delta_used_percent = None;
            if comparable != window { *old = window; }
        } else {
            quotas.push(window);
        }
    }
}

fn read_quotas(result: &Value) -> Vec<QuotaWindow> {
    let mut quotas = Vec::new();
    if let Some(all) = result["rateLimitsByLimitId"].as_object().filter(|m| !m.is_empty()) {
        for (id, limits) in all { merge_bucket(&mut quotas, id, limits); }
    } else {
        let limits = &result["rateLimits"];
        merge_bucket(&mut quotas, limits["limitId"].as_str().unwrap_or("default"), limits);
    }
    quotas
}

fn same_owner(previous: &ProviderAuthStatus, generation: u64, epoch: u64, event_seq: u64) -> bool {
    let ext = &previous.native_ext;
    previous.phase == AuthPhase::SignedIn
        && ext["codexQuotaGeneration"].as_u64() == Some(generation)
        && ext["codexQuotaEpoch"].as_u64() == Some(epoch)
        && ext["codexQuotaReadBoundary"].as_u64().is_some_and(|boundary| event_seq >= boundary)
}

fn account_read_status(profile: &str, runtime: Option<String>, native: Option<&Codex>, receipt: &Value) -> Result<ProviderAuthStatus,DriverError> {
    let body=extract_rpc_result(receipt)?;
    let account=&body["account"];
    let mut status=ProviderAuthStatus::unknown(profile,ProviderId::Codex);
    status.runtime_id=runtime;
    status.phase=if account.is_object(){AuthPhase::SignedIn}else{match body["requiresOpenaiAuth"].as_bool(){
        Some(true)=>AuthPhase::SignedOut,Some(false)=>AuthPhase::SignedIn,None=>return Err(DriverError::unavailable("Codex did not report an authentication state"))
    }};
    status.email=account["email"].as_str().map(str::to_owned);
    status.plan=account["planType"].as_str().map(str::to_owned);
    status.auth_mode=account["type"].as_str().map(str::to_owned);
    let owner=body["workspaceRouting"]["chatgptAccountId"].as_str().filter(|id| !id.is_empty()).map(|id|hex::encode(Sha256::digest(id.as_bytes())));
    if let (Some(native),Some(epoch),Some(boundary))=(native,receipt["account_epoch"].as_u64(),receipt["event_next_seq"].as_u64()){
        status.native_ext=json!({"codexQuotaGeneration":native.generation(),"codexQuotaEpoch":epoch,"codexQuotaReadBoundary":boundary,"codexQuotaOwner":owner});
    } else if let Some(owner)=owner { status.native_ext=json!({"codexQuotaOwner":owner}); }
    Ok(status)
}

// Existing native account/read and quota-read RPCs already carry the stdio
// account epoch and event boundary. They must publish the common catalog too;
// no extra account/read is needed to make Settings and Chat agree.
pub(super) async fn project_auth_receipt(catalog:&AuthCatalog,native:&Codex,runtime:Option<&str>,
    method:&str,receipt:&Value,inventory:crate::session_runtime::inventory_receipt::Revision) {
    let (Some(epoch),Some(boundary))=(receipt["account_epoch"].as_u64(),receipt["event_next_seq"].as_u64()) else{return};
    if !native.is_running_fast() || native.account_epoch().await!=epoch{return}
    let profile=native.profile().to_owned();
    let generation=native.generation();
    match method {
        "account/read" => {
            if let Ok(next)=account_read_status(&profile,runtime.map(str::to_owned),Some(native),receipt) {
                let _=catalog.upsert_observed(next,inventory);
            }
        }
        "account/rateLimits/read" => {
            let Some(previous)=catalog.get_for_runtime(&profile,ProviderId::Codex,runtime) else{return};
            if !same_owner(&previous,generation,epoch,boundary){return}
            let Ok(body)=extract_rpc_result(receipt) else{return};
            let owner=body["accountId"].as_str().filter(|id|!id.is_empty()).map(|id|hex::encode(Sha256::digest(id.as_bytes())));
            if owner.as_deref().zip(previous.native_ext["codexQuotaOwner"].as_str()).is_some_and(|(a,b)|a!=b){return}
            let quotas=read_quotas(body);
            if quotas.is_empty(){return}
            let mut next=previous.clone();
            next.quotas=quotas;
            next.updated_at_ms=now_ms();
            next.native_ext["codexQuotaReadBoundary"]=json!(boundary);
            if let Some(owner)=owner { next.native_ext["codexQuotaOwner"]=json!(owner); }
            if let Some(id)=body["rateLimits"]["limitId"].as_str().filter(|id|!id.is_empty())
                .or_else(||body["rateLimitsByLimitId"].as_object().is_none_or(|map|map.is_empty()).then_some("default")) {
                next.native_ext["codexQuotaDefaultLimitId"]=json!(id);
            }
            let _=catalog.upsert_observed_if(next,inventory,Some(&previous));
        }
        "account/logout" | "account/login/start" => invalidate_account(catalog,&profile,runtime,generation,epoch,boundary,inventory),
        _=>{}
    }
}

fn invalidate_account(catalog:&AuthCatalog,profile:&str,runtime:Option<&str>,generation:u64,epoch:u64,boundary:u64,
    inventory:crate::session_runtime::inventory_receipt::Revision) {
    let Some(previous)=catalog.get_for_runtime(profile,ProviderId::Codex,runtime) else{return};
    // A native read at/after this very change is already a better receipt.
    let ext=&previous.native_ext;
    if ext["codexQuotaGeneration"].as_u64()==Some(generation) && ext["codexQuotaEpoch"].as_u64()==Some(epoch)
        && ext["codexQuotaReadBoundary"].as_u64().is_some_and(|seq|seq>=boundary) {return}
    let mut next=ProviderAuthStatus::unknown(profile,ProviderId::Codex);
    next.runtime_id=runtime.map(str::to_owned);
    next.native_ext=json!({"codexQuotaGeneration":generation,"codexQuotaEpoch":epoch,"codexQuotaReadBoundary":boundary,"codexAccountInvalidated":true});
    let _=catalog.upsert_observed_if(next,inventory,Some(&previous));
}

pub(crate) async fn project_account_change(catalog:&AuthCatalog,native:&Codex,runtime:Option<&str>,frame:&Value) {
    let (Some(epoch),Some(seq))=(frame["accountEpoch"].as_u64(),frame["seq"].as_u64()) else{return};
    if !native.is_running_fast() || native.account_epoch().await!=epoch{return}
    let data=frame.get("data").unwrap_or(&frame["payload"]);
    if !(data["method"]=="account/updated" && data["params"]["reason"]!="workspace_routing_ready"
        || data["method"]=="account/login/completed" && data["params"]["success"]==true){return}
    let inventory=catalog.inventory_revision(native.profile(),ProviderId::Codex,runtime);
    invalidate_account(catalog,native.profile(),runtime,native.generation(),epoch,seq.saturating_add(1),inventory);
}

pub(crate) async fn probe(driver: &CodexDriver, ctx: &DriverContext) -> Result<ProviderAuthStatus, DriverError> {
    let scope = driver.ready_provider_context(ctx,true).await?;
    let r = driver.rpc(&scope,"account/read",json!({"refreshToken":false}),Duration::from_secs(15)).await?;
    let native = driver.resolve_codex(&scope).ok();
    let mut status = account_read_status(&ctx.profile,scope.runtime_id.clone(),native.as_ref(),&r)?;
    let body = extract_rpc_result(&r)?;
    let account = &body["account"];
    let account_epoch = r["account_epoch"].as_u64();
    let routing = body["workspaceRouting"]["chatgptAccountId"].as_str().filter(|id| !id.is_empty());
    if status.phase == AuthPhase::SignedIn {
        if let Ok(reply) = driver.rpc(&scope,"account/rateLimits/read",json!({}),Duration::from_secs(15)).await {
            if let Ok(quota) = extract_rpc_result(&reply) {
                let quota_epoch = reply["account_epoch"].as_u64();
                if account_epoch.is_some() && account_epoch != quota_epoch {
                    return Err(DriverError::conflict("Codex account changed during native quota read"));
                }
                let owner = quota["accountId"].as_str().filter(|id| !id.is_empty());
                if owner.zip(routing).is_some_and(|(a,b)| a != b) {
                    return Err(DriverError::conflict("Codex quota belongs to another account"));
                }
                status.quotas = read_quotas(quota);
                if let (Some(native), Some(epoch), Some(boundary)) =
                    (native.as_ref(), quota_epoch, reply["event_next_seq"].as_u64()) {
                    if native.account_epoch().await != epoch {
                        return Err(DriverError::conflict("Codex account changed during native quota read"));
                    }
                    // Stable owner digest when provided; no account ID or credentials are copied.
                    let digest = owner.or(routing).map(|id| hex::encode(Sha256::digest(id.as_bytes())));
                    let default_limit = quota["rateLimits"]["limitId"].as_str().filter(|s| !s.is_empty())
                        .or_else(|| quota["rateLimitsByLimitId"].as_object().is_none_or(|map| map.is_empty()).then_some("default"));
                    if account.is_object() && !status.quotas.is_empty() {
                        status.native_ext = json!({"codexQuotaGeneration":native.generation(),"codexQuotaEpoch":epoch,
                            "codexQuotaReadBoundary":boundary,"codexQuotaOwner":digest,"codexQuotaDefaultLimitId":default_limit});
                    }
                }
            }
        }
    }
    if let (Some(native), Some(epoch)) = (native.as_ref(), account_epoch) {
        if native.account_epoch().await != epoch {
            return Err(DriverError::conflict("Codex account changed during authentication read"));
        }
    }
    Ok(status)
}

pub(crate) async fn project_notification(catalog: &AuthCatalog, native: &Codex, runtime: Option<&str>, frame: &Value) {
    let (Some(epoch), Some(seq)) = (frame["accountEpoch"].as_u64(),frame["seq"].as_u64()) else { return; };
    if !native.is_running_fast() || native.account_epoch().await != epoch { return; }
    let data = frame.get("data").unwrap_or(&frame["payload"]);
    let limits = data["params"]["rateLimits"].clone();
    let catalog = catalog.clone();
    let profile = native.profile().to_owned();
    let generation = native.generation();
    let runtime = runtime.map(str::to_owned);
    let _ = tokio::task::spawn_blocking(move || {
        let Some(previous) = catalog.get_for_runtime(&profile,ProviderId::Codex,runtime.as_deref()) else { return; };
        if !same_owner(&previous,generation,epoch,seq) { return; }
        // Sparse snapshots never erase another quota bucket or unavailable fields.
        // A null limitId is identifiable only by the recorded native default bucket.
        let Some(prefix) = limits["limitId"].as_str().filter(|s| !s.is_empty())
            .or_else(|| previous.native_ext["codexQuotaDefaultLimitId"].as_str()) else { return; };
        let mut quotas = previous.quotas.clone();
        merge_bucket(&mut quotas, prefix, &limits);
        if quotas != previous.quotas {
            let inventory = catalog.inventory_revision(&profile,ProviderId::Codex,runtime.as_deref());
            let mut next = previous.clone();
            next.quotas = quotas;
            next.updated_at_ms = now_ms();
            next.native_ext["codexQuotaReadBoundary"] = json!(seq.saturating_add(1));
            let _ = catalog.upsert_observed_if(next,inventory,Some(&previous));
        }
    }).await;
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn codex_account_change_retires_old_epoch_without_fabricating_signin() {
        let catalog=AuthCatalog::new();
        let mut old=ProviderAuthStatus::unknown("work",ProviderId::Codex);
        old.runtime_id=Some("rt".into());
        old.phase=AuthPhase::SignedIn;
        old.email=Some("old@example.invalid".into());
        old.native_ext=json!({"codexQuotaGeneration":4,"codexQuotaEpoch":1,"codexQuotaReadBoundary":4});
        catalog.upsert(old.clone());
        invalidate_account(&catalog,"work",Some("rt"),4,2,6,Ok(None));
        let unknown=catalog.get_for_runtime("work",ProviderId::Codex,Some("rt")).unwrap();
        assert_eq!(unknown.phase,AuthPhase::Unknown);
        assert!(unknown.email.is_none());
        assert!(catalog.upsert_observed(old,Ok(None)).is_none());
        let mut latest=unknown;
        latest.phase=AuthPhase::SignedIn;
        latest.email=Some("new@example.invalid".into());
        latest.native_ext=json!({"codexQuotaGeneration":4,"codexQuotaEpoch":2,"codexQuotaReadBoundary":7});
        assert!(catalog.upsert_observed(latest.clone(),Ok(None)).is_some());
        invalidate_account(&catalog,"work",Some("rt"),4,2,6,Ok(None));
        assert_eq!(catalog.get_for_runtime("work",ProviderId::Codex,Some("rt")).unwrap().email,latest.email);
    }

    #[test]
    fn sparse_quota_receipt_preserves_other_windows_and_unknown_values() {
        let mut quotas = read_quotas(&json!({"rateLimitsByLimitId":{
            "codex":{"limitName":"Codex","primary":{"usedPercent":10,"resetsAt":42,"windowDurationMins":300},"secondary":{"usedPercent":20}},
            "extra":{"primary":{"usedPercent":30}}
        }}));
        merge_bucket(&mut quotas,"codex",&json!({"limitId":"codex","limitName":null,"primary":{"usedPercent":15,"resetsAt":null},"secondary":null}));
        assert_eq!(quotas.len(),3);
        let a=quotas.iter().find(|q|q.id=="codex:primary").unwrap();
        assert_eq!((a.used_percent,a.resets_at_ms,a.window_duration_mins,a.label.as_deref()),(Some(15.0),Some(42000),Some(300),Some("Codex")));
        assert_eq!(quotas.iter().find(|q|q.id=="extra:primary").unwrap().used_percent,Some(30.0));
        // A real repeated observation refreshes only the reported window.
        // Equal values do not permit extending any unreported window's lifetime.
        for q in &mut quotas { q.observed_at_ms = Some(1); }
        let old=quotas.clone();
        merge_bucket(&mut quotas,"codex",&json!({"primary":{"usedPercent":15}}));
        let mut values=quotas.clone();
        let primary=values.iter_mut().find(|q|q.id=="codex:primary").unwrap();
        assert!(primary.observed_at_ms.is_some_and(|t|t>1));
        primary.observed_at_ms=Some(1);
        assert_eq!(values,old);
        let unchanged=quotas.clone();
        merge_bucket(&mut quotas,"codex",&json!({"primary":{"usedPercent":null}}));
        assert_eq!(quotas,unchanged);
    }

    #[test]
    fn only_same_native_account_generation_and_post_read_events_can_merge() {
        let mut status=ProviderAuthStatus::unknown("default",ProviderId::Codex);
        status.phase=AuthPhase::SignedIn;
        status.native_ext=json!({"codexQuotaGeneration":3,"codexQuotaEpoch":4,"codexQuotaReadBoundary":5});
        assert!(same_owner(&status,3,4,5));
        assert!(!same_owner(&status,3,4,4));
        assert!(!same_owner(&status,3,5,6));
        assert!(!same_owner(&status,2,4,6));
        status.phase=AuthPhase::SignedOut; assert!(!same_owner(&status,3,4,6));
    }
}
