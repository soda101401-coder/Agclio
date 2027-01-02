//! Unified per-turn telemetry, equivalent API pricing, observed quota-delta attribution,
//! and single-model context-window enrichment for Rust SessionRuntime.

#[path = "turn_quota_delta.rs"]
mod quota_delta;
pub(crate) use quota_delta::TurnQuotaTracker;

use crate::{
    services::pricing_catalog::PricingService,
    session_runtime::types::{ContextWindowState, ModelUsageRecord, ProviderId, SessionSnapshot, UsageSummary},
};
use serde_json::{json, Map, Value};

#[derive(Debug, Clone, Default)]
pub(crate) struct TurnUsageInput {
    pub input_tokens: u64,
    pub output_tokens: u64,
    pub reasoning_tokens: u64,
    pub cached_tokens: u64,
    pub cache_creation_tokens: u64,
    pub total_tokens: u64,
    pub model: Option<String>,
    pub duration_ms: Option<u64>,
    pub request_count: u32,
    pub native_cost_usd: Option<f64>,
    pub cost_currency: Option<String>,
    pub cost_detail: Option<String>,
    pub quota_delta_label: Option<String>,
    pub updated_at_ms: i64,
}

impl TurnUsageInput {
    pub(crate) fn has_tokens(&self) -> bool {
        self.input_tokens > 0
            || self.output_tokens > 0
            || self.reasoning_tokens > 0
            || self.cached_tokens > 0
            || self.cache_creation_tokens > 0
            || self.total_tokens > 0
    }
}

/// Builds a standardized `meta["turnUsage"]` JSON object, automatically computing
/// equivalent API USD cost (and optional CNY summary) via `PricingService` when
/// no provider-native monetary cost is reported.
pub(crate) fn build_turn_usage_json(
    pricing: Option<&PricingService>,
    provider: ProviderId,
    input: &TurnUsageInput,
) -> Value {
    let model = input
        .model
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let total_tokens = if input.total_tokens > 0 {
        input.total_tokens
    } else {
        input
            .input_tokens
            .saturating_add(input.output_tokens)
            .saturating_add(input.reasoning_tokens)
            .saturating_add(input.cached_tokens)
            .saturating_add(input.cache_creation_tokens)
    };
    let mut cost_usd = input
        .native_cost_usd
        .filter(|v| v.is_finite() && *v >= 0.0);
    let mut cost_currency = input
        .cost_currency
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    let mut cost_estimated = false;
    let mut cost_detail = input
        .cost_detail
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);

    let disjoint = input.input_tokens.saturating_add(input.output_tokens)
        .saturating_add(input.reasoning_tokens).saturating_add(input.cached_tokens)
        .saturating_add(input.cache_creation_tokens);
    let has_priceable_partition = disjoint > 0 && disjoint == total_tokens;
    if cost_usd.is_none() && has_priceable_partition {
        if let Some(svc) = pricing {
            if let Some(est) = svc.estimate_cost_usd(
                provider.as_str(),
                model,
                input.input_tokens,
                input.output_tokens,
                input.reasoning_tokens,
                input.cached_tokens,
                input.cache_creation_tokens,
            ) {
                cost_usd = Some(est);
                cost_currency = Some("USD".to_owned());
                cost_estimated = true;
                if cost_detail.is_none() {
                    cost_detail = Some(match svc.usd_to_cny() {
                        Some(fx) => format!("≈¥{:.4}", est * fx),
                        None => "API".to_owned(),
                    });
                }
            }
        }
    }

    // Whole-turn duration includes tool execution, network, and idle time.
    // Do not present output / wall-clock duration as native generation speed.

    let mut obj = Map::new();
    obj.insert("inputTokens".to_owned(), json!(input.input_tokens));
    obj.insert("outputTokens".to_owned(), json!(input.output_tokens));
    if input.reasoning_tokens > 0 {
        obj.insert("reasoningTokens".to_owned(), json!(input.reasoning_tokens));
    }
    if input.cached_tokens > 0 {
        obj.insert("cachedTokens".to_owned(), json!(input.cached_tokens));
    }
    if input.cache_creation_tokens > 0 {
        obj.insert(
            "cacheCreationTokens".to_owned(),
            json!(input.cache_creation_tokens),
        );
    }
    obj.insert("totalTokens".to_owned(), json!(total_tokens));
    if let Some(m) = model {
        obj.insert("model".to_owned(), json!(m));
    }
    if let Some(ms) = input.duration_ms.filter(|&v| v > 0) {
        obj.insert("durationMs".to_owned(), json!(ms));
    }
    if input.request_count > 0 {
        obj.insert("requestCount".to_owned(), json!(input.request_count));
    }
    if let Some(cost) = cost_usd {
        obj.insert("costUsd".to_owned(), json!(cost));
    }
    if let Some(svc) = pricing {
        if has_priceable_partition {
            if let Some(usd) = svc.estimate_cost_usd(provider.as_str(), model, input.input_tokens,
                input.output_tokens, input.reasoning_tokens, input.cached_tokens, input.cache_creation_tokens) {
                obj.insert("equivalentCostUsd".to_owned(), json!(usd));
                if let Some(fx) = svc.usd_to_cny() {
                    obj.insert("equivalentCostCny".to_owned(), json!(usd * fx));
                }
            }
        }
    }
    if let Some(cur) = cost_currency {
        obj.insert("costCurrency".to_owned(), json!(cur));
    }
    if cost_estimated {
        obj.insert("costEstimated".to_owned(), json!(true));
    }
    if let Some(detail) = cost_detail {
        obj.insert("costDetail".to_owned(), json!(detail));
    }
    if let Some(quota) = input
        .quota_delta_label
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        obj.insert("quotaDeltaLabel".to_owned(), json!(quota));
    }
    if input.updated_at_ms > 0 {
        obj.insert("updatedAtMs".to_owned(), json!(input.updated_at_ms));
    }
    Value::Object(obj)
}

