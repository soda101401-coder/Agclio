//! Native ACP config option wire projection.

use crate::session_runtime::types::ConfigOption;
use serde_json::Value;

pub(super) fn parse_config_options(options: &[Value]) -> Vec<ConfigOption> {
    options.iter().filter_map(|opt| {
        let id = opt["configId"]
            .as_str()
            .or_else(|| opt["id"].as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())?
            .to_owned();
        let description = opt["description"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        let control_type = opt["type"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .or_else(|| opt["currentValue"].is_boolean().then(|| "boolean".to_owned()));
        Some(ConfigOption {
            id,
            category: opt["category"].as_str().unwrap_or("other").to_owned(),
            label: opt["name"].as_str().unwrap_or("").to_owned(),
            description,
            control_type,
            value: opt["currentValue"].clone(),
            choices: opt["options"].as_array().cloned().unwrap_or_default(),
        })
    }).collect()
}
