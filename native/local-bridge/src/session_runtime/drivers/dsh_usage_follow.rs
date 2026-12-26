//! Meter only the existing Rust-owned follow after an authenticated home proof.
use super::{DshDriver, DshEndpoint, EndpointOwner};
use crate::services::usage_ledger::{
    period_meter::{Consent, NativeScope, Observation},
    period_store::{privacy, record},
};
use crate::session_runtime::types::{SessionKey, now_ms};
use serde_json::{Value, json};
use std::{
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
};

#[derive(Debug)]
pub(super) struct HomeProof {
    path: PathBuf,
    identity: String,
}

fn directory_identity(path: &Path) -> Option<String> {
    if path.canonicalize().ok()?.as_path() != path {
        return None;
    }
    let meta = std::fs::symlink_metadata(path).ok()?;
    (meta.is_dir() && !meta.file_type().is_symlink() && meta.uid() == unsafe { libc::geteuid() })
        .then(|| format!("{}:{}", meta.dev(), meta.ino()))
}

impl DshDriver {
    pub(super) async fn prove_usage_home(&self, ep: &DshEndpoint) -> Option<HomeProof> {
        if !matches!(&ep.owner, EndpointOwner::Hosted { .. }) {
            return None;
        }
        let backup = crate::bootstrap::usage_statistics_no_backup()?;
        if privacy(&backup).ok()?.consent().collect_since_ms.is_none() {
            return None;
        }
        let boot = crate::bootstrap::android()?;
        if !crate::services::storage::shared_profile(&ep.profile) {
            return None;
        }
        let physical = boot
            .files_dir
            .join("agent-data/profiles")
            .join(&ep.profile)
            .join("dsh");
        let identity = directory_identity(&physical)?;
        let wire = self
            .call_team_scope(ep, json!({"action":"usage-scope"}))
            .await
            .ok()?;
        let guest = PathBuf::from("/opt/agclio/agent-data/profiles")
            .join(&ep.profile)
            .join("dsh");
        let actual = Path::new(wire["home"].as_str()?);
        if actual != physical.as_path() && actual != guest.as_path() {
            return None;
        }
        if wire["identity"].as_str()? != identity || directory_identity(&physical)? != identity {
            return None;
        }
        Some(HomeProof {
            path: physical,
            identity,
        })
    }
}

#[derive(Default)]
pub(super) struct LiveWindow {
    // None means no accepted native snapshot (or an invalid/gapped stream).
    cursor: Option<i64>,
    turn: Option<(u64, u64, i64)>,
}

fn safe_seq(value: &Value) -> Option<i64> {
    value
        .as_i64()
        .filter(|n| (-1..=(1_i64 << 53) - 1).contains(n))
}

impl LiveWindow {
    fn inspect<'a>(
        &mut self,
        frame: &'a Value,
        thread: &str,
        consent_at_start: impl FnOnce() -> Option<Consent>,
        observed: i64,
    ) -> Option<(u64, &'a Value)> {
        match frame["type"].as_str()? {
            "snapshot" => {
                self.turn = None;
                self.cursor = if frame["header"]["id"].as_str() == Some(thread) {
                    safe_seq(&frame["cursor"])
                } else {
                    None
                };
                None
            }
            "event" => {
                let prev = self.cursor?;
                let event = frame.get("event")?;
                let seq = safe_seq(&event["seq"])?;
                if seq <= prev {
                    return None;
                }
                if prev.checked_add(1) != Some(seq) {
                    self.cursor = None;
                    self.turn = None;
                    return None;
                }
                self.cursor = Some(seq);
                let turn = event["data"]["turn"].as_u64();
                match event["type"].as_str()? {
                    "turn/start" => {
                        self.turn = None;
                        let at = event["time"].as_i64()?;
                        let consent = consent_at_start()?;
                        if at > 0
                            && at <= observed
                            && consent.collect_since_ms.is_some_and(|since| at >= since)
                        {
                            self.turn = Some((turn?, consent.generation, at));
                        }
                        None
                    }
                    "turn/end" => {
                        self.turn = None;
                        None
                    }
                    "assistant/message" | "assistant/attempt" => {
                        let (admitted, epoch, start) = self.turn?;
                        (turn == Some(admitted)
                            && event["time"]
                                .as_i64()
                                .is_some_and(|at| at >= start && at <= observed))
                        .then_some((epoch, event))
                    }
                    _ => None,
                }
            }
            _ => None,
        }
    }
}

#[derive(Default)]
pub(super) struct FollowUsage {
    pub(super) home: Option<HomeProof>,
    window: LiveWindow,
}

impl FollowUsage {
    pub(super) fn bind(&mut self, home: HomeProof) {
        if self.home.is_none() {
            // Keep the already-observed cursor; never inherit an active turn.
            self.window.turn = None;
            self.home = Some(home);
        }
    }

