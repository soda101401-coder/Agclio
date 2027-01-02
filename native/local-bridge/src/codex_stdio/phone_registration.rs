//! Native phone registrations are fixed at thread/start. Discovery follows the live host.
use super::{Codex, DISCOVERY, HashSet, PHONE_NAMESPACE, ProviderId, SessionKey, Value, append_tools, json, same_browser_spec};
use crate::session_runtime::host_requests::{phone_discovery_spec, phone_discovery_v1};

pub(super) enum PhoneRegistration {
    Started(bool),
    Resumed { command: bool, direct: HashSet<String> },
}

impl PhoneRegistration {
    fn matches(&self, name: Option<&str>, wants_command: bool) -> bool {
        match self {
            Self::Started(direct) => name.is_none() || *direct,
            Self::Resumed { command, direct } =>
                (!wants_command || *command) && name.is_none_or(|name| direct.contains(name)),
        }
    }

    fn resume(saved: &[Value], current: Option<&Value>) -> Option<Self> {
        let mut entries = saved.iter().filter(|spec| spec["name"] == DISCOVERY);
        let entry = entries.next()?;
        if entries.next().is_some() { return None; }
        let command = same_browser_spec(entry, &phone_discovery_spec());
        if !command && !same_browser_spec(entry, &phone_discovery_v1()) { return None; }

        // Adding android_display must not revoke already registered actions. Compare each
        // saved function with the actual current schema, never grant new direct names.
        let mut direct = HashSet::new();
        let mut groups = saved.iter().filter(|spec| spec["name"] == PHONE_NAMESPACE);
        if let (Some(group), None, Some(current)) = (groups.next(), groups.next(), current)
            && group["type"] == "namespace" && group["description"] == current["description"]
            && let (Some(old), Some(live)) = (group["tools"].as_array(), current["tools"].as_array())
        {
            for expected in live {
                let Some(name) = expected["name"].as_str() else { continue; };
                let mut entries = old.iter().filter(|actual| actual["name"] == name);
                if let (Some(actual), None) = (entries.next(), entries.next())
                    && actual["deferLoading"] == true
                    && actual["description"] == expected["description"]
                    && actual["inputSchema"] == expected["inputSchema"]
                    && actual["outputSchema"] == expected["outputSchema"]
                {
                    direct.insert(name.to_owned());
                }
            }
        }
        Some(Self::Resumed { command, direct })
    }
}

impl Codex {
    /// One small native entry is independent of accessibility readiness. A
    /// model discovers the currently advertised schemas only when it needs them.
    pub(crate) fn register_phone_tools(&self, params: &mut Value) -> (bool, bool) {
        let Some(host) = self.phone.get() else { return (false, false); };
        let discover = append_tools(params, json!([phone_discovery_spec()])).contains(DISCOVERY);
        let direct = discover && host.broker.phone_catalog_now(self.profile()).and_then(phone_namespace)
            .is_some_and(|namespace| {
                let Some(tools) = params["dynamicTools"].as_array_mut() else { return false; };
                if tools.iter().any(|tool| tool["name"] == PHONE_NAMESPACE || tool["namespace"] == PHONE_NAMESPACE) {
                    return false;
                }
                tools.push(namespace);
                true
            });
        (discover, direct)
    }

    pub(crate) fn remember_phone_discovery(&self, thread: &str, registration: (bool, bool)) {
        if let Some(host) = self.phone.get().filter(|_| registration.0) {
            host.phone_discoveries.lock().unwrap_or_else(|e| e.into_inner()).insert(thread.into(), PhoneRegistration::Started(registration.1));
        }
    }

