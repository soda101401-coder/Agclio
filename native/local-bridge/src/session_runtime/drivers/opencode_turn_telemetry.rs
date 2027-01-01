//! OpenCode native receipts are snapshots keyed by assistant or step-part ID,
//! not increments on every message/usage notification.
use super::*;
use crate::session_runtime::turn_telemetry::{
    build_turn_usage_json, merge_turn_usage_into_meta, TurnUsageInput,
};

fn model(row: &Value) -> Option<String> {
    let id = row["modelID"].as_str().or_else(|| row["model"]["id"].as_str())?;
    let provider = row["providerID"].as_str().or_else(|| row["model"]["providerID"].as_str());
    Some(provider.map_or_else(|| id.to_owned(), |p| format!("{p}/{id}")))
}

fn read_usage(tokens: &Value, row: &Value) -> Option<UsageSummary> {
    if !tokens.is_object() { return None; }
    let input = tokens["input"].as_u64().unwrap_or(0);
    let output = tokens["output"].as_u64().unwrap_or(0);
    let reasoning = tokens["reasoning"].as_u64().unwrap_or(0);
    let read = tokens["cache"]["read"].as_u64().or_else(|| tokens["cacheRead"].as_u64()).unwrap_or(0);
    let write = tokens["cache"]["write"].as_u64().or_else(|| tokens["cacheWrite"].as_u64()).unwrap_or(0);
    let total = input.saturating_add(output).saturating_add(reasoning).saturating_add(read).saturating_add(write);
    let cost = row["cost"].as_f64().filter(|v| v.is_finite() && *v >= 0.0);
    if total == 0 && cost.is_none() { return None; }
    Some(UsageSummary {
        input_tokens:input, output_tokens:output, reasoning_tokens:reasoning,
        cached_input_tokens:read, cache_write_input_tokens:write, total_tokens:total,
        cost_usd:cost, cost_currency:cost.map(|_|"USD".into()),
        // OpenCode's native usage.ts merges endpoint charges and catalog calculations;
        // the public receipt doesn't carry that provenance. Never claim exact paid cost.
        cost_estimated:cost.is_some(), ..Default::default()
    })
}

fn sum_usage(total: &mut UsageSummary, row: &UsageSummary) {
    total.input_tokens = total.input_tokens.saturating_add(row.input_tokens);
    total.output_tokens = total.output_tokens.saturating_add(row.output_tokens);
    total.reasoning_tokens = total.reasoning_tokens.saturating_add(row.reasoning_tokens);
    total.cached_input_tokens = total.cached_input_tokens.saturating_add(row.cached_input_tokens);
    total.cache_write_input_tokens = total.cache_write_input_tokens.saturating_add(row.cache_write_input_tokens);
    total.total_tokens = total.total_tokens.saturating_add(row.total_tokens);
    total.total_requests = total.total_requests.saturating_add(row.total_requests);
    total.total_duration_ms = total.total_duration_ms.saturating_add(row.total_duration_ms);
    if let Some(cost)=row.cost_usd {
        total.cost_usd=Some(total.cost_usd.unwrap_or(0.0)+cost);
        total.cost_currency=Some("USD".into());
        total.cost_estimated=true;
    }
}

pub(super) fn sum_message_usage(messages: &[SessionMessage]) -> UsageSummary {
    let mut total = UsageSummary::default();
    for msg in messages {
        if let Ok(row)=serde_json::from_value::<UsageSummary>(msg.meta["opencodeUsage"].clone()) {
            sum_usage(&mut total,&row);
        }
    }
    total
}

fn confirmed_message_model(msg:&SessionMessage)->Option<String>{
    msg.meta["opencodeNativeModel"].as_str().or_else(||msg.meta["turnUsage"]["model"].as_str())
        .filter(|id|!id.trim().is_empty()).map(str::to_owned)
}

fn save_usage(msg:&mut SessionMessage, row:UsageSummary, model_id:Option<String>, pricing:Option<&crate::services::pricing_catalog::PricingService>) {
    if !msg.meta.is_object() { msg.meta=json!({}); }
    let model_id=model_id.or_else(||confirmed_message_model(msg));
    if let Some(model)=model_id.as_ref(){msg.meta["opencodeNativeModel"]=json!(model);}
    msg.meta["opencodeUsage"]=json!(row);
    let input=TurnUsageInput {
        input_tokens:row.input_tokens, output_tokens:row.output_tokens, reasoning_tokens:row.reasoning_tokens,
        cached_tokens:row.cached_input_tokens, cache_creation_tokens:row.cache_write_input_tokens,
        total_tokens:row.total_tokens, model:model_id, request_count:row.total_requests,
        duration_ms:(row.total_duration_ms>0).then_some(row.total_duration_ms),
        native_cost_usd:row.cost_usd,cost_currency:row.cost_currency.clone(), updated_at_ms:msg.updated_at_ms,
        ..Default::default()
    };
    let mut wire=build_turn_usage_json(pricing,ProviderId::Opencode,&input);
    if row.cost_usd.is_some() { wire["costEstimated"]=json!(true); }
    merge_turn_usage_into_meta(&mut msg.meta,wire);
}

