//! Dedicated single-writer persistence actor for `SessionStore`.
//!
//! Moves SQLite checkpoint encoding, SQLite commits, and secondary `SessionSync`
//! writes off Tokio worker threads onto a single background writer thread with:
//! - Latest-Revision-Wins coalescing per `SessionKey`
//! - Per-profile multi-session `BEGIN IMMEDIATE ... COMMIT` batching
//! - Synchronous Flush / Replace / Remove barriers so eviction, deletion, and
//!   graceful shutdown preserve 100% of durability and ordering invariants.

use super::{
    snapshot_backend, sqlite_rows, SessionIndex,
};
use crate::session_runtime::{
    sync::{ProjectionDirty, SessionSync},
    types::{now_ms, SessionKey},
};
use std::{
    collections::{BTreeMap, BTreeSet, HashSet},
    hash::{DefaultHasher, Hash, Hasher},
    io,
    path::{Path, PathBuf},
    sync::{
        mpsc::{self, Receiver, Sender, SyncSender, TryRecvError},
        Arc, Mutex, MutexGuard, RwLock,
    },
    thread,
};
use tokio::sync::watch;

const MAX_DRAIN_PER_BATCH: usize = 64;

pub(super) struct PersistContext {
    pub(super) inner: Arc<RwLock<SessionIndex>>,
    pub(super) persist_dir: PathBuf,
    pub(super) persistence_shards: Arc<Vec<Mutex<()>>>,
    pub(super) sync: Option<SessionSync>,
    pub(super) run_changes: watch::Sender<u64>,
}

impl PersistContext {
    fn home_dir(&self) -> &Path {
        self.persist_dir
            .parent()
            .and_then(Path::parent)
            .expect("session runtime directory layout")
    }

    fn shard_index(&self, key: &SessionKey) -> usize {
        let mut hasher = DefaultHasher::new();
        key.hash(&mut hasher);
        (hasher.finish() as usize) % self.persistence_shards.len()
    }

