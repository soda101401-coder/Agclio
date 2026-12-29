//! DeepSeek pricing tables, billing windows and the existing HTTP handler.
use super::now_ms;
use axum::{
    Json,
    extract::Query,
    response::{IntoResponse, Response},
};
use chrono::{DateTime, Datelike, FixedOffset, Timelike, Weekday};
use serde::{Deserialize, Serialize};
use serde_json::json;

const BEIJING_OFFSET_SECS: i32 = 8 * 3600;
const PRICING_EFFECTIVE_START_MS: i64 = 1_786_896_000_000; // 2026-08-17 00:00:00 UTC+8
const PRICING_EFFECTIVE_END_MS: i64 = 1_830_268_800_000; // 2028-01-01 00:00:00 UTC+8

/// Statutory Chinese public holidays (YYYY-MM-DD in Asia/Shanghai) billed at
/// off-peak rates all day (single Rust source of truth for HTTP & DSH driver).
const CHINA_PUBLIC_HOLIDAYS: &[&str] = &[
    // 2026
    "2026-01-01",
    "2026-01-02",
    "2026-01-03",
    "2026-02-15",
    "2026-02-16",
    "2026-02-17",
    "2026-02-18",
    "2026-02-19",
    "2026-02-20",
    "2026-02-21",
    "2026-02-22",
    "2026-02-23",
    "2026-04-04",
    "2026-04-05",
    "2026-04-06",
    "2026-05-01",
    "2026-05-02",
    "2026-05-03",
    "2026-05-04",
    "2026-05-05",
    "2026-06-19",
    "2026-06-20",
    "2026-06-21",
    "2026-09-25",
    "2026-09-26",
    "2026-09-27",
    "2026-10-01",
    "2026-10-02",
    "2026-10-03",
    "2026-10-04",
    "2026-10-05",
    "2026-10-06",
    "2026-10-07",
    // 2027: State Council notice 国办发明电〔2026〕10号, 2026-11-05
    "2027-01-01",
    "2027-01-02",
    "2027-01-03",
    "2027-02-05",
    "2027-02-06",
    "2027-02-07",
    "2027-02-08",
    "2027-02-09",
    "2027-02-10",
    "2027-02-11",
    "2027-02-12",
    "2027-02-13",
    "2027-04-03",
    "2027-04-04",
    "2027-04-05",
    "2027-05-01",
    "2027-05-02",
    "2027-05-03",
    "2027-05-04",
    "2027-05-05",
    "2027-06-09",
    "2027-09-15",
    "2027-10-01",
    "2027-10-02",
    "2027-10-03",
    "2027-10-04",
    "2027-10-05",
    "2027-10-06",
    "2027-10-07",
];

// ============================================================================
// 2. DSH Peak / Off-Peak Pricing (/api/v2/dsh/pricing)
// ============================================================================

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct PerMillionRates {
    pub cache_hit: f64,
    pub cache_miss: f64,
    pub output: f64,
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct ModelPricingTable {
    canonical_id: &'static str,
    cny_off_peak: PerMillionRates,
    cny_peak: PerMillionRates,
    usd_off_peak: PerMillionRates,
    usd_peak: PerMillionRates,
}

impl ModelPricingTable {
    pub(crate) fn canonical_id(&self) -> &'static str {
        self.canonical_id
    }

    pub(crate) fn rates_for(&self, normalized_currency: &str, is_peak: bool) -> PerMillionRates {
        match (normalized_currency, is_peak) {
            ("USD", true) => self.usd_peak,
            ("USD", false) => self.usd_off_peak,
            (_, true) => self.cny_peak,
            (_, false) => self.cny_off_peak,
        }
    }
}

const FLASH_PRICING: ModelPricingTable = ModelPricingTable {
    canonical_id: "deepseek-flash",
    cny_off_peak: PerMillionRates {
        cache_hit: 0.02,
        cache_miss: 1.0,
        output: 4.0,
    },
    cny_peak: PerMillionRates {
        cache_hit: 0.04,
        cache_miss: 2.0,
        output: 8.0,
    },
    usd_off_peak: PerMillionRates {
        cache_hit: 0.003,
        cache_miss: 0.15,
        output: 0.60,
    },
    usd_peak: PerMillionRates {
        cache_hit: 0.006,
        cache_miss: 0.30,
        output: 1.20,
    },
};