fn record_part(msg:&mut SessionMessage, part:&Value)->Option<UsageSummary>{
    let id=part["id"].as_str().filter(|s|!s.is_empty())?;
    let mut row=read_usage(&part["tokens"],part)?;
    row.total_requests=1;
    if !msg.meta.is_object(){msg.meta=json!({});}
    if !msg.meta["opencodeUsageParts"].is_object(){msg.meta["opencodeUsageParts"]=json!({});}
    msg.meta["opencodeUsageParts"][id]=json!(row);
    msg.meta["opencodeUsageContext"]=json!(row.input_tokens.saturating_add(row.cached_input_tokens).saturating_add(row.cache_write_input_tokens));
    let mut total=UsageSummary::default();
    for raw in msg.meta["opencodeUsageParts"].as_object()?.values(){
        if let Ok(part)=serde_json::from_value::<UsageSummary>(raw.clone()){sum_usage(&mut total,&part);}
    }
    Some(total)
}

pub(super) fn hydrate_message_usage(msg:&mut SessionMessage,item:&Value){
    if msg.role != "assistant" {return;}
    let row=item.get("info").unwrap_or(item);
    let mut parts=None;
    for part in item["parts"].as_array().into_iter().flatten().filter(|p|p["type"]=="step-finish"){
        if let Some(sum)=record_part(msg,part){parts=Some(sum);}
    }
    let usage=parts.or_else(||{
        let mut u=read_usage(&row["tokens"],row)?;
        // v2 assistant terminal message is one actual native step. A legacy
        // message without parts does not prove the number of API requests.
        if item.get("info").is_none(){u.total_requests=1;}
        u.total_duration_ms=row["time"]["completed"].as_u64()
            .zip(row["time"]["created"].as_u64()).map(|(end,start)|end.saturating_sub(start)).unwrap_or(0);
        if !msg.meta.is_object(){msg.meta=json!({});}
        msg.meta["opencodeUsageContext"]=json!(u.input_tokens.saturating_add(u.cached_input_tokens).saturating_add(u.cache_write_input_tokens));
        Some(u)
    });
    if let Some(usage)=usage{save_usage(msg,usage,model(row),None);}
}

fn publish(store:&SessionStore,key:&SessionKey,msg:SessionMessage){
    store.apply_delta(key,SessionDelta::MessageUpsert{message:msg});
    if let Some(mut total)=store.inspect_snapshot(key,|s|{
        // The v2 aggregate receipt is the authoritative session total,
        // including background/title usage absent from assistant messages.
        let mut sum=sum_message_usage(&s.messages);
        if s.native_ext["opencodeCumulativeUsage"]==true {
            let mut native=s.usage.clone();
            native.total_requests=sum.total_requests;
            native.total_duration_ms=sum.total_duration_ms;
            return Some(native);
        }
        sum.quota_delta_label=s.usage.quota_delta_label.clone();
        Some(sum)
    }).flatten(){
        // The common store enriches per-model estimated equivalent prices.
        total.cost_estimated|=total.cost_usd.is_some();
        store.apply_delta(key,SessionDelta::UsageUpdated{usage:total});
    }
}

