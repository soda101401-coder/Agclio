//! Meter only the existing Rust-owned follow after an authenticated home proof.
use super::{DshDriver, DshEndpoint, EndpointOwner, MuxHandle, session_owner};
use crate::services::usage_ledger::{
    period_meter::{Consent, NativeSample, NativeScope, Observation},
    period_store::{privacy, record},
};
use crate::session_runtime::types::{SessionKey, now_ms};
use serde_json::{Value, json};
use std::{
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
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
    /// A single optional proof per live follow. Do not wait here: the required
    /// native follow activation and prompt have independent ownership.
    pub(super) fn schedule_usage_home_proof(
        &self, ep: &DshEndpoint, key: &SessionKey, mux: &Arc<MuxHandle>, stream_id: String,
    ) {
        let driver = self.clone();
        let ep = ep.clone();
        let key = key.clone();
        let mux = Arc::downgrade(mux);
        tokio::spawn(async move {
            let proof = tokio::time::timeout(Duration::from_millis(200), driver.prove_usage_home(&ep))
                .await.ok().flatten();
            let Some(mux) = mux.upgrade() else { return; };
            // Same lock order as the native mux event pump and owner changes.
            let _commit = driver.owner_commit.lock().unwrap_or_else(|e| e.into_inner());
            let mut streams = mux.streams.lock().unwrap_or_else(|e| e.into_inner());
            let Some(follow) = streams.get_mut(&stream_id).filter(|f|f.key == key) else { return; };
            let owned = !mux.tx.is_closed() && !*mux.stop.borrow() && key.profile == ep.profile
                && session_owner(&driver.store,&key).as_ref() == Some(&ep.owner)
                && hosted_runtime(&ep.owner,driver.host.as_ref()).is_some();
            follow.usage.finish_proof(proof.filter(|p|owned && directory_identity(&p.path).as_ref()==Some(&p.identity)),&key,&ep.owner,driver.host.as_ref());
        });
    }

    async fn prove_usage_home(&self, ep: &DshEndpoint) -> Option<HomeProof> {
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

/// Only compact native usage receipts are deferred; never copy prompt, tools
/// or transcript while the physical owner is being proved.
struct DeferredSample {
    epoch: u64,
    source_id: String,
    model: Option<String>,
    occurred_at_ms: Option<i64>,
    observed_at_ms: i64,
    sample: NativeSample,
}

impl DeferredSample {
    fn from_event(epoch:u64,event:&Value,observed_at_ms:i64)->Option<Self> {
        let (source_id,model,occurred_at_ms,sample)=super::measured_usage::dsh_measured_usage(event,true)?;
        Some(Self{epoch,source_id,model,occurred_at_ms,observed_at_ms,sample})
    }
}

fn hosted_runtime<'a>(owner:&'a EndpointOwner,host:Option<&crate::dsh_host::Host>)->Option<(&'a String,&'a String)> {
    match owner {
        EndpointOwner::Hosted{runtime_id,generation}
            if host.is_some_and(|h|h.is_generation_live(runtime_id,generation))=>Some((runtime_id,generation)),
        _=>None,
    }
}

fn still_consented(backup:&Path,epoch:u64)->bool {
    privacy(backup).ok().is_some_and(|state| {
        let consent=state.consent();
        consent.generation==epoch && consent.collect_since_ms.is_some()
    })
}

#[derive(Default)]
pub(super) struct FollowUsage {
    home: Option<HomeProof>,
    window: LiveWindow,
    /// Present only for the existing bounded native home-proof attempt.
    deferred: Option<Vec<DeferredSample>>,
}

impl FollowUsage {
    pub(super) fn begin_proof(&mut self)->bool {
        if self.home.is_some() || self.deferred.is_some() { return false; }
        self.deferred=Some(Vec::new());
        true
    }

    fn settle_proof(&mut self,home:Option<HomeProof>)->Vec<DeferredSample> {
        let Some(deferred)=self.deferred.take() else {return Vec::new();};
        if let Some(home)=home {
            // A fresh live turn admitted while our exact proof was pending
            // retains its original consent epoch and cursor; no history replay.
            self.home=Some(home);
            deferred
        } else {
            self.window.turn=None;
            Vec::new()
        }
    }

    fn finish_proof(&mut self,home:Option<HomeProof>,key:&SessionKey,owner:&EndpointOwner,host:Option<&crate::dsh_host::Host>) {
        for sample in self.settle_proof(home) {
            if !self.write_sample(sample,key,owner,host) { self.window.turn=None; }
        }
    }

    fn write_sample(&self,receipt:DeferredSample,key:&SessionKey,owner:&EndpointOwner,host:Option<&crate::dsh_host::Host>)->bool {
        let Some(home)=self.home.as_ref().filter(|p|directory_identity(&p.path).as_ref()==Some(&p.identity)) else{return false;};
        let Some((runtime,generation))=hosted_runtime(owner,host) else{return false;};
        let Some(backup)=crate::bootstrap::usage_statistics_no_backup() else{return false;};
        if !still_consented(&backup,receipt.epoch) {return false;}
        // The original native observation time and stable source ID survive
        // deferred physical proof; never substitute the proof-completion time.
        let fact=Observation {
            scope:NativeScope {
                profile:key.profile.clone(),provider:"dsh".into(),home:home.identity.clone(),
                instance:None,account:None,thread:key.conversation_id.clone(),
            },
            consent_generation:receipt.epoch,source_id:receipt.source_id,
            runtime:runtime.clone(),runtime_generation:generation.clone(),
            occurred_at_ms:receipt.occurred_at_ms,observed_at_ms:receipt.observed_at_ms,
            model:receipt.model,sample:receipt.sample,
        };
        let _=record(&backup,fact,now_ms());
        true
    }

    pub(super) fn observe(
        &mut self,
        frame: &Value,
        key: &SessionKey,
        owner: &EndpointOwner,
        host: Option<&crate::dsh_host::Host>,
    ) {
        if !matches!(frame["type"].as_str(),Some("snapshot"|"event")) { return; }
        let now=now_ms();
        let backup=crate::bootstrap::usage_statistics_no_backup();
        let home=self.home.as_ref();
        let proving=self.deferred.is_some();
        let sample=self.window.inspect(frame,&key.conversation_id,|| {
            // The exact home is checked at the original turn start and again
            // when recording a measured sample, not for every token event.
            hosted_runtime(owner,host)?;
            if !proving && !home.is_some_and(|p|directory_identity(&p.path).as_ref()==Some(&p.identity)) {
                return None;
            }
            privacy(backup.as_ref()?).ok().map(|p|p.consent())
        },now);
        let Some((epoch,event))=sample else{return;};
        let Some(receipt)=DeferredSample::from_event(epoch,event,now) else{return;};
        if self.home.is_some() {
            if !self.write_sample(receipt,key,owner,host) {self.window.turn=None;}
        } else if let Some(deferred)=self.deferred.as_mut() {
            if hosted_runtime(owner,host).is_some() && backup.as_ref().is_some_and(|path|still_consented(path,epoch)) {
                deferred.push(receipt);
            } else {
                self.window.turn=None;
            }
        } else {
            self.window.turn=None;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;
    #[test]
    fn pending_home_proof_keeps_fresh_native_samples_in_order() {
        let mut follow = FollowUsage::default();
        assert!(follow.begin_proof());
        assert!(!follow.begin_proof()); // one in-flight proof for this follow
        let consent = || Some(Consent { generation: 7, collect_since_ms: Some(100) });
        follow.window.inspect(&json!({"type":"snapshot","header":{"id":"s"},"cursor":0}),"s",consent,110);
        follow.window.inspect(&json!({"type":"event","event":{"seq":1,"type":"turn/start","time":111,"data":{"turn":1}}}),"s",consent,111);
        for seq in [2,3] {
            let observed=111+seq;
            let frame=json!({"type":"event","event":{"seq":seq,"type":"assistant/message","time":observed,
                "data":{"turn":1,"step":seq,"usage":{"inputTokens":2,"outputTokens":1}}}});
            let (epoch,event)=follow.window.inspect(&frame,"s",consent,observed).unwrap();
            follow.deferred.as_mut().unwrap().push(DeferredSample::from_event(epoch,event,observed).unwrap());
        }
        let rows=follow.settle_proof(Some(HomeProof{path:PathBuf::from("/not-read-by-this-fixture"),identity:"verified".into()}));
        assert_eq!(rows.iter().map(|row| row.source_id.as_str()).collect::<Vec<_>>(),vec!["dsh:seq:2","dsh:seq:3"]);
        assert_eq!(rows[0].epoch,7);
        assert_eq!(rows[0].observed_at_ms,113);
        assert!(follow.window.turn.is_some()); // the proof is not a new turn
        assert!(!follow.begin_proof());
    }

    #[test]
    fn failed_or_stale_home_proof_never_admits_pending_samples() {
        let mut follow=FollowUsage::default();
        assert!(follow.begin_proof());
        follow.window.turn=Some((1,7,111));
        let event=json!({"seq":2,"type":"assistant/message","time":112,
            "data":{"turn":1,"step":1,"usage":{"inputTokens":2,"outputTokens":1}}});
        follow.deferred.as_mut().unwrap().push(DeferredSample::from_event(7,&event,113).unwrap());
        assert!(follow.settle_proof(None).is_empty());
        assert!(follow.window.turn.is_none());
        assert!(follow.begin_proof());
    }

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
