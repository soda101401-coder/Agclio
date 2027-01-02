//! Parsers and identifier normalization shared across the model pricing and FX feed sources.
use super::{ModelPricingSnapshot, ModelTokenRates, SOURCE_LITELLM, SOURCE_MODELS_DEV};
use serde_json::Value;
use std::collections::{BTreeMap, HashMap};

const CANONICAL_PROVIDERS: &[&str] = &[
    "openai",
    "anthropic",
    "google",
    "deepseek",
    "xai",
    "mistral",
    "alibaba",
    "moonshotai",
    "zhipuai",
    "minimax",
    "cohere",
    "perplexity",
    "meta",
];

pub fn parse_models_dev_json(raw_json: &str, updated_at_ms: i64) -> ModelPricingSnapshot {
    let Ok(Value::Object(root)) = serde_json::from_str::<Value>(raw_json) else {
        return ModelPricingSnapshot::default();
    };
    let mut scoped = BTreeMap::new();
    let mut bare = BTreeMap::new();
    let mut bare_priority: HashMap<String, u8> = HashMap::new();

    for (raw_provider_id, provider_elem) in root {
        let Some(models_obj) = provider_elem.get("models").and_then(Value::as_object) else {
            continue;
        };
        let provider = canonical_provider(&raw_provider_id)
            .unwrap_or_else(|| raw_provider_id.trim().to_ascii_lowercase());
        let priority: u8 = if CANONICAL_PROVIDERS.contains(&provider.as_str()) {
            2
        } else {
            1
        };

        for (raw_model_key, model_elem) in models_obj {
            let Some(cost_obj) = model_elem.get("cost").and_then(Value::as_object) else {
                continue;
            };
            let context_window = model_elem
                .get("limit")
                .and_then(|l| l.get("context"))
                .and_then(Value::as_u64)
                .filter(|&v| v > 0);
            let Some(rates) = extract_models_dev_rates(cost_obj, context_window) else {
                continue;
            };
            let (_, body_from_key) = split_provider_prefix(raw_model_key);
            let norm_key = normalize_model_token(body_from_key);
            if norm_key.is_empty() {
                continue;
            }
            insert_models_dev_rate(
                &mut scoped,
                &mut bare,
                &mut bare_priority,
                &provider,
                &norm_key,
                &rates,
                priority,
            );

            if let Some(id_field) = model_elem
                .get("id")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                let (_, body_from_id) = split_provider_prefix(id_field);
                let norm_id = normalize_model_token(body_from_id);
                if !norm_id.is_empty() && norm_id != norm_key {
                    insert_models_dev_rate(
                        &mut scoped,
                        &mut bare,
                        &mut bare_priority,
                        &provider,
                        &norm_id,
                        &rates,
                        priority,
                    );
                }
            }
        }
    }

    ModelPricingSnapshot {
        scoped_rates: scoped,
        bare_rates: bare,
        updated_at_ms,
        source: SOURCE_MODELS_DEV.to_owned(),
        etag: None,
    }
}

fn insert_models_dev_rate(
    scoped: &mut BTreeMap<String, ModelTokenRates>,
    bare: &mut BTreeMap<String, ModelTokenRates>,
    bare_priority: &mut HashMap<String, u8>,
    provider: &str,
    model: &str,
    rates: &ModelTokenRates,
    priority: u8,
) {
    scoped
        .entry(format!("{provider}/{model}"))
        .or_insert_with(|| rates.clone());
    if priority >= bare_priority.get(model).copied().unwrap_or(0) {
        bare.insert(model.to_owned(), rates.clone());
        bare_priority.insert(model.to_owned(), priority);
    }
}

pub fn parse_litellm_json(raw_json: &str, updated_at_ms: i64) -> ModelPricingSnapshot {
    let Ok(Value::Object(root)) = serde_json::from_str::<Value>(raw_json) else {
        return ModelPricingSnapshot::default();
    };
    let mut scoped = BTreeMap::new();
    let mut bare = BTreeMap::new();
    let mut bare_priority: HashMap<String, u8> = HashMap::new();

    for (raw_key, entry_elem) in root {
        if raw_key == "sample_spec" {
            continue;
        }
        let Some(entry_obj) = entry_elem.as_object() else {
            continue;
        };
        if let Some(mode) = entry_obj.get("mode").and_then(Value::as_str) {
            let m = mode.to_ascii_lowercase();
            if m != "chat" && m != "responses" && m != "completion" {
                continue;
            }
        }
        let Some(rates) = extract_litellm_rates(entry_obj) else {
            continue;
        };
        let (prefix_provider, body) = split_provider_prefix(&raw_key);
        let litellm_provider = entry_obj
            .get("litellm_provider")
            .and_then(Value::as_str)
            .and_then(canonical_provider);
        let provider = prefix_provider.clone().or(litellm_provider);
        let norm = normalize_model_token(body);
        if norm.is_empty() {
            continue;
        }
        let priority: u8 = if prefix_provider.is_none() {
            3
        } else if provider
            .as_deref()
            .is_some_and(|p| CANONICAL_PROVIDERS.contains(&p))
        {
            2
        } else {
            1
        };
        if let Some(ref p) = provider {
            scoped
                .entry(format!("{p}/{norm}"))
                .or_insert_with(|| rates.clone());
        }
        if priority >= bare_priority.get(&norm).copied().unwrap_or(0) {
            bare.insert(norm.clone(), rates);
            bare_priority.insert(norm, priority);
        }
    }

    ModelPricingSnapshot {
        scoped_rates: scoped,
        bare_rates: bare,
        updated_at_ms,
        source: SOURCE_LITELLM.to_owned(),
        etag: None,
    }
}