    fn lock_shard(&self, key: &SessionKey) -> MutexGuard<'_, ()> {
        let idx = self.shard_index(key);
        self.persistence_shards[idx]
            .lock()
            .unwrap_or_else(|e| e.into_inner())
    }

    fn lock_shards_ordered(&self, keys: &[SessionKey]) -> Vec<MutexGuard<'_, ()>> {
        let indices: BTreeSet<usize> = keys.iter().map(|k| self.shard_index(k)).collect();
        indices
            .into_iter()
            .map(|idx| {
                self.persistence_shards[idx]
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
            })
            .collect()
    }

    fn signal_run_change(&self) {
        self.run_changes.send_modify(|r| *r = r.wrapping_add(1));
    }

    fn retry_projection(&self, key: &SessionKey, failed: ProjectionDirty) {
        if failed.history || failed.usage {
            if let Some(slot) = self
                .inner
                .write()
                .unwrap_or_else(|e| e.into_inner())
                .loaded
                .get_mut(key)
            {
                slot.projection_dirty.merge(failed);
            }
        }
    }

    /// Persist a single key's checkpoint assuming its persistence shard is held.
    fn persist_single_locked(&self, key: &SessionKey) -> bool {
        let (checkpoint, dirty, ready) = {
            let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
            let Some(slot) = guard.loaded.get_mut(key) else {
                return false;
            };
            if slot.snapshot.revision <= slot.durable_revision {
                return false;
            }
            let dirty = std::mem::take(&mut slot.storage_dirty);
            let expected = slot.has_durable_snapshot.then_some(slot.durable_revision);
            match sqlite_rows::Checkpoint::capture(&slot.snapshot, expected, &dirty) {
                Ok(batch) => (batch, dirty, slot.sqlite_ready),
                Err(e) => {
                    slot.storage_dirty.merge(dirty);
                    eprintln!("runtime checkpoint capture failed: {e}");
                    return false;
                }
            }
        };
        let result = snapshot_backend::persist(&self.persist_dir, &checkpoint, ready);
        let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
        let Some(slot) = guard.loaded.get_mut(key) else {
            return false;
        };
        match result {
            Ok(()) => {
                slot.durable_revision = checkpoint.revision;
                slot.has_durable_snapshot = true;
                slot.sqlite_ready = true;
                if slot.snapshot.revision == checkpoint.revision {
                    slot.unpersisted_stream_bytes = 0;
                    slot.last_persist_ms = now_ms();
                }
                true
            }
            Err(error) => {
                slot.storage_dirty.merge(dirty);
                eprintln!(
                    "[session_runtime] failed to persist snapshot for {}:{}: {}",
                    key.provider, key.conversation_id, error
                );
                false
            }
        }
    }

    /// Run coalesced secondary `SessionSync` for `key` if `sync_pending` is set.
    fn sync_pending_for_key(&self, key: &SessionKey, force_snapshot_replace_empty: Option<bool>) {
        let Some(sync) = &self.sync else {
            // Still clear pending flags if sync is disabled.
            if let Some(slot) = self
                .inner
                .write()
                .unwrap_or_else(|e| e.into_inner())
                .loaded
                .get_mut(key)
            {
                slot.sync_pending = false;
                slot.sync_scan_receipts = false;
            }
            return;
        };
        let work = {
            let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
            let Some(slot) = guard.loaded.get_mut(key) else {
                return;
            };
            if let Some(replace_empty) = force_snapshot_replace_empty {
                slot.sync_pending = false;
                slot.sync_scan_receipts = false;
                slot.projection_dirty = ProjectionDirty::default();
                Some((slot.snapshot.clone(), ProjectionDirty::ALL, true, Some(replace_empty)))
            } else if slot.sync_pending {
                slot.sync_pending = false;
                let scan_receipts = std::mem::take(&mut slot.sync_scan_receipts);
                let dirty = std::mem::take(&mut slot.projection_dirty);
                Some((slot.snapshot.clone(), dirty, scan_receipts, None))
            } else {
                None
            }
        };
        if let Some((snap, dirty, scan_receipts, replace_empty)) = work {
            let failed = match replace_empty {
                Some(re) => sync.sync_snapshot(&snap, re),
                None => sync.sync_coalesced(&snap, dirty, scan_receipts),
            };
            self.retry_projection(key, failed);
        }
    }

    /// Flush a batch of deduplicated keys, grouping ready sessions by profile
    /// into one SQLite `BEGIN IMMEDIATE ... COMMIT` transaction per profile.
    fn flush_batch(&self, keys: Vec<SessionKey>) -> usize {
        if keys.is_empty() {
            return 0;
        }
        if keys.len() == 1 {
            let key = &keys[0];
            let _shard = self.lock_shard(key);
            let persisted = self.persist_single_locked(key);
            self.sync_pending_for_key(key, None);
            return usize::from(persisted);
        }

        let mut by_profile: BTreeMap<PathBuf, Vec<SessionKey>> = BTreeMap::new();
        let mut fallback: Vec<SessionKey> = Vec::new();
        for key in keys {
            match sqlite_rows::profile_root(self.home_dir(), &key) {
                Ok(root) => by_profile.entry(root).or_default().push(key),
                Err(_) => fallback.push(key),
            }
        }

        let mut flushed = 0usize;
        for (root, group) in by_profile {
            if group.len() == 1 {
                let key = &group[0];
                let _shard = self.lock_shard(key);
                if self.persist_single_locked(key) {
                    flushed += 1;
                }
                self.sync_pending_for_key(key, None);
                continue;
            }

            let _shards = self.lock_shards_ordered(&group);
            let mut ready_items: Vec<(SessionKey, sqlite_rows::Checkpoint, sqlite_rows::Dirty)> =
                Vec::with_capacity(group.len());
            let mut single_items: Vec<SessionKey> = Vec::new();

            {
                let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
                for key in &group {
                    let Some(slot) = guard.loaded.get_mut(key) else {
                        continue;
                    };
                    if slot.snapshot.revision <= slot.durable_revision {
                        continue;
                    }
                    if !slot.sqlite_ready {
                        single_items.push(key.clone());
                        continue;
                    }
                    let dirty = std::mem::take(&mut slot.storage_dirty);
                    let expected = slot.has_durable_snapshot.then_some(slot.durable_revision);
                    match sqlite_rows::Checkpoint::capture(&slot.snapshot, expected, &dirty) {
                        Ok(batch) => ready_items.push((key.clone(), batch, dirty)),
                        Err(e) => {
                            slot.storage_dirty.merge(dirty);
                            eprintln!("runtime checkpoint capture failed: {e}");
                        }
                    }
                }
            }

            if ready_items.len() > 1 {
                let refs: Vec<&sqlite_rows::Checkpoint> =
                    ready_items.iter().map(|(_, b, _)| b).collect();
                match snapshot_backend::persist_ready_batch(&root, &refs) {
                    Ok(()) => {
                        let now = now_ms();
                        let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
                        for (key, checkpoint, _) in ready_items {
                            if let Some(slot) = guard.loaded.get_mut(&key) {
                                slot.durable_revision = checkpoint.revision;
                                slot.has_durable_snapshot = true;
                                slot.sqlite_ready = true;
                                if slot.snapshot.revision == checkpoint.revision {
                                    slot.unpersisted_stream_bytes = 0;
                                    slot.last_persist_ms = now;
                                }
                                flushed += 1;
                            }
                        }
                    }
                    Err(_) => {
                        // Fall back to per-session commit so one failing session
                        // cannot poison unrelated healthy sessions in the batch.
                        for (key, checkpoint, dirty) in ready_items {
                            let res =
                                snapshot_backend::persist(&self.persist_dir, &checkpoint, true);
                            let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
                            if let Some(slot) = guard.loaded.get_mut(&key) {
                                match res {
                                    Ok(()) => {
                                        slot.durable_revision = checkpoint.revision;
                                        slot.has_durable_snapshot = true;
                                        slot.sqlite_ready = true;
                                        if slot.snapshot.revision == checkpoint.revision {
                                            slot.unpersisted_stream_bytes = 0;
                                            slot.last_persist_ms = now_ms();
                                        }
                                        flushed += 1;
                                    }
                                    Err(error) => {
                                        slot.storage_dirty.merge(dirty);
                                        eprintln!(
                                            "[session_runtime] failed to persist snapshot for {}:{}: {}",
                                            key.provider, key.conversation_id, error
                                        );
                                    }
                                }
                            }
                        }
                    }
                }
            } else if let Some((key, checkpoint, dirty)) = ready_items.into_iter().next() {
                let res = snapshot_backend::persist(&self.persist_dir, &checkpoint, true);
                let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
                if let Some(slot) = guard.loaded.get_mut(&key) {
                    match res {
                        Ok(()) => {
                            slot.durable_revision = checkpoint.revision;
                            slot.has_durable_snapshot = true;
                            slot.sqlite_ready = true;
                            if slot.snapshot.revision == checkpoint.revision {
                                slot.unpersisted_stream_bytes = 0;
                                slot.last_persist_ms = now_ms();
                            }
                            flushed += 1;
                        }
                        Err(error) => {
                            slot.storage_dirty.merge(dirty);
                            eprintln!(
                                "[session_runtime] failed to persist snapshot for {}:{}: {}",
                                key.provider, key.conversation_id, error
                            );
                        }
                    }
                }
            }

            for key in single_items {
                if self.persist_single_locked(&key) {
                    flushed += 1;
                }
            }
            for key in &group {
                self.sync_pending_for_key(key, None);
            }
        }

        for key in fallback {
            let _shard = self.lock_shard(&key);
            if self.persist_single_locked(&key) {
                flushed += 1;
            }
            self.sync_pending_for_key(&key, None);
        }

        flushed
    }

    fn flush_all_dirty(&self) -> usize {
        let dirty_keys: Vec<SessionKey> = {
            let guard = self.inner.read().unwrap_or_else(|e| e.into_inner());
            guard
                .loaded
                .iter()
                .filter(|(_, slot)| {
                    slot.snapshot.revision > slot.durable_revision
                        || slot.unpersisted_stream_bytes > 0
                        || slot.sync_pending
                })
                .map(|(k, _)| k.clone())
                .collect()
        };
        self.flush_batch(dirty_keys)
    }

    fn remove_session_blocking(&self, key: &SessionKey) -> io::Result<()> {
        let _shard = self.lock_shard(key);
        {
            let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
            snapshot_backend::remove(&self.persist_dir, key)?;
            let had_loaded = guard.loaded.remove(key).is_some();
            let had_cold = guard.cold.remove(key).is_some();
            if had_loaded || had_cold {
                self.signal_run_change();
            }
        }
        if let Some(sync) = &self.sync {
            sync.sync_delete(key)?;
        }
        Ok(())
    }
}

