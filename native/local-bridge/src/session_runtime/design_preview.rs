//! Verify the exact CLI workspace for a UI-selected design document.
//! The renderer stays in the workspace's host. This cannot create a new session.
use super::*;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct Target {
    profile: String,
    provider: ProviderId,
    conversation_id: String,
    runtime_id: String,
    cwd: String,
    bridge_epoch: u64,
}

fn matches(target: &Target, snapshot: &types::SessionSnapshot) -> bool {
    !snapshot.canonical_meta.archived
        && snapshot.bridge_epoch == target.bridge_epoch
        && snapshot.canonical_meta.runtime_id.as_deref() == Some(target.runtime_id.as_str())
        && snapshot.canonical_meta.cwd.as_deref() == Some(target.cwd.as_str())
}

pub(super) async fn verify(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Json(target): Json<Target>,
) -> Response {
    let result = (|| {
        let context = transport_context(&headers, Some(target.profile.clone()), Some(target.runtime_id.clone()))?;
        let key = SessionKey::validated(context.profile, target.provider, target.conversation_id.clone())
            .map_err(DriverError::bad_request)?;
        let snapshot = runtime.store.snapshot(&key)
            .ok_or_else(|| DriverError::conflict("Design session disappeared; reopen preview"))?;
        if target.cwd.is_empty() || !matches(&target, &snapshot) {
            return Err(DriverError::conflict("Design workspace changed; reopen preview"));
        }
        Ok(json!({"success":true}))
    })();
    match result { Ok(value) => Json(value).into_response(), Err(err) => err_response(err) }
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