pub fn parse_frankfurter_usd_to_cny(raw_json: &str) -> Option<(f64, String)> {
    let root: Value = serde_json::from_str(raw_json).ok()?;
    let cny = opt_non_negative_f64(root.get("rates")?.as_object()?, "CNY")
        .filter(|v| (1.0..=20.0).contains(v))?;
    let date = root
        .get("date")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_owned();
    Some((cny, date))
}

pub fn parse_open_er_api_usd_to_cny(raw_json: &str) -> Option<(f64, String)> {
    let root: Value = serde_json::from_str(raw_json).ok()?;
    if let Some(result) = root.get("result").and_then(Value::as_str) {
        if !result.eq_ignore_ascii_case("success") {
            return None;
        }
    }
    let cny = opt_non_negative_f64(root.get("rates")?.as_object()?, "CNY")
        .filter(|v| (1.0..=20.0).contains(v))?;
    let date = root
        .get("time_last_update_utc")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_owned();
    Some((cny, date))
}

fn extract_models_dev_rates(
    cost_obj: &serde_json::Map<String, Value>,
    context_window: Option<u64>,
) -> Option<ModelTokenRates> {
    let input = opt_non_negative_f64(cost_obj, "input");
    let output = opt_non_negative_f64(cost_obj, "output");
    if input.is_none() && output.is_none() {
        return None;
    }
    let safe_in = input.unwrap_or(0.0);
    let safe_out = output.unwrap_or(0.0);
    if safe_in <= 0.0 && safe_out <= 0.0 {
        return None;
    }
    Some(ModelTokenRates {
        input_per_million: safe_in,
        output_per_million: safe_out,
        cache_read_per_million: opt_non_negative_f64(cost_obj, "cache_read"),
        cache_write_per_million: opt_non_negative_f64(cost_obj, "cache_write"),
        reasoning_per_million: opt_non_negative_f64(cost_obj, "reasoning"),
        context_window,
    })
}

fn extract_litellm_rates(entry_obj: &serde_json::Map<String, Value>) -> Option<ModelTokenRates> {
    let input_tok = opt_non_negative_f64(entry_obj, "input_cost_per_token");
    let output_tok = opt_non_negative_f64(entry_obj, "output_cost_per_token");
    if input_tok.is_none() && output_tok.is_none() {
        return None;
    }
    let safe_in = input_tok.unwrap_or(0.0) * 1_000_000.0;
    let safe_out = output_tok.unwrap_or(0.0) * 1_000_000.0;
    if safe_in <= 0.0 && safe_out <= 0.0 {
        return None;
    }
    let context_window = entry_obj
        .get("max_input_tokens")
        .and_then(Value::as_u64)
        .filter(|&v| v > 0)
        .or_else(|| {
            entry_obj
                .get("max_tokens")
                .and_then(Value::as_u64)
                .filter(|&v| v > 0)
        });
    Some(ModelTokenRates {
        input_per_million: safe_in,
        output_per_million: safe_out,
        cache_read_per_million: opt_non_negative_f64(entry_obj, "cache_read_input_token_cost")
            .map(|v| v * 1_000_000.0),
        cache_write_per_million: opt_non_negative_f64(entry_obj, "cache_creation_input_token_cost")
            .map(|v| v * 1_000_000.0),
        reasoning_per_million: opt_non_negative_f64(entry_obj, "output_cost_per_reasoning_token")
            .map(|v| v * 1_000_000.0),
        context_window,
    })
}

fn opt_non_negative_f64(obj: &serde_json::Map<String, Value>, key: &str) -> Option<f64> {
    let v = obj.get(key)?.as_f64()?;
    (v.is_finite() && v >= 0.0).then_some(v)
}

pub(super) fn canonical_provider(raw: &str) -> Option<String> {
    let lower = raw.trim().to_ascii_lowercase();
    if lower.is_empty() {
        return None;
    }
    let mapped = match lower.as_str() {
        "openai" | "codex" => "openai",
        "anthropic" | "claude" => "anthropic",
        "google" | "gemini" | "agy" | "antigravity" | "google-ai-studio" | "vertex_ai" | "vertex-ai" => "google",
        "deepseek" | "dsh" => "deepseek",
        "xai" | "x-ai" => "xai",
        "mistral" | "mistralai" => "mistral",
        "alibaba" | "dashscope" | "qwen" => "alibaba",
        "moonshot" | "moonshotai" | "kimi" => "moonshotai",
        "zhipu" | "zhipuai" | "glm" => "zhipuai",
        "minimax" => "minimax",
        "cohere" => "cohere",
        "perplexity" => "perplexity",
        "meta" | "meta-llama" => "meta",
        other => other,
    };
    Some(mapped.to_owned())
}

pub(super) fn split_provider_prefix(raw: &str) -> (Option<String>, &str) {
    let trimmed = raw.trim();
    if let Some((head, tail)) = trimmed.split_once('/') {
        if !head.is_empty() && !tail.is_empty() {
            return (canonical_provider(head), tail);
        }
    }
    if let Some((head, tail)) = trimmed.split_once(':') {
        if !head.is_empty() && !tail.is_empty() {
            return (canonical_provider(head), tail);
        }
    }
    (None, trimmed)
}

pub(super) fn normalize_model_token(raw: &str) -> String {
    raw.trim().to_ascii_lowercase()
}
