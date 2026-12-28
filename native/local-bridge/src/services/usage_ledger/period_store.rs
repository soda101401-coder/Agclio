//! Device-period view of the existing usage ledger. Only Android supplies this
//! private directory; no default path, network writes, or per-conversation mirror.
use super::{
    USAGE_WRITE_LOCK,
    period_meter::{Consent, Entry, NativeScope, Observation, Outcome, PeriodMeter},
};
use crate::services::storage::write_json_atomic;
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use sha2::{Digest, Sha256};
use std::{
    fs,
    io::{self, BufReader},
    path::{Path, PathBuf},
};

const CONTROL_FILE: &str = "consent.json";
const LEGACY_FILE: &str = "token_usage_stats_v2.json";

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PrivacyState {
    consent: Consent,
    clear_generation: u64,
    last_transition_ms: i64,
    legacy_cleared: bool,
}

impl Default for PrivacyState {
    fn default() -> Self {
        Self {
            consent: Consent {
                generation: 0,
                collect_since_ms: None,
            },
            clear_generation: 0,
            last_transition_ms: 0,
            legacy_cleared: false,
        }
    }
}

impl PrivacyState {
    pub(crate) fn consent(self) -> Consent {
        self.consent
    }
}

/// This is passed by Android exactly once from real prior app settings.
/// It contains neither the checkpoint salt nor the historical JSON.
pub(crate) struct PreviousConsent {
    pub collection_started_at_ms: Option<i64>,
}

#[derive(Clone, Copy, Debug)]
pub(crate) enum PrivacyChange {
    Enable,
    Disable,
    Clear,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PrivacyReceipt {
    pub state: PrivacyState,
    /// Even on physical cleanup failure, the authoritative receipt immediately
    /// excludes the cleared buckets; retry cleanup before claiming disk deletion.
    pub cleanup_pending: bool,
}

fn private_dir(no_backup: &Path) -> io::Result<PathBuf> {
    if !no_backup.is_absolute() {
        return Err(invalid(
            "usage statistics require a canonical App-private path",
        ));
    }
    Ok(no_backup.join("usage_ledger").join("period-v1"))
}

fn profile_key(profile: &str) -> String {
    hex::encode(Sha256::digest(profile.as_bytes()))
}

fn scope_path(dir: &Path, era: u64, scope: &NativeScope) -> io::Result<PathBuf> {
    let key = scope
        .storage_key()
        .ok_or_else(|| invalid("invalid native usage owner"))?;
    Ok(dir.join(format!(
        "scope-{era:016x}-{}-{key}.json",
        profile_key(&scope.profile)
    )))
}

fn invalid(msg: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg)
}
fn malformed(err: serde_json::Error) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, err)
}

