//! Read only the existing durable session observation. A provider catalog
//! supplies choices, not another conversation's selected settings.
use super::types::{ConfigOption, ProviderControlCatalog, ProviderId, SessionSnapshot};
use serde_json::{Map, Value, json};

pub(super) fn observed_options(snapshot: &SessionSnapshot) -> Vec<ConfigOption> {
    let mut options = snapshot.config_options.clone();
    if snapshot.key.provider != ProviderId::Dsh {
        return options;
    }
    // DSH publishes replacement control projections in nativeExt, rather
    // than ConfigUpdated. Preserve that native source even when its CLI sleeps.
    let ext = &snapshot.native_ext;
    let next = &ext["modelSelection"]["next"];
    let text = |v: &Value| v.as_str().filter(|s| !s.is_empty()).map(|s| json!(s));
    let model = next["provider"]
        .as_str()
        .zip(next["model"].as_str())
        .filter(|(p, m)| !p.is_empty() && !m.is_empty())
        .map(|(p, m)| json!(format!("{p}:{m}")));
    let effort = model.as_ref().map(|_| {
        next.get("reasoningEffort")
            .or_else(|| next.get("reasoning_effort"))
            .cloned()
            .unwrap_or(Value::Null)
    });
    let mode = ext["plan"]["active"]
        .as_bool()
        .map(|active| json!(if active { "plan" } else { "normal" }));
    let agent = if ext["agentPresetSelectable"] != false {
        text(&ext["agentPreset"])
            .or_else(|| text(&ext["agentPreset"]["id"]))
            .or_else(|| text(&ext["agentPreset"]["currentValue"]))
    } else {
        None
    };
    for (id, category, label, value) in [
        ("model", "model", "Model", model),
        ("reasoningEffort", "thought_level", "Reasoning", effort),
        (
            "permissionPreset",
            "permission",
            "Permission",
            text(&ext["permissions"]["currentValue"]),
        ),
        ("agentPreset", "agent_preset", "Agent preset", agent),
        ("mode", "mode", "Mode", mode),
    ] {
        if let Some(value) = value {
            if let Some(option) = options.iter_mut().find(|o| o.id == id) {
                option.value = value;
            } else {
                options.push(ConfigOption {
                    id: id.into(),
                    category: category.into(),
                    label: label.into(),
                    description: None,
                    control_type: Some("select".into()),
                    value,
                    choices: Vec::new(),
                });
            }
        } else {
            options.retain(|o| o.id != id);
        }
    }
    options
}

pub(super) fn values(snapshot: &SessionSnapshot) -> Map<String, Value> {
    observed_options(snapshot)
        .into_iter()
        .map(|o| (o.id, o.value))
        .collect()
}

pub(super) fn from_snapshot(snapshot: &SessionSnapshot) -> Option<ProviderControlCatalog> {
    let config_options = observed_options(snapshot);
    (!config_options.is_empty()).then_some(ProviderControlCatalog {
        provider: snapshot.key.provider,
        config_options,
        native_ext: Value::Null,
        model_bound_controls: Default::default(),
        model_control_meta: Default::default(),
    })
}

pub(super) fn overlay_cached(catalog: &mut ProviderControlCatalog, snapshot: &SessionSnapshot) {
    let observed = observed_options(snapshot);
    if snapshot.key.provider == ProviderId::Dsh
        && snapshot.native_ext["agentPresetSelectable"] == false
    {
        catalog.config_options.retain(|o| o.id != "agentPreset");
        for rows in catalog.model_bound_controls.values_mut() {
            rows.retain(|o| o.id != "agentPreset");
        }
    }
    for row in &mut catalog.config_options {
        let actual = observed.iter().find(|o| o.id == row.id);
        row.value = actual.map(|o| o.value.clone()).unwrap_or(Value::Null);
        if row.choices.is_empty() {
            if let Some(actual) = actual {
                row.choices = actual.choices.clone();
            }
        }
        // The cache may carry a different draft's default-selection marker.
        // Null is an observed default only with an actual session option.
        for choice in row.choices.iter_mut().filter_map(Value::as_object_mut) {
            if choice.get("value").is_some_and(Value::is_null) {
                choice.remove("nativeSelected");
                if actual.is_some()
                    && row.value.is_null()
                    && matches!(
                        (snapshot.key.provider, row.id.as_str()),
                        (ProviderId::Dsh, "reasoningEffort") | (ProviderId::Opencode, "variant")
                    )
                {
                    choice.insert("nativeSelected".into(), json!(true));
                }
            }
        }
    }
    for option in observed {
        if !catalog.config_options.iter().any(|row| row.id == option.id) {
            catalog.config_options.push(option);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::SessionKey;
    #[test]
    fn every_provider_can_display_its_saved_controls_without_a_directory() {
        for provider in [
            ProviderId::Codex,
            ProviderId::Claude,
            ProviderId::Opencode,
            ProviderId::Agy,
        ] {
            let mut snapshot =
                SessionSnapshot::empty(SessionKey::validated("work", provider, "s").unwrap());
            snapshot.config_options.push(ConfigOption {
                id: "model".into(),
                category: "model".into(),
                label: "Model".into(),
                description: None,
                control_type: None,
                value: json!("saved"),
                choices: vec![json!("saved")],
            });
            assert_eq!(
                from_snapshot(&snapshot).unwrap().config_options[0].value,
                "saved"
            );
            assert_eq!(values(&snapshot)["model"], "saved");
        }
    }
    #[test]
    fn dsh_uses_durable_native_selection_not_draft_defaults() {
        let mut snapshot =
            SessionSnapshot::empty(SessionKey::validated("work", ProviderId::Dsh, "s").unwrap());
        snapshot.native_ext = json!({"modelSelection":{"next":{"provider":"p","model":"m","reasoningEffort":"high"}},
            "permissions":{"currentValue":"read"},"plan":{"active":true},"agentPresetSelectable":false});
        let mut catalog = from_snapshot(&snapshot).unwrap();
        assert_eq!(values(&snapshot)["model"], "p:m");
        assert_eq!(values(&snapshot)["permissionPreset"], "read");
        assert_eq!(values(&snapshot)["mode"], "plan");
        assert_eq!(values(&snapshot)["reasoningEffort"], "high");
        catalog.config_options[0].value = json!("other:model");
        // A draft default may be selected, but isn't evidence of the session's choice.
        catalog.config_options[1].choices = vec![
            json!({"id":"default","value":null,"nativeSelected":true}),
            json!("high"),
        ];
        overlay_cached(&mut catalog, &snapshot);
        assert_eq!(catalog.config_options[0].value, "p:m");
        assert_eq!(catalog.config_options[1].value, "high");
        assert_eq!(
            catalog.config_options[1].choices[0].get("nativeSelected"),
            None
        );
        snapshot.native_ext["modelSelection"]["next"]
            .as_object_mut()
            .unwrap()
            .remove("reasoningEffort");
        overlay_cached(&mut catalog, &snapshot);
        assert_eq!(catalog.config_options[1].value, Value::Null);
        assert_eq!(catalog.config_options[1].choices[0]["nativeSelected"], true);
    }
}
