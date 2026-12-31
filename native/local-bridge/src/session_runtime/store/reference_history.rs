use super::SessionStore;
use crate::session_runtime::types::{SessionKey, SessionSnapshot};
use std::{io, path::Path};

impl SessionStore {
    /// Search exactly one identified local session. Existing live state wins;
    /// cold reads use the canonical persisted path without loading a runtime.
    /// The caller can decode only public text rather than tool payloads.
    pub(crate) fn read_history_for_search<T>(
        &self, key: &SessionKey,
        loaded: impl FnOnce(&SessionSnapshot) -> T,
        cold: impl FnOnce(&Path) -> io::Result<T>,
    ) -> io::Result<Option<T>> {
        {
            let slots = self.inner.read().unwrap_or_else(|err| err.into_inner());
            if let Some(slot) = slots.loaded.get(key) {
                return Ok(Some(loaded(&slot.snapshot)));
            }
        }
        let Some(dir) = self.persist_dir.as_ref() else { return Ok(None); };
        match cold(&super::snapshot_file_path(dir, key)) {
            Ok(result) => Ok(Some(result)),
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(None),
            Err(err) => Err(err),
        }
    }
}


impl SessionStore {
    // The store restores durable snapshots at startup. Use those and live
    // snapshots here without scanning all transcript files on every keystroke.
    pub(crate) fn project_history_candidates<T>(
        &self,
        profile: &str,
        include: impl Fn(&crate::session_runtime::types::SessionKey) -> bool,
        mut project: impl FnMut(&SessionSnapshot) -> Option<T>,
    ) -> Vec<T> {
        let (mut rows, missing_cold) = {
            let slots = self.inner.read().unwrap_or_else(|err| err.into_inner());
            let rows: Vec<T> = slots.loaded.iter()
                .filter(|(key, _)| key.profile == profile && include(key))
                .filter_map(|(_, slot)| project(&slot.snapshot))
                .collect();
            let missing_cold: Vec<_> = slots.cold.keys()
                .filter(|key| key.profile == profile && include(key)).cloned().collect();
            (rows, missing_cold)
        };
        // Usually the existing unified history index already has every cold
        // conversation. Read a body only for a genuinely missing reference
        // candidate, without retaining it or changing native state.
        for key in missing_cold {
            if let Some(row) = self.inspect_snapshot(&key, |snapshot| project(snapshot)).flatten() {
                rows.push(row);
            }
        }
        rows
    }
}