fn load<T: DeserializeOwned>(path: &Path) -> io::Result<Option<T>> {
    match fs::File::open(path) {
        Ok(f) => serde_json::from_reader(BufReader::new(f))
            .map(Some)
            .map_err(malformed),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

fn snapshot(dir: &Path) -> io::Result<PrivacyState> {
    Ok(load(&dir.join(CONTROL_FILE))?.unwrap_or_default())
}

fn lock() -> std::sync::MutexGuard<'static, ()> {
    USAGE_WRITE_LOCK
        .lock()
        .unwrap_or_else(|error| error.into_inner())
}

pub(crate) fn privacy(no_backup: &Path) -> io::Result<PrivacyState> {
    let _writer = lock();
    snapshot(&private_dir(no_backup)?)
}

pub(crate) fn migrate_consent(
    no_backup: &Path,
    legacy: PreviousConsent,
    now_ms: i64,
) -> io::Result<PrivacyState> {
    if now_ms <= 0 {
        return Err(invalid("invalid usage time"));
    }
    let _writer = lock();
    let dir = private_dir(no_backup)?;
    let saved = snapshot(&dir)?;
    if saved.consent.generation != 0 {
        return Ok(saved);
    }
    if legacy
        .collection_started_at_ms
        .is_some_and(|s| s <= 0 || s > now_ms)
    {
        return Err(invalid("invalid legacy consent"));
    }
    // Keep the previous enabled/disabled choice, not the previous observation
    // epoch. At cutover none of the earlier native totals are new statistics.
    let next = PrivacyState {
        consent: Consent {
            generation: 1,
            collect_since_ms: legacy.collection_started_at_ms.map(|_| now_ms),
        },
        last_transition_ms: now_ms,
        ..saved
    };
    fs::create_dir_all(&dir)?;
    write_json_atomic(&dir.join(CONTROL_FILE), &next)?;
    Ok(next)
}

pub(crate) fn change_privacy(
    no_backup: &Path,
    expected: u64,
    change: PrivacyChange,
    now_ms: i64,
) -> io::Result<PrivacyReceipt> {
    if now_ms <= 0 {
        return Err(invalid("invalid usage time"));
    }
    let _writer = lock();
    let dir = private_dir(no_backup)?;
    let old = snapshot(&dir)?;
    if old.consent.generation != expected {
        return Err(io::Error::new(
            io::ErrorKind::WouldBlock,
            "usage consent changed; refresh before retrying",
        ));
    }
    let enabled = old.consent.collect_since_ms.is_some();
    let next_enabled = match change {
        PrivacyChange::Enable => true,
        PrivacyChange::Disable => false,
        PrivacyChange::Clear => enabled,
    };
    let clear = matches!(change, PrivacyChange::Clear);
    if enabled == next_enabled && !clear && old.consent.generation > 0 {
        return Ok(PrivacyReceipt {
            state: old,
            cleanup_pending: false,
        });
    }
    let time = now_ms.max(
        old.last_transition_ms
            .checked_add(1)
            .ok_or_else(|| invalid("usage clock overflow"))?,
    );
    let consent = old
        .consent
        .rotate(next_enabled, time)
        .ok_or_else(|| invalid("usage consent generation exhausted"))?;
    let next = PrivacyState {
        consent,
        clear_generation: if clear {
            consent.generation
        } else {
            old.clear_generation
        },
        last_transition_ms: time,
        legacy_cleared: clear || old.legacy_cleared,
    };
    fs::create_dir_all(&dir)?;
    // Logical deletion commits once, before any physical cleanup. The query and
    // append paths both fence every record older than this clear generation.
    write_json_atomic(&dir.join(CONTROL_FILE), &next)?;
    let cleanup_pending = clear && prune_cleared(no_backup, &dir, next).is_err();
    Ok(PrivacyReceipt {
        state: next,
        cleanup_pending,
    })
}

pub(crate) fn retry_clear_cleanup(no_backup: &Path) -> io::Result<()> {
    let _writer = lock();
    let dir = private_dir(no_backup)?;
    let state = snapshot(&dir)?;
    prune_cleared(no_backup, &dir, state)
}

fn disk_meters(dir: &Path, current: Option<(u64, &str)>) -> io::Result<Vec<(PathBuf, u64)>> {
    let entries = match fs::read_dir(dir) {
        Ok(r) => r,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => return Err(e),
    };
    let selected = current.map(|(era, profile)| (era, profile_key(profile)));
    let mut paths = Vec::new();
    for entry in entries {
        let entry = entry?;
        let name = entry.file_name();
        let Some(inner) = name
            .to_str()
            .and_then(|s| s.strip_prefix("scope-"))
            .and_then(|s| s.strip_suffix(".json"))
        else {
            continue;
        };
        let mut parts = inner.split('-');
        let Some((era, profile, key)) = parts
            .next()
            .zip(parts.next())
            .zip(parts.next())
            .map(|((a, b), c)| (a, b, c))
        else {
            continue;
        };
        if parts.next().is_some()
            || era.len() != 16
            || profile.len() != 64
            || key.len() != 64
            || !profile
                .bytes()
                .chain(key.bytes())
                .all(|n| n.is_ascii_hexdigit())
        {
            continue;
        }
        let Ok(era) = u64::from_str_radix(era, 16) else {
            continue;
        };
        if selected
            .as_ref()
            .is_some_and(|(x, h)| *x != era || h != profile)
        {
            continue;
        }
        if !entry.file_type()?.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "unexpected usage object type",
            ));
        }
        paths.push((entry.path(), era));
    }
    paths.sort();
    Ok(paths)
}