    pub(super) async fn ensure_phone_discovery(&self, thread: &str, direct: Option<&str>, command: bool) -> Option<()> {
        let host = self.phone.get()?;
        if let Some(registration) = host.phone_discoveries.lock().unwrap_or_else(|e| e.into_inner()).get(thread) {
            return registration.matches(direct, command).then_some(());
        }
        let key = SessionKey::validated(self.profile(), ProviderId::Codex, thread).ok()?;
        let path = host.owners.inspect_snapshot(&key, |snapshot| {
            let native = &snapshot.native_ext["thread"];
            (native["id"].as_str() == Some(thread)).then(|| native["path"].as_str().map(str::to_owned)).flatten()
        })??;
        let paths = self.rollout_paths()?;
        let owner = thread.to_owned();
        let saved = tokio::task::spawn_blocking(move || paths.read_dynamic_tools(std::path::Path::new(&path), &owner))
            .await.ok()?.ok()??;
        if !self.phone_session_owned(thread) { return None; }
        let namespace = host.broker.phone_catalog_now(self.profile()).and_then(phone_namespace);
        let registration = PhoneRegistration::resume(&saved, namespace.as_ref())?;
        let matched = registration.matches(direct, command);
        // A cold host may advertise its catalog later. Do not cache an absent namespace.
        if namespace.is_some() {
            host.phone_discoveries.lock().unwrap_or_else(|e| e.into_inner()).insert(thread.into(), registration);
        }
        matched.then_some(())
    }
}

fn phone_namespace(catalog: Value) -> Option<Value> {
    let Value::Array(mut tools) = catalog else { return None; };
    tools.retain(|spec| spec["name"].is_string() && spec["description"].is_string() && spec["inputSchema"].is_object());
    if tools.is_empty() { return None; }
    for spec in &mut tools {
        spec["type"] = json!("function");
        // Upstream supports deferred function tools *within* a namespace.
        // Flat deferred tools are rejected by thread/start.
        spec["deferLoading"] = json!(true);
    }
    Some(json!({"type":"namespace","name":PHONE_NAMESPACE,"description":"Android phone operation tools; discover their schemas as needed.","tools":tools}))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn restored_native_namespace_only_retains_identical_functions() {
        let read = json!({"name":"android_get_status","description":"Status","inputSchema":{"type":"object"}});
        let display = json!({"name":"android_display","description":"Display","inputSchema":{"type":"object"}});
        let mut old = phone_namespace(json!([read])).unwrap();
        let current = phone_namespace(json!([read, display])).unwrap();
        assert_eq!(old["type"], "namespace");
        assert_eq!(old["name"], PHONE_NAMESPACE);
        assert_eq!(old["tools"][0]["deferLoading"], true);
        let resume = |spec: &Value| PhoneRegistration::resume(
            &[phone_discovery_spec(), spec.clone()], Some(&current)
        ).unwrap();
        assert!(resume(&old).matches(Some("android_get_status"), false));
        assert!(!resume(&old).matches(Some("android_display"), false));
        assert!(resume(&current).matches(Some("android_display"), false));
        old["tools"][0]["deferLoading"] = json!(false);
        assert!(!resume(&old).matches(Some("android_get_status"), false));
        old["tools"][0]["deferLoading"] = json!(true);
        old["tools"][0]["inputSchema"] = json!({"type":"string"});
        assert!(!resume(&old).matches(Some("android_get_status"), false));
        assert!(resume(&old).matches(None, true));
    }

    #[test]
    fn pre_command_threads_restore_only_their_real_discovery_contract() {
        let legacy = phone_discovery_v1();
        let registration = PhoneRegistration::resume(std::slice::from_ref(&legacy), None).unwrap();
        assert!(registration.matches(None, false));
        assert!(!registration.matches(None, true));
        assert!(!registration.matches(Some("android_display"), false));
        assert!(PhoneRegistration::resume(&[], None).is_none());
        assert!(PhoneRegistration::resume(&[legacy.clone(), phone_discovery_spec()], None).is_none());
        for (field, value) in [("description",json!("other")),("namespace",json!("other")),
                               ("inputSchema",json!({"type":"object"})),("deferLoading",json!(true))] {
            let mut forged = legacy.clone();
            forged[field] = value;
            assert!(PhoneRegistration::resume(&[forged], None).is_none());
        }
    }
}