/// Merges a freshly built `turnUsage` object into `message.meta`, preserving existing
/// non-null `quotaDeltaLabel` or `durationMs` when the new payload omits them.
pub(crate) fn merge_turn_usage_into_meta(meta: &mut Value, mut turn_usage: Value) {
    if !meta.is_object() {
        *meta = json!({});
    }
    if let (Some(existing), Some(next)) = (
        meta.get("turnUsage").and_then(Value::as_object),
        turn_usage.as_object_mut(),
    ) {
        if !next.contains_key("quotaDeltaLabel") {
            if let Some(q) = existing
                .get("quotaDeltaLabel")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
            {
                next.insert("quotaDeltaLabel".to_owned(), json!(q));
            }
        }
        if !next.contains_key("durationMs") {
            if let Some(ms) = existing.get("durationMs").and_then(Value::as_u64).filter(|&v| v > 0) {
                next.insert("durationMs".to_owned(), json!(ms));
            }
        }
        if !next.contains_key("firstTokenLatencyMs") && !next.contains_key("firstTokenLatencySource") {
            if let (Some(ms), Some(src)) = (
                existing.get("firstTokenLatencyMs").and_then(Value::as_u64),
                existing.get("firstTokenLatencySource").and_then(Value::as_str).filter(|s| !s.is_empty()),
            ) {
                next.insert("firstTokenLatencyMs".to_owned(), json!(ms));
                next.insert("firstTokenLatencySource".to_owned(), json!(src));
            }
        }
        if !next.contains_key("stepCount") {
            if let Some(steps) = existing.get("stepCount").and_then(Value::as_u64).filter(|&v| v > 0) {
                next.insert("stepCount".to_owned(), json!(steps));
            }
        }
        if !next.contains_key("updatedAtMs") {
            if let Some(ts) = existing.get("updatedAtMs").and_then(Value::as_i64).filter(|&v| v > 0) {
                next.insert("updatedAtMs".to_owned(), json!(ts));
            }
        }
    }
    meta["turnUsage"] = turn_usage;
}

pub(crate) fn active_model_from_snapshot(snapshot: &SessionSnapshot) -> Option<String> {
    if let Some(opt) = snapshot.config_options.iter().find(|opt| {
        opt.id.eq_ignore_ascii_case("model") || opt.category.eq_ignore_ascii_case("model")
    }) {
        if let Some(id) = opt
            .value
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            return Some(id.to_owned());
        }
    }
    for field in ["modelId", "model"] {
        if let Some(id) = snapshot.native_ext[field]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            return Some(id.to_owned());
        }
    }
    if let Some(id) = snapshot
        .context_state
        .model_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        return Some(id.to_owned());
    }
    snapshot
        .messages
        .iter()
        .rev()
        .find_map(|m| {
            m.meta["turnUsage"]["model"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
        })
}

fn choice_context_window(choice: &Value) -> Option<u64> {
    let candidates = [
        choice.get("contextWindow"),
        choice.get("maxContextTokens"),
        choice.get("context_window"),
        choice.get("limit").and_then(|l| l.get("context")),
        choice.get("native").and_then(|n| n.get("contextWindow")),
        choice.get("native").and_then(|n| n.get("maxContextTokens")),
        choice.get("native").and_then(|n| n.get("nativeMaxTokens")),
        choice.get("native").and_then(|n| n.get("context_window")),
        choice
            .get("native")
            .and_then(|n| n.get("limit"))
            .and_then(|l| l.get("context")),
        choice
            .get("native")
            .and_then(|n| n.get("modelContextWindow")),
    ];
    candidates
        .into_iter()
        .flatten()
        .find_map(|v| v.as_u64().filter(|&n| n > 0))
}

