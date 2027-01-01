//! The existing atomic snapshot remains the sole persisted session state.
//! Its tiny optional first-field header avoids decoding cold transcripts at
//! startup. Old JSON keeps working; no bulk migration or secondary files.
use super::{canonical_runtime_id, snapshot_file_path, SessionStore};
use crate::session_runtime::{run_directory, types::{RunPhase, RunState, SessionKey, SessionSnapshot}};
use serde::{Deserialize, Serialize, de::{self, DeserializeSeed, IgnoredAny, MapAccess, Visitor}};
use serde_json::Value;
use std::{fmt, fs::File, io::{self, BufReader, Read, Write}, path::Path};

const HEADER_VERSION: u32 = 1;
const MAX_HEADER_BYTES: u64 = 32 * 1024;

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct RecoveryHeader {
    version: u32,
    pub(super) key: SessionKey,
    pub(super) revision: u64,
    updated_at_ms: i64,
    run_state: RunState,
    runtime_id: Option<String>,
    archived: bool,
    facts: Value,
    // Recovery of previous live work must use the real full native snapshot, not
    // a directory row synthesized from a stale epoch.
    pub(super) requires_full_recovery: bool,
}

pub(super) fn evidence_requires_recovery(snapshot: &SessionSnapshot) -> bool {
    let ext = &snapshot.native_ext;
    // Canonical queued_count may be projected from the native raw queue. Older
    // snapshots and provider-specific queue shapes still get a real restore.
    let queue_evidence = ["codexQueue", "queuedMessages", "dshQueue", "inbox", "agyQueuedSlots"]
        .iter().any(|key| match &ext[*key] {
            Value::Array(items) => !items.is_empty(),
            Value::Object(items) => !items.is_empty(),
            _ => false,
        });
    SessionStore::snapshot_has_active_work(snapshot)
        || queue_evidence || ext["compacting"] == true
        || ext["voiceWorker"].is_object()
        || snapshot.messages.iter().any(|message| message.streaming)
}

impl RecoveryHeader {
    pub(super) fn from_snapshot(snapshot: &SessionSnapshot) -> Self {
        let requires_full_recovery = evidence_requires_recovery(snapshot);
        // Recovery candidates require the full actual body anyway, so their
        // prefix need not duplicate large approval or terminal metadata.
        let facts = if requires_full_recovery { Value::Null }
            else { run_directory::observation_without_voice(snapshot).native_ext };
        Self {
            version: HEADER_VERSION,
            key: snapshot.key.clone(),
            revision: snapshot.revision,
            updated_at_ms: snapshot.updated_at_ms,
            run_state: snapshot.run_state.clone(),
            // These are exactly the facts sync_canonical_meta restores, rather
            // than trusting a stale projected canonical metadata value.
            runtime_id: canonical_runtime_id(snapshot.key.provider, &snapshot.native_ext),
            archived: snapshot.native_ext["archived"].as_bool().unwrap_or(false),
            facts,
            requires_full_recovery,
        }
    }

