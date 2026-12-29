//! Verify the exact CLI workspace for a UI-selected design document.
//! The renderer stays in the workspace's host. This cannot create a new session.
use super::*;
use serde::Serialize;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct Target {
    pub(crate) profile: String,
    pub(crate) provider: ProviderId,
    pub(crate) conversation_id: String,
    pub(crate) runtime_id: String,
    pub(crate) cwd: String,
    pub(crate) bridge_epoch: u64,
}

fn matches(target: &Target, snapshot: &types::SessionSnapshot) -> bool {
    !snapshot.canonical_meta.archived
        && snapshot.bridge_epoch == target.bridge_epoch
        && snapshot.canonical_meta.runtime_id.as_deref() == Some(target.runtime_id.as_str())
        && snapshot.canonical_meta.cwd.as_deref() == Some(target.cwd.as_str())
}

impl Target {
    /// Derive from the native caller's verified session identity and actual
    /// canonical workspace. A preview tool's arguments never supply its owner.
    pub(crate) fn from_native(
        store: &store::SessionStore, key: &SessionKey, runtime: &str,
    ) -> Option<Self> {
        store.inspect_snapshot(key, |snapshot| {
            let target = Self {
                profile: key.profile.clone(),
                provider: key.provider,
                conversation_id: key.conversation_id.clone(),
                runtime_id: runtime.to_owned(),
                cwd: snapshot.canonical_meta.cwd.clone()?,
                bridge_epoch: snapshot.bridge_epoch,
            };
            (!target.cwd.is_empty() && target.bridge_epoch == store.bridge_epoch()
                && matches(&target, snapshot)).then_some(target)
        }).flatten()
    }

    pub(crate) fn is_current(&self, store: &store::SessionStore) -> bool {
        if self.cwd.is_empty() || self.bridge_epoch != store.bridge_epoch() {
            return false;
        }
        let Ok(key) = SessionKey::validated(self.profile.clone(), self.provider, self.conversation_id.clone()) else {
            return false;
        };
        store.inspect_snapshot(&key, |snapshot| matches(self, snapshot)).unwrap_or(false)
    }

    pub(crate) fn verify(&self, store: &store::SessionStore, headers: &HeaderMap) -> Result<(), DriverError> {
        transport_context(headers, Some(self.profile.clone()), Some(self.runtime_id.clone()))?;
        SessionKey::validated(self.profile.clone(), self.provider, self.conversation_id.clone())
            .map_err(DriverError::bad_request)?;
        if !self.is_current(store) {
            return Err(DriverError::conflict("Design workspace changed; reopen preview"));
        }
        Ok(())
    }
}

pub(super) async fn verify(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Json(target): Json<Target>,
) -> Response {
    match target.verify(&runtime.store, &headers) {
        Ok(()) => Json(json!({"success":true})).into_response(),
        Err(err) => err_response(err),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stale_workspace_runtime_epoch_and_archive_are_rejected() {
        let mut target = Target {
            profile: "default".into(), provider: ProviderId::Codex,
            conversation_id: "thread".into(), runtime_id: "runtime-a".into(),
            cwd: "/project".into(), bridge_epoch: 7,
        };
        let key = SessionKey::validated("default", ProviderId::Codex, "thread").unwrap();
        let mut snapshot = types::SessionSnapshot::empty(key);
        snapshot.canonical_meta.runtime_id = Some("runtime-a".into());
        snapshot.canonical_meta.cwd = Some("/project".into());
        snapshot.bridge_epoch = 7;
        assert!(matches(&target, &snapshot));
        target.bridge_epoch += 1;
        assert!(!matches(&target, &snapshot));
        target.bridge_epoch -= 1; target.cwd = "/other".into();
        assert!(!matches(&target, &snapshot));
        target.cwd = "/project".into(); target.runtime_id = "runtime-b".into();
        assert!(!matches(&target, &snapshot));
        target.runtime_id = "runtime-a".into(); snapshot.canonical_meta.archived = true;
        assert!(!matches(&target, &snapshot));
    }
}
