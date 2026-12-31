//! ACP native usage and cost projection. Context percentages use `0.0..=100.0` on the shared wire.

use crate::session_runtime::{store::SessionStore, types::{SessionDelta, SessionKey, UsageSummary}};
use serde_json::{Value, json};

/// Projects ACP `usage_update` with partial-merge semantics (omitted = keep,
/// explicit `null` = clear, numeric = update) matching Zed / ACP v2 clients.
pub(super) fn project_usage(store: &SessionStore, key: &SessionKey, update: &Value) {
    let used_field = update.get("used");
    let size_field = update.get("size");
    if used_field.is_some() || size_field.is_some() {
        let existing = store
            .inspect_snapshot(key, |snap| snap.context_state.clone())
            .unwrap_or_default();
        let used = match used_field {
            Some(Value::Null) => 0,
            Some(v) => v.as_u64().unwrap_or(existing.used_tokens),
            None => existing.used_tokens,
        };
        let size = match size_field {
            Some(Value::Null) => 0,
            Some(v) => v.as_u64().unwrap_or(existing.max_tokens),
            None => existing.max_tokens,
        };
        let percent = (size > 0).then(|| ((used as f64 / size as f64) * 100.0).min(100.0) as f32);
        store.apply_delta(
            key,
            SessionDelta::ContextUpdated {
                context_state: crate::session_runtime::types::ContextWindowState {
                    used_tokens: used,
                    max_tokens: size,
                    percent,
                    ..Default::default()
                },
            },
        );
    }
    if let Some(cost) = update.get("cost") {
        if cost.is_object() {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "cost": cost }) });
        } else if cost.is_null() {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "cost": Value::Null }) });
        }
    }
    // ACP CumulativeUsage is a full absolute replacement, never a delta or
    // partial merge. It includes child sessions already.
    if let Some(cumulative) = update.get("cumulativeUsage") {
        if let Some(mut next)=read_usage(cumulative) {
            let prior=store.inspect_snapshot(key,|s|s.usage.clone()).unwrap_or_default();
            next.quota_delta_label=prior.quota_delta_label;
            if let Some((usd,cny))=price_models(store,cumulative,next.total_tokens){
                next.equivalent_cost_usd=Some(usd);
                next.equivalent_cost_cny=cny;
            }
            store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"acpAbsoluteUsage":true})});
            store.apply_delta(key,SessionDelta::UsageUpdated{usage:next});
        } else if cumulative.is_null() {
            store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"acpAbsoluteUsage":Value::Null})});
        }
    }
}

fn read_usage(raw:&Value)->Option<UsageSummary>{
    // Native gross counts include their subsets. Absent optional parts remain
    // unknown; summary uses its existing zero/omitted compatibility representation.
    let total=raw["totalTokens"].as_u64()?;
    let read=raw["cachedReadTokens"].as_u64().unwrap_or(0);
    let write=raw["cachedWriteTokens"].as_u64().unwrap_or(0);
    let thought=raw["thoughtTokens"].as_u64().unwrap_or(0);
    Some(UsageSummary {
        input_tokens:raw["inputTokens"].as_u64().unwrap_or(0).saturating_sub(read.saturating_add(write)),
        output_tokens:raw["outputTokens"].as_u64().unwrap_or(0).saturating_sub(thought),
        cached_input_tokens:read,cache_write_input_tokens:write,reasoning_tokens:thought,
        total_tokens:total,..Default::default()
    })
}

fn price_measurement(store:&SessionStore,raw:&Value,model:&str)->Option<(f64,Option<f64>)>{
    let gross_in=raw["inputTokens"].as_u64()?;
    let gross_out=raw["outputTokens"].as_u64()?;
    let read=raw["cachedReadTokens"].as_u64()?;
    let write=raw["cachedWriteTokens"].as_u64()?;
    let reasoning=raw["thoughtTokens"].as_u64()?;
    if gross_in.checked_add(gross_out)?!=raw["totalTokens"].as_u64()? {return None;}
    let svc=store.pricing_service()?;
    let usd=svc.estimate_cost_usd("acp",Some(model),gross_in.checked_sub(read.checked_add(write)?)?,
        gross_out.checked_sub(reasoning)?,reasoning,read,write)?;
    Some((usd,svc.usd_to_cny().map(|fx|usd*fx)))
}