    pub(super) fn fits_budget(&self) -> bool {
        // Count encoded bytes using a capped sink; never allocate an additional
        // giant encoded header for an unusual native metadata receipt.
        struct Size(u64);
        impl Write for Size {
            fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
                self.0 = self.0.saturating_add(bytes.len() as u64);
                if self.0 > MAX_HEADER_BYTES / 2 { return Err(io::Error::other("header budget")); }
                Ok(bytes.len())
            }
            fn flush(&mut self) -> io::Result<()> { Ok(()) }
        }
        serde_json::to_writer_pretty(Size(0), self).is_ok()
    }

    pub(super) fn valid_for(&self, path: &Path) -> bool {
        self.version == HEADER_VERSION && self.fits_budget()
            && SessionKey::validated(&self.key.profile, self.key.provider, &self.key.conversation_id)
                .is_ok_and(|key| key == self.key)
            && path.parent().is_some_and(|dir| snapshot_file_path(dir, &self.key) == path)
            && (self.requires_full_recovery || matches!(self.run_state.phase, RunPhase::Idle | RunPhase::Error))
    }

    pub(super) fn observation(self, epoch: u64) -> SessionSnapshot {
        debug_assert!(!self.requires_full_recovery);
        let mut row = SessionSnapshot::empty(self.key);
        row.bridge_epoch = epoch;
        row.revision = self.revision;
        row.updated_at_ms = self.updated_at_ms;
        row.run_state = self.run_state;
        row.canonical_meta.runtime_id = self.runtime_id;
        row.canonical_meta.archived = self.archived;
        row.native_ext = self.facts;
        // Recovered directory rows are never evidence of a live old epoch
        // voice operation or an in-flight approval/compaction.
        if let Some(ext) = row.native_ext.as_object_mut() {
            if ext.get("compacting") == Some(&Value::Bool(true)) {
                ext.insert("compacting".to_owned(), Value::Bool(false));
            }
            ext.remove("voiceWorker");
            ext.remove("voiceOperation");
        }
        row
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct DiskSnapshot<'a> {
    recovery_header: RecoveryHeader,
    #[serde(flatten)]
    snapshot: &'a SessionSnapshot,
}

pub(super) fn write_snapshot(path: &Path, snapshot: &SessionSnapshot) -> io::Result<()> {
    let recovery_header = RecoveryHeader::from_snapshot(snapshot);
    // Metadata must remain small. An unusually large receipt falls back to the
    // original snapshot format, never truncate or reject a real receipt.
    if recovery_header.fits_budget() {
        crate::services::storage::write_json_atomic(path, &DiskSnapshot { recovery_header, snapshot })
    } else {
        crate::services::storage::write_json_atomic(path, snapshot)
    }
}

/// Read only the first map member of the normal JSON document. A sentinel
/// deserialize error intentionally ends the prefix read before the full body.
/// Any absent/invalid header falls back to legacy parsing; it is never used as
/// proof of native ownership for a command or as a substitute for the body.
fn first_header(reader: impl Read) -> Option<RecoveryHeader> {
    struct First<'a>(&'a mut Option<RecoveryHeader>);
    impl<'de> DeserializeSeed<'de> for First<'_> {
        type Value = ();
        fn deserialize<D: de::Deserializer<'de>>(self, deserializer: D) -> Result<(), D::Error> {
            deserializer.deserialize_map(self)
        }
    }
    impl<'de> Visitor<'de> for First<'_> {
        type Value = ();
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { f.write_str("session snapshot object") }
        fn visit_map<M: MapAccess<'de>>(self, mut map: M) -> Result<(), M::Error> {
            if map.next_key::<String>()?.as_deref() == Some("recoveryHeader") {
                *self.0 = Some(map.next_value()?);
            }
            Err(de::Error::custom("snapshot header prefix read complete"))
        }
    }
    let mut header = None;
    let mut decoder = serde_json::Deserializer::from_reader(reader.take(MAX_HEADER_BYTES));
    let _ = First(&mut header).deserialize(&mut decoder);
    header
}

// Legacy files have no small header, and their old field ordering puts the
// transcript first. Stream through it without allocating message/tool bodies.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct LegacyHeader {
    key: SessionKey,
    #[serde(default)]
    bridge_epoch: u64,
    revision: u64,
    run_state: RunState,
    updated_at_ms: i64,
    #[serde(default)]
    native_ext: LegacyExt,
    #[serde(default)]
    canonical_meta: LegacyCanonical,
    #[serde(rename = "messages", deserialize_with = "has_streaming_messages")]
    had_streaming: bool,
    #[serde(rename = "configOptions", deserialize_with = "ignore_sequence")]
    _config_options: bool,
    #[serde(rename = "pendingApprovals", deserialize_with = "ignore_sequence")]
    had_approvals: bool,
    #[serde(rename = "contextState")]
    _context_state: crate::session_runtime::types::ContextWindowState,
    #[serde(rename = "usage")]
    _usage: crate::session_runtime::types::UsageSummary,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct LegacyCanonical {
    #[serde(default)]
    queued_count: u32,
    #[serde(default)]
    compacting: bool,
}