pub(super) fn project_message_usage(store:&SessionStore,key:&SessionKey,info:&Value){
    if info["role"]!="assistant"{return;}
    let Some(id)=info["id"].as_str()else{return;};
    project_context(store,key,&info["tokens"],info);
    let Some(mut msg)=store.inspect_snapshot(key,|s|s.messages.iter().find(|m|m.id==id&&m.role=="assistant").cloned()).flatten()else{return;};
    let observed=model(info);
    if msg.meta["opencodeUsageParts"].is_object(){
        // Step-finish receipts already own these counters. A later native
        // message.updated may be the first event carrying the exact model.
        // Rebind the existing part sum rather than replacing/adding it with
        // the (possibly aggregate) message-level counters.
        if let (Some(observed),Ok(usage))=(observed,serde_json::from_value::<UsageSummary>(msg.meta["opencodeUsage"].clone())){
            if confirmed_message_model(&msg).as_deref()!=Some(observed.as_str()){
                save_usage(&mut msg,usage,Some(observed),store.pricing_service());
                publish(store,key,msg);
            }
        }
        return;
    }
    if let Some(usage)=read_usage(&info["tokens"],info){
        save_usage(&mut msg,usage,observed,store.pricing_service());publish(store,key,msg);
    } else if let Some(observed)=observed{
        // A real message identity can arrive before the first token receipt.
        // Store it on that exact message, not the current UI-selected model.
        if confirmed_message_model(&msg).as_deref()!=Some(observed.as_str()){
            if !msg.meta.is_object(){msg.meta=json!({});}
            msg.meta["opencodeNativeModel"]=json!(observed);
            store.apply_delta(key,SessionDelta::MessageUpsert{message:msg});
        }
    }
}

pub(super) fn project_part_usage(store:&SessionStore,key:&SessionKey,part:&Value){
    let Some(id)=part["messageID"].as_str()else{return;};
    project_context(store,key,&part["tokens"],part);
    let Some(mut msg)=store.inspect_snapshot(key,|s|s.messages.iter().find(|m|m.id==id&&m.role=="assistant").cloned()).flatten()else{return;};
    let model_id=model(part).or_else(||confirmed_message_model(&msg));
    if let Some(usage)=record_part(&mut msg,part){
        save_usage(&mut msg,usage,model_id,store.pricing_service());publish(store,key,msg);
    }
}

pub(super) fn project_step_usage(store:&SessionStore,key:&SessionKey,props:&Value){
    let Some(id)=props["assistantMessageID"].as_str().or_else(||props["messageID"].as_str())else{return;};
    project_context(store,key,&props["tokens"],props);
    let Some(mut msg)=store.inspect_snapshot(key,|s|s.messages.iter().find(|m|m.id==id&&m.role=="assistant").cloned()).flatten()else{return;};
    if let Some(mut usage)=read_usage(&props["tokens"],props){
        usage.total_requests=1;
        let model_id=model(props).or_else(||store.inspect_snapshot(key,|s|{
            (s.run_state.active_turn_id.as_deref()==Some(id)).then(||model(&s.native_ext["step"])).flatten()
        }).flatten()).or_else(|| confirmed_message_model(&msg));
        save_usage(&mut msg,usage,model_id,store.pricing_service());publish(store,key,msg);
    }
}

pub(super) fn project_cumulative_usage(store:&SessionStore,key:&SessionKey,tokens:&Value,props:&Value){
    if let Some(mut usage)=read_usage(tokens,props){
        if let Some((requests,duration,quota))=store.inspect_snapshot(key,|s|{
            let u=sum_message_usage(&s.messages);(u.total_requests,u.total_duration_ms,s.usage.quota_delta_label.clone())
        }){
            usage.total_requests=requests;usage.total_duration_ms=duration;usage.quota_delta_label=quota;
        }
        store.apply_delta(key,SessionDelta::NativeExtPatched{patch:json!({"opencodeCumulativeUsage":true})});
        store.apply_delta(key,SessionDelta::UsageUpdated{usage});
    }
}

pub(super) fn project_context(store:&SessionStore,key:&SessionKey,tokens:&Value,row:&Value){
    let used=read_usage(tokens,row).map(|u|u.input_tokens.saturating_add(u.cached_input_tokens).saturating_add(u.cache_write_input_tokens))
        .or_else(||row["afterTokens"].as_u64()).or_else(||row["window"]["measured"].as_u64()).or_else(||row["estimatedTotal"].as_u64()).or_else(||row["usedTokens"].as_u64());
    if let Some(used_tokens)=used{
        let mut context=store.inspect_snapshot(key,|s|s.context_state.clone()).unwrap_or_default();
        context.used_tokens=used_tokens;
        if let Some(max)=row["contextWindow"].as_u64().or_else(||row["maxTokens"].as_u64()).or_else(||row["limit"]["context"].as_u64()).or_else(||row["window"]["max"].as_u64()){
            context.max_tokens=max;context.max_tokens_estimated=false;
        }
        if let Some(id)=model(row){context.model_id=Some(id);}
        context.percent=(context.max_tokens>0).then(||(used_tokens as f64/context.max_tokens as f64*100.0).clamp(0.0,100.0) as f32);
        store.apply_delta(key,SessionDelta::ContextUpdated{context_state:context});
    }
}