fn price_models(store:&SessionStore,raw:&Value,total:u64)->Option<(f64,Option<f64>)>{
    let models=raw["models"].as_array()?;
    if models.is_empty(){return None;}
    let mut tokens=0u64;
    let mut usd=0.0;
    let mut cny=Some(0.0);
    let mut seen=std::collections::HashSet::new();
    for row in models {
        let model=row["model"].as_str().filter(|m|!m.is_empty())?;
        if !seen.insert(model){return None;}
        let usage=&row["usage"];
        tokens=tokens.checked_add(usage["totalTokens"].as_u64()?)?;
        let price=price_measurement(store,usage,model)?;
        usd+=price.0;
        cny=cny.zip(price.1).map(|(a,b)|a+b);
    }
    (tokens==total).then_some((usd,cny))
}

fn add_delta(total:&mut UsageSummary,delta:&UsageSummary){
    total.input_tokens=total.input_tokens.saturating_add(delta.input_tokens);
    total.output_tokens=total.output_tokens.saturating_add(delta.output_tokens);
    total.cached_input_tokens=total.cached_input_tokens.saturating_add(delta.cached_input_tokens);
    total.cache_write_input_tokens=total.cache_write_input_tokens.saturating_add(delta.cache_write_input_tokens);
    total.reasoning_tokens=total.reasoning_tokens.saturating_add(delta.reasoning_tokens);
    if total.total_tokens==0 {
        total.equivalent_cost_usd=delta.equivalent_cost_usd;
        total.equivalent_cost_cny=delta.equivalent_cost_cny;
    }else{
        total.equivalent_cost_usd=total.equivalent_cost_usd.zip(delta.equivalent_cost_usd).map(|(a,b)|a+b);
        total.equivalent_cost_cny=total.equivalent_cost_cny.zip(delta.equivalent_cost_cny).map(|(a,b)|a+b);
    }
    total.total_tokens=total.total_tokens.saturating_add(delta.total_tokens);
}