fn model_context_window_from_config(snapshot: &SessionSnapshot, model_id: &str) -> Option<u64> {
    let target = model_id.trim();
    if target.is_empty() {
        return None;
    }
    let opt = snapshot.config_options.iter().find(|opt| {
        opt.id.eq_ignore_ascii_case("model") || opt.category.eq_ignore_ascii_case("model")
    })?;
    for choice in &opt.choices {
        let id = choice
            .get("id")
            .and_then(Value::as_str)
            .or_else(|| choice.get("slug").and_then(Value::as_str))
            .or_else(|| choice.get("model").and_then(Value::as_str))
            .unwrap_or("");
        if id.eq_ignore_ascii_case(target) {
            if let Some(window) = choice_context_window(choice) {
                return Some(window);
            }
        }
    }
    None
}

/// Ensures `context.model_id`, `context.max_tokens`, `context.max_tokens_estimated`,
/// and `context.percent` reflect the active model's true context capacity.
pub(crate) fn enrich_context_state(
    context: &mut ContextWindowState,
    snapshot: &SessionSnapshot,
    pricing: Option<&PricingService>,
) {
    // An explicitly labeled provider context receipt belongs to its native
    // model; a later UI selection must not overwrite that measured capacity.
    if context.model_id.as_deref().is_none_or(|s| s.trim().is_empty()) {
        context.model_id = active_model_from_snapshot(snapshot);
    }
    let needs_resolution = context.max_tokens == 0;
    if needs_resolution {
        if let Some(model) = context.model_id.as_deref() {
            if let Some(from_config) = model_context_window_from_config(snapshot, model) {
                context.max_tokens = from_config;
                context.max_tokens_estimated = false;
            } else if let Some(from_pricing) =
                pricing.and_then(|svc| svc.resolve_context_window(model, Some(snapshot.key.provider.as_str())))
            {
                context.max_tokens = from_pricing;
                context.max_tokens_estimated = true;
            }
        }
    }

    if context.max_tokens > 0 && context.used_tokens > 0 {
        let pct = ((context.used_tokens as f64 / context.max_tokens as f64) * 100.0).clamp(0.0, 100.0) as f32;
        context.percent = Some(pct);
    } else if context.max_tokens == 0 && context.used_tokens == 0 {
        // Keep provider-reported percent if any; otherwise leave None.
    }
}

/// Older DSH display snapshots stored an official CNY price-table estimate in
/// the generic cost field without a provenance flag. Recover only receipts
/// with that exact marker; do not assume an historical exchange rate.
// Older DSH builds wrote the peak/off-peak estimate before checking
// whether the token buckets reconciled. Never present that partial charge as
// a complete accounting receipt. The wire only omits zero cache/reasoning
// buckets; current DSH rows additionally carry a strict native-field marker.
fn dsh_partition_is_complete(tu:&Value)->bool{
    if tu["dshPartitionComplete"]==false{return false;}
    let Some(total)=tu["totalTokens"].as_u64()else{return false;};
    let Some(input)=tu["inputTokens"].as_u64()else{return false;};
    let Some(output)=tu["outputTokens"].as_u64()else{return false;};
    input.checked_add(output)
        .and_then(|n|n.checked_add(tu["cachedTokens"].as_u64().unwrap_or(0)))
        .and_then(|n|n.checked_add(tu["cacheCreationInputTokens"].as_u64().or_else(||tu["cacheCreationTokens"].as_u64()).unwrap_or(0)))
        .and_then(|n|n.checked_add(tu["reasoningTokens"].as_u64().unwrap_or(0)))==Some(total)
}

fn dsh_invalid_priced_receipt(tu:&Value)->bool{
    let evidence=tu["totalTokens"].as_u64().is_some_and(|n|n>0)||
        ["costUsd","equivalentCostUsd","equivalentCostCny"].into_iter().any(|field|tu[field].as_f64().is_some());
    evidence&&!dsh_partition_is_complete(tu)
}