    pub(super) fn observe(
        &mut self,
        frame: &Value,
        key: &SessionKey,
        owner: &EndpointOwner,
        host: Option<&crate::dsh_host::Host>,
    ) {
        if !matches!(frame["type"].as_str(), Some("snapshot" | "event")) {
            return;
        }
        let now = now_ms();
        let backup = crate::bootstrap::usage_statistics_no_backup();
        let live_home = self
            .home
            .as_ref()
            .filter(|p| directory_identity(&p.path).as_ref() == Some(&p.identity));
        let hosted = match owner {
            EndpointOwner::Hosted {
                runtime_id,
                generation,
            } if host.is_some_and(|h| h.is_generation_live(runtime_id, generation)) => {
                Some((runtime_id, generation))
            }
            _ => None,
        };
        let sample = self.window.inspect(
            frame,
            &key.conversation_id,
            || {
                live_home?;
                hosted?;
                privacy(backup.as_ref()?).ok().map(|p| p.consent())
            },
            now,
        );
        let Some((epoch, event)) = sample else {
            return;
        };
        let Some(home) = live_home else {
            self.window.turn = None;
            return;
        };
        let Some((runtime, generation)) = hosted else {
            self.window.turn = None;
            return;
        };
        let Some(backup) = backup else {
            return;
        };
        if !privacy(&backup).ok().is_some_and(|state| {
            let consent = state.consent();
            consent.generation == epoch && consent.collect_since_ms.is_some()
        }) {
            self.window.turn = None;
            return;
        }
        let Some((source_id, model, occurred_at_ms, sample)) =
            super::measured_usage::dsh_measured_usage(event, true)
        else {
            return;
        };
        // The physical directory identity is independent of executor restarts.
        // Do not use runtime generation or current UI model as identity.
        let fact = Observation {
            scope: NativeScope {
                profile: key.profile.clone(),
                provider: "dsh".into(),
                home: home.identity.clone(),
                instance: None,
                account: None,
                thread: key.conversation_id.clone(),
            },
            consent_generation: epoch,
            source_id,
            runtime: runtime.clone(),
            runtime_generation: generation.clone(),
            occurred_at_ms,
            observed_at_ms: now,
            model,
            sample,
        };
        let _ = record(&backup, fact, now);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;
    #[test]
    fn snapshot_turns_gaps_and_replay_never_become_usage() {
        let mut window = LiveWindow::default();
        let consent = || {
            Some(Consent {
                generation: 2,
                collect_since_ms: Some(100),
            })
        };
        let turn = |seq, typ, time| json!({"type":"event","event":{"type":typ,"seq":seq,"time":time,"data":{"turn":4}}});
        let snap = |header, cursor| {
            json!({"type":"snapshot","header":{"id":header},"cursor":cursor,
            "records":[turn(1,"turn/start",100),turn(2,"assistant/message",102)]})
        };
        assert!(
            window
                .inspect(&snap("other-session", 2), "s", consent, 105)
                .is_none()
        );
        assert!(
            window
                .inspect(&turn(3, "turn/start", 103), "s", consent, 105)
                .is_none()
        );
        assert!(window.inspect(&snap("s", 2), "s", consent, 105).is_none());
        assert!(
            window
                .inspect(&turn(3, "assistant/message", 103), "s", consent, 105)
                .is_none()
        );
        assert!(
            window
                .inspect(&turn(4, "turn/start", 104), "s", consent, 105)
                .is_none()
        );
        let event = turn(5, "assistant/message", 105);
        assert_eq!(window.inspect(&event, "s", consent, 105).unwrap().0, 2);
        assert!(window.inspect(&event, "s", consent, 105).is_none());
        assert!(
            window
                .inspect(&turn(7, "assistant/message", 105), "s", consent, 105)
                .is_none()
        );
        assert!(
            window
                .inspect(&turn(8, "turn/start", 105), "s", consent, 105)
                .is_none()
        );
    }
    #[test]
    fn captures_consent_only_at_a_fresh_turn_and_never_admits_preconsent_work() {
        let mut window = LiveWindow::default();
        let generation = Cell::new(3);
        let consent = || {
            Some(Consent {
                generation: generation.get(),
                collect_since_ms: Some(100),
            })
        };
        window.inspect(
            &json!({"type":"snapshot","header":{"id":"s"},"cursor":0}),
            "s",
            consent,
            120,
        );
        let event = |seq, typ, time| json!({"type":"event","event":{"seq":seq,"type":typ,"time":time,"data":{"turn":1}}});
        window.inspect(&event(1, "turn/start", 99), "s", consent, 120);
        assert!(
            window
                .inspect(&event(2, "assistant/message", 101), "s", consent, 120)
                .is_none()
        );
        window.inspect(&event(3, "turn/end", 102), "s", consent, 120);
        window.inspect(&event(4, "turn/start", 111), "s", consent, 120);
        generation.set(4);
        let measured = event(5, "assistant/message", 119);
        assert_eq!(window.inspect(&measured, "s", consent, 120).unwrap().0, 3);
    }
}