#[derive(Default)]
struct LegacyExt(Value);
impl<'de> Deserialize<'de> for LegacyExt {
    fn deserialize<D: de::Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        struct Ext;
        impl<'de> Visitor<'de> for Ext {
            type Value = LegacyExt;
            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { f.write_str("native extension metadata") }
            fn visit_map<M: MapAccess<'de>>(self, mut map: M) -> Result<Self::Value, M::Error> {
                let mut fields = serde_json::Map::new();
                while let Some(key) = map.next_key::<String>()? {
                    if matches!(key.as_str(), "fullyIdle" | "compacting" | "runtimeId" | "executionId"
                        | "openCodeRuntimeId" | "teamTurnReceipt" | "agyHub" | "codexOwner"
                        | "claudeOwner" | "dshOwner" | "openCodeTerminal" | "compaction" | "archived"
                        | "codexQueue" | "queuedMessages" | "dshQueue" | "inbox" | "agyQueuedSlots" | "voiceWorker")
                    {
                        fields.insert(key, map.next_value()?);
                    } else {
                        let _: IgnoredAny = map.next_value()?;
                    }
                }
                Ok(LegacyExt(Value::Object(fields)))
            }
            fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> { Ok(LegacyExt(Value::Null)) }
        }
        deserializer.deserialize_any(Ext)
    }
}

fn has_streaming_messages<'de, D: de::Deserializer<'de>>(d: D) -> Result<bool, D::Error> {
    #[derive(Deserialize)]
    struct MessageHeader {
        #[serde(default)]
        streaming: bool,
    }
    struct Sequence;
    impl<'de> Visitor<'de> for Sequence {
        type Value = bool;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { f.write_str("snapshot messages") }
        fn visit_seq<A: de::SeqAccess<'de>>(self, mut seq: A) -> Result<bool, A::Error> {
            let mut any = false;
            while let Some(message) = seq.next_element::<MessageHeader>()? { any |= message.streaming; }
            Ok(any)
        }
    }
    d.deserialize_seq(Sequence)
}

fn ignore_sequence<'de, D: de::Deserializer<'de>>(d: D) -> Result<bool, D::Error> {
    struct Sequence;
    impl<'de> Visitor<'de> for Sequence {
        type Value = bool;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { f.write_str("snapshot array") }
        fn visit_seq<A: de::SeqAccess<'de>>(self, mut seq: A) -> Result<bool, A::Error> {
            let mut any = false;
            while seq.next_element::<IgnoredAny>()?.is_some() { any = true; }
            Ok(any)
        }
    }
    d.deserialize_seq(Sequence)
}

fn legacy_header(reader: impl Read) -> Option<RecoveryHeader> {
    let old: LegacyHeader = serde_json::from_reader(reader).ok()?;
    let mut snapshot = SessionSnapshot::empty(old.key);
    snapshot.bridge_epoch = old.bridge_epoch;
    snapshot.revision = old.revision;
    snapshot.updated_at_ms = old.updated_at_ms;
    snapshot.run_state = old.run_state;
    snapshot.canonical_meta.queued_count = old.canonical_meta.queued_count;
    snapshot.canonical_meta.compacting = old.canonical_meta.compacting;
    snapshot.native_ext = old.native_ext.0;
    let mut header = RecoveryHeader::from_snapshot(&snapshot);
    header.requires_full_recovery |= old.had_approvals || old.had_streaming;
    Some(header)
}

pub(super) fn read_header(path: &Path) -> Option<RecoveryHeader> {
    if let Some(header) = first_header(BufReader::new(File::open(path).ok()?)) {
        if header.valid_for(path) { return Some(header); }
    }
    // The full decoder is used for active recovery and actual opens. For only
    // legacy directory discovery, validate syntax and metadata while streaming
    // discarded fields, so no historic transcript becomes resident.
    legacy_header(BufReader::new(File::open(path).ok()?)).filter(|header| header.valid_for(path))
}

#[cfg(test)]
#[path = "cold_history_tests.rs"]
mod tests;