pub(crate) fn normalize_legacy_dsh_prices(snapshot:&mut SessionSnapshot) {
    if snapshot.key.provider != ProviderId::Dsh { return; }
    let mut invalid_metered=false;
    for msg in &mut snapshot.messages {
        let Some(tu)=msg.meta.get_mut("turnUsage") else {continue;};
        if dsh_invalid_priced_receipt(tu){
            invalid_metered=true;
            if let Some(fields)=tu.as_object_mut(){for field in ["costUsd","equivalentCostUsd","equivalentCostCny","costCurrency","costDetail","costEstimated"]{fields.remove(field);}}
            continue;
        }
        if tu["costCurrency"]=="CNY" && matches!(tu["costDetail"].as_str(),Some("DeepSeek 标准时段"|"DeepSeek 优惠时段")) {
            if let Some(cny)=tu["costUsd"].as_f64().filter(|v|v.is_finite()&&*v>=0.0) {
                tu["costEstimated"]=json!(true);
                tu["equivalentCostCny"]=json!(cny);
            }
        }
    }
    if invalid_metered{
        snapshot.usage.cost_usd=None;
        snapshot.usage.cost_currency=None;
        snapshot.usage.cost_estimated=false;
        snapshot.usage.equivalent_cost_usd=None;
        snapshot.usage.equivalent_cost_cny=None;
    }else if snapshot.usage.cost_usd.is_some(){snapshot.usage.cost_estimated=true;}
}

/// Fills missing cumulative cost / duration / requests on `UsageSummary` from per-turn
/// `meta["turnUsage"]` entries or `PricingService` equivalent API rates.
// AGY history can present several native model calls in one message row.
// A row's outer turnUsage is a presentation total, never an additional receipt.
fn usage_leaves<'a>(provider:ProviderId, msg:&'a crate::session_runtime::types::SessionMessage)
    -> impl Iterator<Item=&'a Value> {
    let parent=&msg.meta["turnUsage"];
    let leaves=if provider==ProviderId::Agy {
        parent["agyNativeGenerations"].as_array().filter(|rows|!rows.is_empty())
    }else{None};
    std::iter::once(parent).take(usize::from(leaves.is_none()))
        .chain(leaves.into_iter().flatten())
}