fn prune_cleared(no_backup: &Path, dir: &Path, state: PrivacyState) -> io::Result<()> {
    if state.clear_generation == 0 {
        return Ok(());
    }
    for (path, era) in disk_meters(dir, None)? {
        if era < state.clear_generation {
            fs::remove_file(path)?;
        }
    }
    if state.legacy_cleared {
        for name in [
            LEGACY_FILE.to_owned(),
            format!("{LEGACY_FILE}.bak"),
            format!("{LEGACY_FILE}.new"),
        ] {
            match fs::remove_file(no_backup.join(name)) {
                Ok(()) => {}
                Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                Err(e) => return Err(e),
            }
        }
    }
    Ok(())
}

#[derive(Deserialize, Serialize)]
struct StoredMeter {
    era: u64,
    meter: PeriodMeter,
}

/// No HTTP/client ingestion route. Only verified hosted native-event producers
/// may call this. They must stamp the active consent when accepting the turn or
/// native transaction and reject old runtime generations before arriving here.
pub(crate) fn record(no_backup: &Path, fact: Observation, now_ms: i64) -> io::Result<Outcome> {
    let _writer = lock();
    let dir = private_dir(no_backup)?;
    let state = snapshot(&dir)?;
    if state.consent.collect_since_ms.is_none()
        || state.consent.generation != fact.consent_generation
    {
        return Ok(Outcome::Declined);
    }
    let path = scope_path(&dir, state.clear_generation, &fact.scope)?;
    let mut meter = match load::<StoredMeter>(&path)? {
        Some(saved) if saved.meter.scope != fact.scope => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "usage owner mismatch",
            ));
        }
        Some(saved) if saved.era == state.clear_generation => saved.meter,
        _ => PeriodMeter::new(fact.scope.clone(), state.consent.generation),
    };
    let outcome = meter.observe(state.consent, fact, now_ms);
    if matches!(outcome, Outcome::Baseline | Outcome::Recorded) {
        write_json_atomic(
            &path,
            &StoredMeter {
                era: state.clear_generation,
                meter,
            },
        )?;
    }
    Ok(outcome)
}

/// Half-open local period bounds are converted to Unix time by the presenter's
/// calendar. Return only the explicitly chosen profile, not legacy unowned data.
/// The production query should group/project these bounded measurements; never
/// send raw source IDs, native home IDs, or opaque account keys to a UI.
pub(crate) fn visit_period(
    no_backup: &Path,
    profile: &str,
    start_ms: i64,
    end_ms: i64,
    mut visit: impl FnMut(&NativeScope, &Entry),
) -> io::Result<()> {
    if start_ms < 0 || end_ms <= start_ms || end_ms - start_ms > 401 * 24 * 60 * 60 * 1000 {
        return Err(invalid("invalid usage period"));
    }
    let _writer = lock();
    let dir = private_dir(no_backup)?;
    let state = snapshot(&dir)?;
    for (path, _) in disk_meters(&dir, Some((state.clear_generation, profile)))? {
        let Some(saved) = load::<StoredMeter>(&path)? else {
            continue;
        };
        if saved.era != state.clear_generation || saved.meter.scope.profile != profile {
            continue;
        }
        if scope_path(&dir, state.clear_generation, &saved.meter.scope)? != path {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "usage owner mismatch",
            ));
        }
        for entry in saved.meter.range(start_ms, end_ms) {
            visit(&saved.meter.scope, entry);
        }
    }
    Ok(())
}

#[derive(Debug, Deserialize, Serialize)]
pub(crate) struct LegacyBucket {
    d: String,
    h: u8,
    e: String,
    m: String,
    i: u64,
    o: u64,
    r: u64,
    cr: u64,
    cw: u64,
    n: u64,
    c: f64,
}

impl LegacyBucket {
    pub(crate) fn day(&self) -> &str {
        &self.d
    }

    pub(crate) fn apply_pricing(
        &mut self,
        pricing: &crate::services::pricing_catalog::ModelPricingSnapshot,
    ) {
        if self.c > 0.0
            || (self.i == 0 && self.o == 0 && self.r == 0 && self.cr == 0 && self.cw == 0)
        {
            return;
        }
        if let Some(est) = pricing.estimate_cost_usd(
            &self.e, Some(self.m.as_str()), self.i, self.o, self.r, self.cr, self.cw,
        ) {
            if est.is_finite() && est > 0.0 {
                self.c = est;
            }
        }
    }
}