enum PersistCmd {
    Enqueue(SessionKey),
    FlushKey {
        key: SessionKey,
        sync_replace_empty: Option<bool>,
        reply: SyncSender<bool>,
    },
    FlushAll {
        reply: SyncSender<usize>,
    },
    Remove {
        key: SessionKey,
        reply: SyncSender<io::Result<()>>,
    },
    Shutdown,
}

pub(super) struct PersistActor {
    tx: Sender<PersistCmd>,
    thread: Mutex<Option<thread::JoinHandle<()>>>,
}

impl PersistActor {
    pub(super) fn spawn(ctx: PersistContext) -> Self {
        let (tx, rx) = mpsc::channel();
        let handle = thread::Builder::new()
            .name("agclio-session-persist".to_owned())
            .spawn(move || run_actor(ctx, rx))
            .expect("spawn session persistence actor");
        Self {
            tx,
            thread: Mutex::new(Some(handle)),
        }
    }

    pub(super) fn enqueue(&self, key: SessionKey) {
        let _ = self.tx.send(PersistCmd::Enqueue(key));
    }

    pub(super) fn flush_key(&self, key: SessionKey, sync_replace_empty: Option<bool>) -> bool {
        let (reply, rx) = mpsc::sync_channel(1);
        if self
            .tx
            .send(PersistCmd::FlushKey {
                key,
                sync_replace_empty,
                reply,
            })
            .is_err()
        {
            return false;
        }
        rx.recv().unwrap_or(false)
    }

