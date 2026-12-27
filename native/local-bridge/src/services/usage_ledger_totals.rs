use super::*;

pub(super) fn apply_add(summary: &mut UsageSummary, req: &RecordUsageRequest) {
    summary.total_input_tokens = summary
        .total_input_tokens
        .saturating_add(req.input_tokens);
    summary.total_output_tokens = summary
        .total_output_tokens
        .saturating_add(req.output_tokens);
    summary.total_reasoning_tokens = summary
        .total_reasoning_tokens
        .saturating_add(req.reasoning_tokens);
    summary.total_cache_read_tokens = summary
        .total_cache_read_tokens
        .saturating_add(req.cache_read_tokens);
    summary.total_cache_write_tokens = summary
        .total_cache_write_tokens
        .saturating_add(req.cache_write_tokens);
    summary.total_requests = summary.total_requests.saturating_add(req.requests);
    summary.total_duration_ms = summary.total_duration_ms.saturating_add(req.duration_ms);
    if let Some(cost) = req.cost_usd {
        summary.total_cost_usd = Some(summary.total_cost_usd.unwrap_or(0.0) + cost);
    }
    if let Some(ts) = req.updated_at_ms {
        summary.updated_at_ms = summary.updated_at_ms.max(ts);
    }

    let model_id = req
        .model_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("unknown");
    let model_cost = req.model_cost_usd.or(req.cost_usd);

    if let Some(existing) = summary
        .model_records
        .iter_mut()
        .find(|r| r.model_id == model_id)
    {
        existing.request_count = existing.request_count.saturating_add(req.requests);
        existing.input_tokens = existing.input_tokens.saturating_add(req.input_tokens);
        existing.output_tokens = existing.output_tokens.saturating_add(req.output_tokens);
        existing.reasoning_tokens = existing
            .reasoning_tokens
            .saturating_add(req.reasoning_tokens);
        existing.cache_read_tokens = existing
            .cache_read_tokens
            .saturating_add(req.cache_read_tokens);
        existing.cache_write_tokens = existing
            .cache_write_tokens
            .saturating_add(req.cache_write_tokens);
        if existing.cost_usd.is_some() || req.cost_usd.is_some() {
            existing.cost_usd = Some(existing.cost_usd.unwrap_or(0.0) + model_cost.unwrap_or(0.0));
        }
    } else {
        summary.model_records.push(ModelUsageRecord {
            model_id: model_id.to_owned(),
            request_count: req.requests,
            input_tokens: req.input_tokens,
            output_tokens: req.output_tokens,
            reasoning_tokens: req.reasoning_tokens,
            cache_read_tokens: req.cache_read_tokens,
            cache_write_tokens: req.cache_write_tokens,
            cost_usd: if req.cost_usd.is_some() {
                Some(model_cost.unwrap_or(0.0))
            } else {
                None
            },
        });
    }
}

pub(super) fn apply_prefer_larger_totals(summary: &mut UsageSummary, req: &RecordUsageRequest) {
    summary.total_requests = summary.total_requests.max(req.requests);
    summary.total_duration_ms = summary.total_duration_ms.max(req.duration_ms);
    if let Some(ts) = req.updated_at_ms {
        summary.updated_at_ms = summary.updated_at_ms.max(ts);
    }
    if let Some(cost) = req.cost_usd.filter(|cost| cost.is_finite()) {
        summary.total_cost_usd = Some(summary.total_cost_usd.unwrap_or(0.0).max(cost));
    }

    let incoming_total = req
        .input_tokens
        .saturating_add(req.output_tokens)
        .saturating_add(req.reasoning_tokens)
        .saturating_add(req.cache_read_tokens)
        .saturating_add(req.cache_write_tokens);
    if incoming_total <= summary.total_tokens() {
        return;
    }

    summary.total_input_tokens = req.input_tokens;
    summary.total_output_tokens = req.output_tokens;
    summary.total_reasoning_tokens = req.reasoning_tokens;
    summary.total_cache_read_tokens = req.cache_read_tokens;
    summary.total_cache_write_tokens = req.cache_write_tokens;

    let Some(target_model) = req
        .fallback_model_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    else {
        return;
    };

    let sum_input: u64 = summary.model_records.iter().map(|r| r.input_tokens).sum();
    let sum_output: u64 = summary.model_records.iter().map(|r| r.output_tokens).sum();
    let sum_reasoning: u64 = summary
        .model_records
        .iter()
        .map(|r| r.reasoning_tokens)
        .sum();
    let sum_cache_read: u64 = summary
        .model_records
        .iter()
        .map(|r| r.cache_read_tokens)
        .sum();
    let sum_cache_write: u64 = summary
        .model_records
        .iter()
        .map(|r| r.cache_write_tokens)
        .sum();

    let delta_input = req.input_tokens.saturating_sub(sum_input);
    let delta_output = req.output_tokens.saturating_sub(sum_output);
    let delta_reasoning = req.reasoning_tokens.saturating_sub(sum_reasoning);
    let delta_cache_read = req.cache_read_tokens.saturating_sub(sum_cache_read);
    let delta_cache_write = req.cache_write_tokens.saturating_sub(sum_cache_write);

    if delta_input + delta_output + delta_reasoning + delta_cache_read + delta_cache_write == 0 {
        return;
    }

    if let Some(existing) = summary
        .model_records
        .iter_mut()
        .find(|r| r.model_id == target_model)
    {
        existing.input_tokens = existing.input_tokens.saturating_add(delta_input);
        existing.output_tokens = existing.output_tokens.saturating_add(delta_output);
        existing.reasoning_tokens = existing.reasoning_tokens.saturating_add(delta_reasoning);
        existing.cache_read_tokens = existing.cache_read_tokens.saturating_add(delta_cache_read);
        existing.cache_write_tokens = existing
            .cache_write_tokens
            .saturating_add(delta_cache_write);
    } else {
        summary.model_records.push(ModelUsageRecord {
            model_id: target_model.to_owned(),
            request_count: summary.total_requests.max(1),
            input_tokens: delta_input,
            output_tokens: delta_output,
            reasoning_tokens: delta_reasoning,
            cache_read_tokens: delta_cache_read,
            cache_write_tokens: delta_cache_write,
            cost_usd: None,
        });
    }
}