#[derive(Deserialize)]
struct LegacyLedger {
    version: u32,
    buckets: Vec<LegacyBucket>,
}

/// Read-only bridge for the prior device-wide, timezone-naive history. It has
/// no trustworthy profile/model/account/price provenance for new statistics.
/// Kotlin AtomicFile backup takes precedence until the last legacy writer is stopped.
pub(crate) fn legacy_history_available(no_backup: &Path) -> io::Result<bool> {
    let _writer = lock();
    let dir = private_dir(no_backup)?;
    if snapshot(&dir)?.legacy_cleared {
        return Ok(false);
    }
    for path in [
        no_backup.join(format!("{LEGACY_FILE}.bak")),
        no_backup.join(LEGACY_FILE),
    ] {
        match fs::symlink_metadata(path) {
            Ok(meta) if meta.is_file() && meta.len() > 0 => return Ok(true),
            Ok(_) => {}
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
    }
    Ok(false)
}

pub(crate) fn legacy_history(no_backup: &Path) -> io::Result<Vec<LegacyBucket>> {
    let _writer = lock();
    let dir = private_dir(no_backup)?;
    if snapshot(&dir)?.legacy_cleared {
        return Ok(Vec::new());
    }
    let saved: Option<LegacyLedger> = load(&no_backup.join(format!("{LEGACY_FILE}.bak")))?
        .map_or_else(|| load(&no_backup.join(LEGACY_FILE)), |r| Ok(Some(r)))?;
    match saved {
        None => Ok(Vec::new()),
        Some(old) if old.version == 2 => Ok(old.buckets),
        Some(_) => Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "unrecognized legacy usage file; left untouched",
        )),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::usage_ledger::period_meter::{NativeSample, TokenCounters};

    fn note(profile: &str, epoch: u64, at: i64) -> Observation {
        Observation {
            scope: NativeScope {
                profile: profile.into(),
                provider: "claude".into(),
                home: "bound-native-home".into(),
                instance: None,
                account: None,
                thread: "native-thread".into(),
            },
            source_id: "native-result-one".into(),
            runtime: "fixture-runtime".into(),
            runtime_generation: "a".into(),
            consent_generation: epoch,
            occurred_at_ms: None,
            observed_at_ms: at,
            model: None,
            sample: NativeSample::Transaction {
                tokens: TokenCounters {
                    gross_input: Some(13),
                    ..Default::default()
                },
                requests: None,
                money: None,
            },
        }
    }
    fn count(path: &Path, profile: &str) -> usize {
        let mut count = 0;
        visit_period(path, profile, 0, 100, |_, _| count += 1).unwrap();
        count
    }

    #[test]
    fn unopened_ui_background_receipts_persist_and_become_profile_scoped() {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path();
        assert_eq!(
            record(path, note("a", 0, 15), 15).unwrap(),
            Outcome::Declined
        );
        assert!(!private_dir(path).unwrap().exists());
        let state = migrate_consent(
            path,
            PreviousConsent {
                collection_started_at_ms: Some(1),
            },
            17,
        )
        .unwrap();
        assert_eq!(state.consent().collect_since_ms, Some(17));
        let epoch = state.consent().generation;
        assert_eq!(
            record(path, note("a", epoch, 18), 18).unwrap(),
            Outcome::Recorded
        );
        assert_eq!(
            record(path, note("a", epoch, 19), 19).unwrap(),
            Outcome::Duplicate
        );
        assert_eq!(
            record(path, note("b", epoch, 19), 19).unwrap(),
            Outcome::Recorded
        );
        assert_eq!(count(path, "a"), 1);
        assert_eq!(count(path, "b"), 1);
        assert_eq!(count(path, "c"), 0);
    }

    #[test]
    fn first_consent_seed_never_reenables_and_disable_does_not_delete() {
        let d = tempfile::tempdir().unwrap();
        let path = d.path();
        let state = migrate_consent(
            path,
            PreviousConsent {
                collection_started_at_ms: Some(1),
            },
            10,
        )
        .unwrap();
        let epoch = state.consent().generation;
        record(path, note("a", epoch, 13), 13).unwrap();
        let disabled = change_privacy(path, epoch, PrivacyChange::Disable, 20)
            .unwrap()
            .state;
        assert_eq!(
            migrate_consent(
                path,
                PreviousConsent {
                    collection_started_at_ms: Some(1)
                },
                21
            )
            .unwrap(),
            disabled
        );
        assert_eq!(count(path, "a"), 1);
        assert_eq!(
            record(path, note("a", epoch, 22), 22).unwrap(),
            Outcome::Declined
        );
        assert_eq!(
            change_privacy(path, epoch, PrivacyChange::Enable, 22)
                .unwrap_err()
                .kind(),
            io::ErrorKind::WouldBlock
        );
        let current = change_privacy(
            path,
            disabled.consent().generation,
            PrivacyChange::Enable,
            23,
        )
        .unwrap()
        .state;
        let mut duplicate = note("a", current.consent().generation, 25);
        duplicate.occurred_at_ms = Some(20);
        assert_eq!(record(path, duplicate, 25).unwrap(), Outcome::Declined);
        assert_eq!(count(path, "a"), 1);
    }

    #[test]
    fn legacy_history_is_never_added_to_current_stats_and_clear_cleans_disk() {
        let d = tempfile::tempdir().unwrap();
        let path = d.path();
        fs::write(path.join(LEGACY_FILE), br#"{"version":2,"buckets":[{"d":"2026-12-25","h":7,"e":"codex","m":"unknown","i":10,"o":2,"r":0,"cr":0,"cw":0,"n":1,"c":0.0}],"checkpoints":{"unused":{}}}"#).unwrap();
        let state = migrate_consent(
            path,
            PreviousConsent {
                collection_started_at_ms: None,
            },
            10,
        )
        .unwrap();
        assert_eq!(legacy_history(path).unwrap().len(), 1);
        assert_eq!(count(path, "a"), 0);
        assert!(path.join(LEGACY_FILE).is_file());
        let result =
            change_privacy(path, state.consent().generation, PrivacyChange::Clear, 21).unwrap();
        assert!(result.state.legacy_cleared);
        assert!(!result.cleanup_pending);
        assert_eq!(legacy_history(path).unwrap().len(), 0);
        assert!(!path.join(LEGACY_FILE).exists());
    }

    #[test]
    fn failed_physical_clear_still_fences_old_rows_and_refuses_false_cleanup_claim() {
        let d = tempfile::tempdir().unwrap();
        let path = d.path();
        let state = migrate_consent(
            path,
            PreviousConsent {
                collection_started_at_ms: Some(1),
            },
            10,
        )
        .unwrap();
        let old = note("a", state.consent().generation, 15);
        record(path, old, 15).unwrap();
        fs::create_dir(path.join(format!("{LEGACY_FILE}.bak"))).unwrap();
        let clear =
            change_privacy(path, state.consent().generation, PrivacyChange::Clear, 20).unwrap();
        assert!(clear.cleanup_pending);
        assert_eq!(count(path, "a"), 0);
        assert!(legacy_history(path).unwrap().is_empty());
        assert_eq!(
            record(path, note("a", state.consent().generation, 23), 23).unwrap(),
            Outcome::Declined
        );
        fs::remove_dir(path.join(format!("{LEGACY_FILE}.bak"))).unwrap();
        retry_clear_cleanup(path).unwrap();
    }
    #[test]
    fn stale_corrupt_scope_can_be_cleared_and_other_profile_query_never_reads_it() {
        let d = tempfile::tempdir().unwrap();
        let path = d.path();
        let state = migrate_consent(
            path,
            PreviousConsent {
                collection_started_at_ms: Some(1),
            },
            10,
        )
        .unwrap();
        let a = note("a", state.consent().generation, 15);
        let b = note("b", state.consent().generation, 16);
        let corrupt = scope_path(&private_dir(path).unwrap(), 0, &a.scope).unwrap();
        record(path, a, 15).unwrap();
        record(path, b, 16).unwrap();
        fs::write(&corrupt, b"broken-json").unwrap();
        assert_eq!(count(path, "b"), 1);
        let clear =
            change_privacy(path, state.consent().generation, PrivacyChange::Clear, 20).unwrap();
        assert!(!clear.cleanup_pending);
        assert_eq!(count(path, "a"), 0);
        assert!(!corrupt.exists());
    }
}