const V4_PRO_PRICING: ModelPricingTable = ModelPricingTable {
    canonical_id: "deepseek-v4-pro",
    cny_off_peak: PerMillionRates {
        cache_hit: 0.15,
        cache_miss: 4.5,
        output: 13.5,
    },
    cny_peak: PerMillionRates {
        cache_hit: 0.30,
        cache_miss: 9.0,
        output: 27.0,
    },
    usd_off_peak: PerMillionRates {
        cache_hit: 0.022,
        cache_miss: 0.66,
        output: 1.98,
    },
    usd_peak: PerMillionRates {
        cache_hit: 0.044,
        cache_miss: 1.32,
        output: 3.96,
    },
};

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct DshPricingQuery {
    #[serde(default)]
    timestamp_ms: Option<i64>,
    #[serde(default)]
    model_id: Option<String>,
    #[serde(default)]
    currency: Option<String>,
    #[serde(default)]
    prompt_tokens: Option<i64>,
    #[serde(default)]
    cached_tokens: Option<i64>,
    #[serde(default)]
    cache_creation_tokens: Option<i64>,
    #[serde(default)]
    output_tokens: Option<i64>,
    #[serde(default)]
    reasoning_tokens: Option<i64>,
    #[serde(default)]
    total_tokens: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct DshPricingWindow {
    pub timestamp_ms: i64,
    pub is_peak: bool,
    pub window: String,
    pub multiplier: f64,
    pub is_weekend: bool,
    pub is_holiday: bool,
    pub beijing_date: String,
    pub beijing_hour: u32,
    pub peak_windows_beijing: Vec<String>,
    pub peak_windows_utc: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct DshPricingEstimate {
    pub model_canonical_id: String,
    pub currency: String,
    pub rates_per_million: PerMillionRates,
    pub estimated_cost: Option<f64>,
}

pub(crate) fn normalize_pricing_currency(currency: &str) -> Option<&'static str> {
    match currency.trim().to_ascii_uppercase().as_str() {
        "USD" => Some("USD"),
        "CNY" | "RMB" => Some("CNY"),
        _ => None,
    }
}

pub(crate) fn resolve_model_pricing(raw_model_id: &str) -> Option<ModelPricingTable> {
    let trimmed = raw_model_id.trim();
    if trimmed.is_empty() {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    let model_part = if let Some((provider, rest)) = lower.split_once(':') {
        if provider != "deepseek-account" && provider != "deepseek" {
            return None;
        }
        rest
    } else {
        lower.as_str()
    };
    match model_part {
        "deepseek-flash"
        | "deepseek-v4-flash"
        | "deepseek-v4-flash-vision-exp"
        | "deepseek-v4.1-flash"
        | "deepseek-v4.1-flash-1214" => Some(FLASH_PRICING),
        "deepseek-v4-pro" | "deepseek-v4-pro-0813" => Some(V4_PRO_PRICING),
        _ => None,
    }
}

pub(crate) fn evaluate_pricing_window_checked(timestamp_ms: i64) -> Option<DshPricingWindow> {
    let utc = DateTime::from_timestamp_millis(timestamp_ms)?;
    let beijing_tz = FixedOffset::east_opt(BEIJING_OFFSET_SECS).expect("valid UTC+8 offset");
    let bjt = utc.with_timezone(&beijing_tz);
    let weekday = bjt.weekday();
    let is_weekend = matches!(weekday, Weekday::Sat | Weekday::Sun);
    let beijing_date = format!("{:04}-{:02}-{:02}", bjt.year(), bjt.month(), bjt.day());
    let is_holiday = CHINA_PUBLIC_HOLIDAYS.contains(&beijing_date.as_str());
    let beijing_hour = bjt.hour();
    let is_peak = !is_weekend
        && !is_holiday
        && ((9..=11).contains(&beijing_hour) || (14..=17).contains(&beijing_hour));

    Some(DshPricingWindow {
        timestamp_ms,
        is_peak,
        window: if is_peak { "peak" } else { "off_peak" }.to_owned(),
        multiplier: if is_peak { 1.0 } else { 0.5 },
        is_weekend,
        is_holiday,
        beijing_date,
        beijing_hour,
        peak_windows_beijing: vec!["09:00-12:00".to_owned(), "14:00-18:00".to_owned()],
        peak_windows_utc: vec!["01:00-04:00".to_owned(), "06:00-10:00".to_owned()],
    })
}

pub(crate) fn evaluate_pricing_window(timestamp_ms: i64) -> DshPricingWindow {
    evaluate_pricing_window_checked(timestamp_ms).unwrap_or_else(|| {
        let fallback_ms = now_ms();
        let mut win =
            evaluate_pricing_window_checked(fallback_ms).expect("current timestamp must be valid");
        win.timestamp_ms = timestamp_ms;
        win
    })
}

fn estimate_model_cost(
    model_id: &str,
    currency: &str,
    window: &DshPricingWindow,
    query: &DshPricingQuery,
) -> Option<DshPricingEstimate> {
    let table = resolve_model_pricing(model_id)?;
    let normalized_currency = normalize_pricing_currency(currency)?;
    let rates = table.rates_for(normalized_currency, window.is_peak);

    let has_tokens = query.prompt_tokens.is_some()
        || query.cached_tokens.is_some()
        || query.cache_creation_tokens.is_some()
        || query.output_tokens.is_some()
        || query.reasoning_tokens.is_some();

    let estimated_cost = if has_tokens
        && (PRICING_EFFECTIVE_START_MS..PRICING_EFFECTIVE_END_MS).contains(&window.timestamp_ms)
    {
        estimate_token_cost(query, rates)
    } else {
        None
    };

    Some(DshPricingEstimate {
        model_canonical_id: table.canonical_id.to_owned(),
        currency: normalized_currency.to_owned(),
        rates_per_million: rates,
        estimated_cost,
    })
}

fn estimate_token_cost(query: &DshPricingQuery, rates: PerMillionRates) -> Option<f64> {
    let prompt = query.prompt_tokens.unwrap_or(0);
    let cached = query.cached_tokens.unwrap_or(0);
    let cache_create = query.cache_creation_tokens.unwrap_or(0);
    let output = query.output_tokens.unwrap_or(0);
    let reasoning = query.reasoning_tokens.unwrap_or(0);
    let total = query.total_tokens.unwrap_or(0);
    if prompt < 0 || cached < 0 || cache_create < 0 || output < 0 || reasoning < 0 || total < 0 {
        None
    } else {
        let cache_hit = cached;
        let cache_miss = prompt + cache_create;
        let combined = cache_hit + cache_miss + output;
        let billable_output = if reasoning > 0 && total == combined + reasoning {
            output + reasoning
        } else {
            output
        };
        if cache_hit == 0 && cache_miss == 0 && billable_output == 0 {
            None
        } else {
            let cost = (cache_hit as f64 * rates.cache_hit
                + cache_miss as f64 * rates.cache_miss
                + billable_output as f64 * rates.output)
                / 1_000_000.0;
            (cost.is_finite() && cost >= 0.0).then_some(cost)
        }
    }
}

pub(super) async fn get_dsh_pricing(Query(query): Query<DshPricingQuery>) -> Response {
    let ts = query.timestamp_ms.unwrap_or_else(now_ms);
    let currency = query.currency.as_deref().unwrap_or("CNY");
    let window = evaluate_pricing_window(ts);
    let estimate = query
        .model_id
        .as_deref()
        .and_then(|id| estimate_model_cost(id, currency, &window, &query));

    Json(json!({
        "success": true,
        "window": window,
        "estimate": estimate,
        "models": [
            {
                "canonicalId": FLASH_PRICING.canonical_id,
                "cnyOffPeak": FLASH_PRICING.cny_off_peak,
                "cnyPeak": FLASH_PRICING.cny_peak,
                "usdOffPeak": FLASH_PRICING.usd_off_peak,
                "usdPeak": FLASH_PRICING.usd_peak,
            },
            {
                "canonicalId": V4_PRO_PRICING.canonical_id,
                "cnyOffPeak": V4_PRO_PRICING.cny_off_peak,
                "cnyPeak": V4_PRO_PRICING.cny_peak,
                "usdOffPeak": V4_PRO_PRICING.usd_off_peak,
                "usdPeak": V4_PRO_PRICING.usd_peak,
            }
        ],
    }))
    .into_response()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn evaluates_dsh_peak_and_off_peak_windows_including_holidays() {
        // 2026-08-18 is Tuesday; 10:30 Beijing Time = 02:30 UTC -> peak
        let peak_ts = DateTime::parse_from_rfc3339("2026-08-18T10:30:00+08:00")
            .unwrap()
            .timestamp_millis();
        let peak = evaluate_pricing_window(peak_ts);
        assert!(peak.is_peak);
        assert_eq!(peak.multiplier, 1.0);
        assert_eq!(peak.window, "peak");

        // 2026-08-18 12:30 Beijing Time -> lunch break -> off_peak
        let lunch_ts = DateTime::parse_from_rfc3339("2026-08-18T12:30:00+08:00")
            .unwrap()
            .timestamp_millis();
        let lunch = evaluate_pricing_window(lunch_ts);
        assert!(!lunch.is_peak);
        assert_eq!(lunch.multiplier, 0.5);

        // 2026-10-01 (Thursday, National Day holiday) 10:00 Beijing Time -> off_peak
        let holiday_ts = DateTime::parse_from_rfc3339("2026-10-01T10:00:00+08:00")
            .unwrap()
            .timestamp_millis();
        let holiday = evaluate_pricing_window(holiday_ts);
        assert!(holiday.is_holiday);
        assert!(!holiday.is_peak);
        assert_eq!(holiday.multiplier, 0.5);

        // Weekend (2026-08-22 Saturday) 10:00 Beijing Time -> off_peak
        let sat_ts = DateTime::parse_from_rfc3339("2026-08-22T10:00:00+08:00")
            .unwrap()
            .timestamp_millis();
        let sat = evaluate_pricing_window_checked(sat_ts).unwrap();
        assert!(sat.is_weekend);
        assert!(!sat.is_peak);

        // 2027 holiday (2027-02-05) 15:00 Beijing Time -> off_peak
        let h2027_ts = DateTime::parse_from_rfc3339("2027-02-05T15:00:00+08:00")
            .unwrap()
            .timestamp_millis();
        let h2027 = evaluate_pricing_window_checked(h2027_ts).unwrap();
        assert!(h2027.is_holiday);
        assert!(!h2027.is_peak);

        // Exact boundary hours on weekday 2026-08-18
        for (hms, expected_peak) in [
            ("08:59:59", false),
            ("09:00:00", true),
            ("11:59:59", true),
            ("12:00:00", false),
            ("13:59:59", false),
            ("14:00:00", true),
            ("17:59:59", true),
            ("18:00:00", false),
        ] {
            let ts = DateTime::parse_from_rfc3339(&format!("2026-08-18T{hms}+08:00"))
                .unwrap()
                .timestamp_millis();
            assert_eq!(
                evaluate_pricing_window_checked(ts).unwrap().is_peak,
                expected_peak,
                "boundary {hms}"
            );
        }

        assert!(evaluate_pricing_window_checked(i64::MAX).is_none());
        assert_eq!(normalize_pricing_currency(" rmb "), Some("CNY"));
        assert_eq!(normalize_pricing_currency("usd"), Some("USD"));
        assert_eq!(normalize_pricing_currency("EUR"), None);
        assert_eq!(
            resolve_model_pricing("deepseek-account:deepseek-v4.1-flash")
                .unwrap()
                .canonical_id(),
            "deepseek-flash"
        );
        assert_eq!(
            resolve_model_pricing("deepseek:deepseek-v4-pro-0813")
                .unwrap()
                .canonical_id(),
            "deepseek-v4-pro"
        );
        assert!(resolve_model_pricing("openai:deepseek-flash").is_none());
    }
}