pub(crate) fn enrich_usage_summary(
    usage: &mut UsageSummary,
    snapshot: &SessionSnapshot,
    pricing: Option<&PricingService>,
) {
    // An old native-less cumulative AGY summary is not a baseline to which
    // a partially observed new generation ledger can be added. Preserve it
    // unchanged until a complete native snapshot/identical ledger replaces it.
    let has_native_agy = snapshot.key.provider==ProviderId::Agy && snapshot.messages.iter().any(|m|
        m.meta["turnUsage"]["agyNativeGenerations"].as_array().is_some_and(|rows|!rows.is_empty()));
    // Native response identities are authoritative even when history recovery
    // retained the same generation in a second presentation row. Deduplicate
    // once for this existing aggregation, without another durable cache.
    let mut native_receipts=std::collections::HashSet::<*const Value>::new();
    let mut native_total=0u64;
    if has_native_agy {
        let mut steps=std::collections::HashSet::new();
        let mut responses=std::collections::HashSet::new();
        for receipt in snapshot.messages.iter().flat_map(|m|
            m.meta["turnUsage"]["agyNativeGenerations"].as_array().into_iter().flatten()) {
            let Some(step)=receipt["stepIndex"].as_u64() else{continue;};
            let response=receipt["responseId"].as_str().filter(|id|!id.is_empty());
            if steps.contains(&step)||response.is_some_and(|id|responses.contains(id)){continue;}
            steps.insert(step); if let Some(id)=response{responses.insert(id);}
            native_receipts.insert(receipt as *const Value);
            native_total=native_total.saturating_add(receipt["totalTokens"].as_u64().unwrap_or(0));
        }
    }
    let unique_receipt=|r:&Value|!has_native_agy||native_receipts.contains(&(r as *const Value));
    if has_native_agy && usage.total_tokens>0 && usage.total_tokens!=native_total { return; }
    let native_only=|m:&crate::session_runtime::types::SessionMessage| !has_native_agy ||
        m.meta["turnUsage"]["agyNativeGenerations"].as_array().is_some_and(|rows|!rows.is_empty());
    let mut sum_duration_ms: u64 = 0;
    let mut sum_requests: u32 = 0;
    let mut sum_cost_usd: f64 = 0.0;
    let mut any_cost = false;
    let mut any_estimated_cost = false;
    let mut any_reported_cost = false;
    let mut cost_rows = 0usize;
    let mut currency: Option<String> = None;
    let mut mixed_currency = false;
    let (mut equivalent_usd, mut equivalent_cny) = (0.0, 0.0);
    let (mut all_usd, mut all_cny, mut metered_rows) = (true, true, 0usize);
    let mut invalid_dsh_metered=false;

    for msg in &snapshot.messages {
        if !msg.role.eq_ignore_ascii_case("assistant") {
            continue;
        }
        let tu = &msg.meta["turnUsage"];
        if let Some(ms) = tu["durationMs"]
            .as_u64().filter(|value| *value > 0)
            .or_else(|| msg.meta["responseDurationMs"].as_u64())
        {
            sum_duration_ms = sum_duration_ms.saturating_add(ms);
        }
        if !native_only(msg) { continue; }
        for tu in usage_leaves(snapshot.key.provider,msg).filter(|r|r.is_object()&&unique_receipt(r)) {
            let invalid_dsh=snapshot.key.provider==ProviderId::Dsh&&dsh_invalid_priced_receipt(tu);
            if invalid_dsh{invalid_dsh_metered=true;}
            if tu["totalTokens"].as_u64().is_some_and(|n| n > 0) {
                metered_rows += 1;
                // Restored per-message native counters can be priced here
                // without pricing all historical traffic at the selected model.
                let recovered = pricing.and_then(|svc| {
                    let input = tu["inputTokens"].as_u64()?;
                    let output = tu["outputTokens"].as_u64()?;
                    let reasoning = tu["reasoningTokens"].as_u64().unwrap_or(0);
                    let cached = tu["cachedTokens"].as_u64().unwrap_or(0);
                    let write = tu["cacheCreationInputTokens"].as_u64().or_else(||tu["cacheCreationTokens"].as_u64()).unwrap_or(0);
                    let sum = input.saturating_add(output).saturating_add(reasoning).saturating_add(cached).saturating_add(write);
                    if sum != tu["totalTokens"].as_u64()? { return None; }
                    if matches!(snapshot.key.provider,ProviderId::Dsh|ProviderId::Acp) { return None; } // use only proved native receipt-specific partition prices
                    svc.estimate_cost_usd(snapshot.key.provider.as_str(),tu["model"].as_str(),input,output,reasoning,cached,write)
                });
                let usd = if invalid_dsh{None}else{tu["equivalentCostUsd"].as_f64().or(recovered)};
                let cny = (!invalid_dsh).then(||tu["equivalentCostCny"].as_f64()).flatten().or_else(|| {
                    if snapshot.key.provider==ProviderId::Dsh{return None;}
                    usd.zip(pricing.and_then(|svc|svc.usd_to_cny())).map(|(usd,fx)|usd*fx)
                });
                if let Some(usd)=usd { equivalent_usd += usd; } else { all_usd = false; }
                if let Some(cny)=cny { equivalent_cny += cny; } else { all_cny = false; }
            }
            sum_requests = sum_requests.saturating_add(tu["requestCount"].as_u64().unwrap_or(0) as u32);
            if let Some(c) = tu["costUsd"].as_f64().filter(|v| !invalid_dsh && v.is_finite() && *v >= 0.0) {
                sum_cost_usd += c;
                any_cost = true;
                if tu["totalTokens"].as_u64().is_some_and(|n|n>0) {cost_rows+=1;}
                if tu["costEstimated"].as_bool().unwrap_or(false) || snapshot.key.provider==ProviderId::Dsh {
                    any_estimated_cost = true;
                } else { any_reported_cost = true; }
                let cur = tu["costCurrency"].as_str().unwrap_or("USD");
                if currency.as_deref().is_some_and(|previous|previous != cur) {
                    mixed_currency = true;
                } else { currency = Some(cur.to_owned()); }
                // Old DSH projections marked price-table estimates as exact.
                if snapshot.key.provider == ProviderId::Dsh { any_estimated_cost = true; }
            }
        }
    }

    // A history containing unpriced or missing rows is not a complete estimate.
    let metered_total: u64 = snapshot.messages.iter().filter(|m| m.role.eq_ignore_ascii_case("assistant") && native_only(m))
        .flat_map(|m|usage_leaves(snapshot.key.provider,m))
        .filter(|r|unique_receipt(r))
        .map(|r| r["totalTokens"].as_u64().unwrap_or(0))
        .fold(0u64,u64::saturating_add);
    if metered_rows > 0 && metered_total == usage.total_tokens {
        if usage.equivalent_cost_usd.is_none() {usage.equivalent_cost_usd = all_usd.then_some(equivalent_usd);}
        if usage.equivalent_cost_cny.is_none() {usage.equivalent_cost_cny = all_cny.then_some(equivalent_cny);}
    }
    if usage.total_duration_ms == 0 && sum_duration_ms > 0 {
        usage.total_duration_ms = sum_duration_ms;
    }
    if usage.total_requests == 0 && sum_requests > 0 {
        usage.total_requests = sum_requests;
    }
    if usage.cost_usd.is_none() {
        if any_cost && !mixed_currency && !(any_estimated_cost&&any_reported_cost)
            && metered_total==usage.total_tokens && cost_rows==metered_rows && metered_rows>0 && sum_cost_usd>=0.0 {
            usage.cost_usd = Some(sum_cost_usd);
            usage.cost_currency = currency.or_else(|| Some("USD".to_owned()));
            usage.cost_estimated = any_estimated_cost;
        } else if let Some(est) = usage.equivalent_cost_usd {
            usage.cost_usd = Some(est);
            usage.cost_currency = Some("USD".to_owned());
            usage.cost_estimated = true;
        }
    }
    if invalid_dsh_metered{
        usage.cost_usd=None;usage.cost_currency=None;usage.cost_estimated=false;
        usage.equivalent_cost_usd=None;usage.equivalent_cost_cny=None;
    }else if matches!(snapshot.key.provider, ProviderId::Dsh) && usage.cost_usd.is_some() {
        usage.cost_estimated = true;
    }
    if usage.cost_usd.is_none() {
        if let Some(ext_cost) = snapshot.native_ext.get("cost").and_then(Value::as_object) {
            // A generic amount is not an explicitly denominated costUsd receipt.
            let amount = ext_cost.get("amount").and_then(Value::as_f64)
                .filter(|v| v.is_finite() && *v >= 0.0);
            let currency = ext_cost.get("currency").and_then(Value::as_str)
                .map(str::trim).filter(|s| !s.is_empty());
            if let (Some(amount), Some(cur)) = (amount, currency) {
                usage.cost_usd = Some(amount);
                usage.cost_currency = Some(if cur.eq_ignore_ascii_case("RMB") {
                    "CNY".to_owned()
                } else {
                    cur.to_ascii_uppercase()
                });
                usage.cost_estimated = false;
            }
        }
    }
    let (mut sum_in, mut sum_out, mut sum_reason, mut sum_cache_read, mut sum_cache_write, mut sum_total) =
        (0u64, 0u64, 0u64, 0u64, 0u64, 0u64);
    let mut model_order: Vec<String> = Vec::new();
    #[derive(Default)]
    struct ModelAccum {
        requests: u32,
        input: u64,
        output: u64,
        reasoning: u64,
        cache_read: u64,
        cache_write: u64,
        cost_sum: f64,
        cost_rows: usize,
        total_rows: usize,
        currency: Option<String>,
        estimated: Option<bool>,
        cost_consistent: bool,
    }
    let mut by_model: std::collections::HashMap<String, ModelAccum> = std::collections::HashMap::new();
    for msg in &snapshot.messages {
        if !msg.role.eq_ignore_ascii_case("assistant") {
            continue;
        }
        if !native_only(msg) {continue;}
        for receipt in usage_leaves(snapshot.key.provider,msg).filter(|r|unique_receipt(r)) {
        let Some(tu) = receipt.as_object() else { continue; };
        let input = tu.get("inputTokens").and_then(Value::as_u64).unwrap_or(0);
        let output = tu.get("outputTokens").and_then(Value::as_u64).unwrap_or(0);
        let reasoning = tu.get("reasoningTokens").and_then(Value::as_u64).unwrap_or(0);
        let cached = tu.get("cachedTokens").and_then(Value::as_u64).unwrap_or(0);
        let cache_write = tu
            .get("cacheCreationTokens")
            .and_then(Value::as_u64)
            .or_else(|| tu.get("cacheCreationInputTokens").and_then(Value::as_u64))
            .unwrap_or(0);
        let total = tu
            .get("totalTokens")
            .and_then(Value::as_u64)
            .unwrap_or_else(|| {
                input
                    .saturating_add(output)
                    .saturating_add(reasoning)
                    .saturating_add(cached)
                    .saturating_add(cache_write)
            });
        sum_in = sum_in.saturating_add(input);
        sum_out = sum_out.saturating_add(output);
        sum_reason = sum_reason.saturating_add(reasoning);
        sum_cache_read = sum_cache_read.saturating_add(cached);
        sum_cache_write = sum_cache_write.saturating_add(cache_write);
        sum_total = sum_total.saturating_add(total);

        let model = tu
            .get("model")
            .and_then(Value::as_str)
            .or_else(|| msg.meta.get("model").and_then(Value::as_str))
            .map(str::trim)
            .filter(|s| !s.is_empty());
        if let Some(mid) = model {
            if !by_model.contains_key(mid) {
                model_order.push(mid.to_owned());
            }
            let acc = by_model.entry(mid.to_owned()).or_insert_with(|| ModelAccum {
                cost_consistent: true,
                ..Default::default()
            });
            acc.total_rows += 1;
            acc.requests = acc
                .requests
                .saturating_add(tu.get("requestCount").and_then(Value::as_u64).unwrap_or(0) as u32);
            acc.input = acc.input.saturating_add(input);
            acc.output = acc.output.saturating_add(output);
            acc.reasoning = acc.reasoning.saturating_add(reasoning);
            acc.cache_read = acc.cache_read.saturating_add(cached);
            acc.cache_write = acc.cache_write.saturating_add(cache_write);
            let invalid_dsh = snapshot.key.provider == ProviderId::Dsh && dsh_invalid_priced_receipt(&msg.meta["turnUsage"]);
            if let Some(c) = tu
                .get("costUsd")
                .and_then(Value::as_f64)
                .filter(|v| !invalid_dsh && v.is_finite() && *v >= 0.0)
            {
                let cur_raw = tu
                    .get("costCurrency")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .unwrap_or("USD");
                let cur = if cur_raw.eq_ignore_ascii_case("RMB") {
                    "CNY".to_owned()
                } else {
                    cur_raw.to_ascii_uppercase()
                };
                let est = tu.get("costEstimated").and_then(Value::as_bool).unwrap_or(false)
                    || snapshot.key.provider == ProviderId::Dsh;
                match (&acc.currency, acc.estimated) {
                    (None, None) => {
                        acc.currency = Some(cur);
                        acc.estimated = Some(est);
                    }
                    (Some(prev_cur), Some(prev_est)) if prev_cur == &cur && prev_est == est => {}
                    _ => {
                        acc.cost_consistent = false;
                    }
                }
                acc.cost_sum += c;
                acc.cost_rows += 1;
            } else {
                acc.cost_consistent = false;
            }
        }
    }
    }
    if usage.input_tokens == 0 && sum_in > 0 {
        usage.input_tokens = sum_in;
    }
    if usage.output_tokens == 0 && sum_out > 0 {
        usage.output_tokens = sum_out;
    }
    if usage.reasoning_tokens == 0 && sum_reason > 0 {
        usage.reasoning_tokens = sum_reason;
    }
    if usage.cached_input_tokens == 0 && sum_cache_read > 0 {
        usage.cached_input_tokens = sum_cache_read;
    }
    if usage.cache_write_input_tokens == 0 && sum_cache_write > 0 {
        usage.cache_write_input_tokens = sum_cache_write;
    }
    if usage.total_tokens == 0 && sum_total > 0 {
        usage.total_tokens = sum_total;
    }
    if !model_order.is_empty() {
        usage.model_records = model_order
            .into_iter()
            .filter_map(|mid| {
                let acc = by_model.remove(&mid)?;
                let complete_cost = acc.cost_consistent && acc.cost_rows == acc.total_rows && acc.cost_rows > 0;
                Some(ModelUsageRecord {
                    model_id: mid,
                    request_count: acc.requests,
                    input_tokens: acc.input,
                    output_tokens: acc.output,
                    reasoning_tokens: acc.reasoning,
                    cache_read_tokens: acc.cache_read,
                    cache_write_tokens: acc.cache_write,
                    cost_usd: complete_cost.then_some(acc.cost_sum),
                    cost_currency: if complete_cost { acc.currency } else { None },
                    cost_estimated: complete_cost && acc.estimated.unwrap_or(false),
                })
            })
            .collect();
    }
    if usage.quota_delta_label.is_none() {
        if let Some(prev) = snapshot
            .usage
            .quota_delta_label
            .as_deref()
            .filter(|s| !s.is_empty())
        {
            usage.quota_delta_label = Some(prev.to_owned());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::pricing_catalog::parse_models_dev_json;
    use crate::session_runtime::types::{ConfigOption, SessionKey};

    #[test]
    fn native_context_model_and_capacity_are_not_replaced_by_stale_selection() {
        let key = SessionKey::validated("default",ProviderId::Claude,"native-context").unwrap();
        let mut session=SessionSnapshot::empty(key);
        session.native_ext=json!({"modelId":"old-model"});
        let mut ctx=ContextWindowState{model_id:Some("new-model".into()),max_tokens:400_000,used_tokens:100_000,..Default::default()};
        enrich_context_state(&mut ctx,&session,None);
        assert_eq!(ctx.model_id.as_deref(),Some("new-model"));
        assert_eq!(ctx.max_tokens,400_000);
        assert_eq!(ctx.percent,Some(25.0));
    }

    #[test]
    fn enriches_context_window_from_config_and_pricing_catalog() {
        let models_json = r#"{
            "openai": {
                "models": {
                    "gpt-5.4": {
                        "cost": { "input": 2.5, "output": 15.0, "cache_read": 0.25 },
                        "limit": { "context": 272000 }
                    }
                }
            }
        }"#;
        let snap_pricing = parse_models_dev_json(models_json, 100);
        assert_eq!(snap_pricing.resolve_context_window("gpt-5.4", Some("codex")), Some(272000));

        let key = SessionKey::validated("default", ProviderId::Codex, "t1").unwrap();
        let mut session = SessionSnapshot::empty(key);
        session.config_options.push(ConfigOption {
            id: "model".to_owned(),
            category: "model".to_owned(),
            label: "Model".to_owned(),
            description: None,
            control_type: None,
            value: json!("gpt-5.4"),
            choices: vec![json!({"id": "gpt-5.4", "native": {"contextWindow": 400000}})],
        });
        let mut ctx = ContextWindowState {
            used_tokens: 40_000,
            max_tokens: 0,
            percent: None,
            model_id: None,
            max_tokens_estimated: false,
        };
        enrich_context_state(&mut ctx, &session, None);
        assert_eq!(ctx.model_id.as_deref(), Some("gpt-5.4"));
        assert_eq!(ctx.max_tokens, 400_000);
        assert!(!ctx.max_tokens_estimated);
        assert!((ctx.percent.unwrap() - 10.0).abs() < 0.1);
    }

    #[test]
    fn unknown_currency_generic_amount_is_not_a_dollar_receipt() {
        let key = SessionKey::validated("default", ProviderId::Claude, "unknown-currency").unwrap();
        let mut snap = SessionSnapshot::empty(key);
        snap.native_ext = json!({"cost":{"amount":0.42}});
        let mut usage = UsageSummary { total_tokens: 100, ..Default::default() };
        enrich_usage_summary(&mut usage, &snap, None);
        assert!(usage.cost_usd.is_none());
        assert!(usage.cost_currency.is_none());
    }

    #[test]
    fn enrich_usage_summary_populates_model_records_and_absorbs_native_ext_cost() {
        use crate::session_runtime::types::SessionMessage;
        let key = SessionKey::validated("default", ProviderId::Claude, "usage-1").unwrap();
        let mut snap = SessionSnapshot::empty(key);
        snap.native_ext = json!({ "cost": { "amount": 0.42, "currency": "rmb" } });
        snap.messages.push(SessionMessage {
            id: "m1".to_owned(),
            role: "assistant".to_owned(),
            text: "hi".to_owned(),
            thought: None,
            tool_calls: Vec::new(),
            blocks: Vec::new(),
            content_rev: 1,
            turn_id: Some("t1".to_owned()),
            streaming: false,
            meta: json!({
                "turnUsage": {
                    "model": "claude-sonnet-4-6",
                    "inputTokens": 1000,
                    "outputTokens": 250,
                    "cachedTokens": 400,
                    "totalTokens": 1650,
                    "requestCount": 1,
                    "costUsd": 0.10,
                    "costCurrency": "USD",
                    "costEstimated": false
                }
            }),
            updated_at_ms: 100,
        });
        snap.messages.push(SessionMessage {
            id: "m2".to_owned(),
            role: "assistant".to_owned(),
            text: "done".to_owned(),
            thought: None,
            tool_calls: Vec::new(),
            blocks: Vec::new(),
            content_rev: 1,
            turn_id: Some("t2".to_owned()),
            streaming: false,
            meta: json!({
                "turnUsage": {
                    "model": "claude-sonnet-4-6",
                    "inputTokens": 500,
                    "outputTokens": 150,
                    "totalTokens": 650,
                    "requestCount": 2,
                    "costUsd": 0.05,
                    "costCurrency": "USD",
                    "costEstimated": false
                }
            }),
            updated_at_ms: 200,
        });
        let mut usage = UsageSummary::default();
        enrich_usage_summary(&mut usage, &snap, None);
        assert_eq!(usage.input_tokens, 1500);
        assert_eq!(usage.output_tokens, 400);
        assert_eq!(usage.cached_input_tokens, 400);
        assert_eq!(usage.total_tokens, 2300);
        assert_eq!(usage.total_requests, 3);
        assert_eq!(usage.cost_usd, Some(0.42));
        assert_eq!(usage.cost_currency.as_deref(), Some("CNY"));
        assert_eq!(usage.model_records.len(), 1);
        let rec = &usage.model_records[0];
        assert_eq!(rec.model_id, "claude-sonnet-4-6");
        assert_eq!(rec.request_count, 3);
        assert_eq!(rec.input_tokens, 1500);
        assert_eq!(rec.output_tokens, 400);
        assert_eq!(rec.cache_read_tokens, 400);
        assert!((rec.cost_usd.unwrap() - 0.15).abs() < 1e-9);
        assert_eq!(rec.cost_currency.as_deref(), Some("USD"));
        assert!(!rec.cost_estimated);
    }
}