    pub(super) fn flush_all(&self) -> usize {
        let (reply, rx) = mpsc::sync_channel(1);
        if self.tx.send(PersistCmd::FlushAll { reply }).is_err() {
            return 0;
        }
        rx.recv().unwrap_or(0)
    }

    pub(super) fn remove_session(&self, key: SessionKey) -> io::Result<()> {
        let (reply, rx) = mpsc::sync_channel(1);
        self.tx
            .send(PersistCmd::Remove { key, reply })
            .map_err(|_| io::Error::new(io::ErrorKind::BrokenPipe, "persistence actor closed"))?;
        rx.recv()
            .map_err(|_| io::Error::new(io::ErrorKind::BrokenPipe, "persistence actor dropped"))?
    }
}

impl Drop for PersistActor {
    fn drop(&mut self) {
        let _ = self.tx.send(PersistCmd::Shutdown);
        if let Some(handle) = self.thread.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = handle.join();
        }
    }
}

fn push_unique(order: &mut Vec<SessionKey>, seen: &mut HashSet<SessionKey>, key: SessionKey) {
    if seen.insert(key.clone()) {
        order.push(key);
    }
}

fn remove_pending(order: &mut Vec<SessionKey>, seen: &mut HashSet<SessionKey>, key: &SessionKey) {
    if seen.remove(key) {
        order.retain(|k| k != key);
    }
}

fn run_actor(ctx: PersistContext, rx: Receiver<PersistCmd>) {
    let mut pending: Vec<SessionKey> = Vec::new();
    let mut seen: HashSet<SessionKey> = HashSet::new();

    loop {
        let first = match rx.recv() {
            Ok(cmd) => cmd,
            Err(_) => {
                if !pending.is_empty() {
                    let batch = std::mem::take(&mut pending);
                    seen.clear();
                    let _ = ctx.flush_batch(batch);
                }
                break;
            }
        };

        let mut shutdown = false;
        let handle_immediate = |cmd: PersistCmd,
                                    pending: &mut Vec<SessionKey>,
                                    seen: &mut HashSet<SessionKey>,
                                    shutdown: &mut bool|
         -> bool {
            match cmd {
                PersistCmd::Enqueue(key) => {
                    push_unique(pending, seen, key);
                    false
                }
                PersistCmd::FlushKey {
                    key,
                    sync_replace_empty,
                    reply,
                } => {
                    remove_pending(pending, seen, &key);
                    let _shard = ctx.lock_shard(&key);
                    let persisted = ctx.persist_single_locked(&key);
                    ctx.sync_pending_for_key(&key, sync_replace_empty);
                    let _ = reply.send(persisted);
                    true
                }
                PersistCmd::FlushAll { reply } => {
                    pending.clear();
                    seen.clear();
                    let flushed = ctx.flush_all_dirty();
                    let _ = reply.send(flushed);
                    true
                }
                PersistCmd::Remove { key, reply } => {
                    remove_pending(pending, seen, &key);
                    let res = ctx.remove_session_blocking(&key);
                    let _ = reply.send(res);
                    true
                }
                PersistCmd::Shutdown => {
                    *shutdown = true;
                    true
                }
            }
        };

        let barrier_hit = handle_immediate(first, &mut pending, &mut seen, &mut shutdown);
        if !barrier_hit {
            for _ in 0..MAX_DRAIN_PER_BATCH {
                match rx.try_recv() {
                    Ok(cmd) => {
                        if handle_immediate(cmd, &mut pending, &mut seen, &mut shutdown) {
                            break;
                        }
                    }
                    Err(TryRecvError::Empty) => break,
                    Err(TryRecvError::Disconnected) => {
                        shutdown = true;
                        break;
                    }
                }
            }
        }

        if !pending.is_empty() {
            let batch = std::mem::take(&mut pending);
            seen.clear();
            let _ = ctx.flush_batch(batch);
        }

        if shutdown {
            break;
        }
    }
}