pub(super) fn project_token_usage(store:&SessionStore,key:&SessionKey,update:&Value,turn:Option<&str>){
    let raw=&update["usage"];
    let Some(mut delta)=read_usage(raw)else{return;};
    let model=update["model"].as_str().map(str::trim).filter(|s|!s.is_empty());
    if let Some((usd,cny))=model.and_then(|m|price_measurement(store,raw,m)){
        delta.equivalent_cost_usd=Some(usd);delta.equivalent_cost_cny=cny;
    }

    // TokenUsage is newly observed usage but has no aggregate request count
    // (a single notification may cover several model calls). Do not invent one.
    let owned = turn.and_then(|id|store.inspect_snapshot(key,|s|
        s.messages.iter().rev().find(|m|m.role=="assistant"&&m.turn_id.as_deref()==Some(id)).cloned()
    ).flatten());
    if let Some(mut msg)=owned{
        let mut turn_usage=serde_json::from_value::<UsageSummary>(msg.meta["acpTurnUsage"].clone()).unwrap_or_default();
        let previous_model=msg.meta["turnUsage"]["model"].as_str();
        let model_id=if turn_usage.total_tokens==0 || previous_model==model{model.map(str::to_owned)}else{None};
        add_delta(&mut turn_usage,&delta);
        let input=crate::session_runtime::turn_telemetry::TurnUsageInput{
            input_tokens:turn_usage.input_tokens,output_tokens:turn_usage.output_tokens,
            reasoning_tokens:turn_usage.reasoning_tokens,cached_tokens:turn_usage.cached_input_tokens,
            cache_creation_tokens:turn_usage.cache_write_input_tokens,total_tokens:turn_usage.total_tokens,
            model:model_id,..Default::default()
        };
        let mut wire=crate::session_runtime::turn_telemetry::build_turn_usage_json(None,key.provider,&input);
        if let Some(usd)=turn_usage.equivalent_cost_usd{wire["equivalentCostUsd"]=json!(usd);}
        if let Some(cny)=turn_usage.equivalent_cost_cny{wire["equivalentCostCny"]=json!(cny);}
        wire["acpPartitionedPricing"]=json!(true); // don't reprice an unknown split at UI's chosen model
        crate::session_runtime::turn_telemetry::merge_turn_usage_into_meta(&mut msg.meta,wire);
        msg.meta["acpTurnUsage"]=json!(turn_usage);
        store.apply_delta(key,SessionDelta::MessageUpsert{message:msg});
    }
    if let Some(mut next)=store.inspect_snapshot(key,|s|{
        (s.native_ext["acpAbsoluteUsage"]!=true).then(||s.usage.clone())
    }).flatten().or_else(||store.inspect_snapshot(key,|_|()).is_none().then(UsageSummary::default)){
        add_delta(&mut next,&delta);
        next.cost_usd=None;next.cost_currency=None;next.cost_estimated=false;
        store.apply_delta(key,SessionDelta::UsageUpdated{usage:next});
    }
    store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"lastTokenUsage":{
        "usage":raw,"model":model
    }})});
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::ProviderId;

    #[test]
    fn acp_delta_partitions_and_absolute_cumulative_are_not_double_added() {
        let store=SessionStore::new();
        let key=SessionKey::validated("default",ProviderId::Acp,"partition").unwrap();
        let row=json!({"usage":{"totalTokens":120,"inputTokens":100,"outputTokens":20,"cachedReadTokens":40,"cachedWriteTokens":10,"thoughtTokens":5}});
        for _ in 0..2{project_token_usage(&store,&key,&row,None);}
        let sum=store.snapshot(&key).unwrap().usage;
        assert_eq!((sum.total_tokens,sum.input_tokens,sum.output_tokens,sum.cached_input_tokens,sum.cache_write_input_tokens,sum.reasoning_tokens),(240,100,30,80,20,10));
        assert_eq!(sum.total_requests,0);
        project_usage(&store,&key,&json!({"cumulativeUsage":{"totalTokens":300}}));
        let absolute=store.snapshot(&key).unwrap().usage;
        assert_eq!(absolute.total_tokens,300);
        assert_eq!(absolute.input_tokens,0);assert_eq!(absolute.cached_input_tokens,0);
        project_token_usage(&store,&key,&row,None);
        assert_eq!(store.snapshot(&key).unwrap().usage.total_tokens,300);
        project_usage(&store,&key,&json!({"cumulativeUsage":{"totalTokens":100}}));
        assert_eq!(store.snapshot(&key).unwrap().usage.total_tokens,100);
    }

    #[test]
    fn partial_usage_update_preserves_omitted_fields_and_clears_explicit_null_cost() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Acp, "acp-u1").unwrap();
        project_usage(&store, &key, &json!({
            "used": 1000,
            "size": 10000,
            "cost": { "amount": 0.12, "currency": "USD" }
        }));
        let snap1 = store.snapshot(&key).unwrap();
        assert_eq!(snap1.context_state.used_tokens, 1000);
        assert_eq!(snap1.context_state.max_tokens, 10000);
        assert_eq!(snap1.native_ext["cost"]["amount"], 0.12);

        // Partial update with only `used` keeps existing `size` and `cost`.
        project_usage(&store, &key, &json!({ "used": 2500 }));
        let snap2 = store.snapshot(&key).unwrap();
        assert_eq!(snap2.context_state.used_tokens, 2500);
        assert_eq!(snap2.context_state.max_tokens, 10000);
        assert_eq!(snap2.native_ext["cost"]["amount"], 0.12);

        // Explicit `cost: null` clears stale cost.
        project_usage(&store, &key, &json!({ "cost": null }));
        let snap3 = store.snapshot(&key).unwrap();
        assert!(snap3.native_ext.get("cost").is_none());

        // ACP PR #3129 cumulativeUsage patch & nullable inputTokens/outputTokens.
        project_usage(&store, &key, &json!({
            "cumulativeUsage": { "totalTokens": 4200, "inputTokens": null, "outputTokens": 900 }
        }));
        let snap4 = store.snapshot(&key).unwrap();
        assert_eq!(snap4.usage.total_tokens, 4200);
        assert_eq!(snap4.usage.input_tokens, 0);
        assert_eq!(snap4.usage.output_tokens, 900);
    }
}
