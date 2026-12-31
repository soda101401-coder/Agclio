//! Cross-project persistent visual asset memory for `video_studio`.
//!
//! Inspired by `agent-vscreen` (`VScreenKnowledge`) and Agclio's `PhoneAppMemory`:
//! - Identifies each media asset by a cross-path content fingerprint derived from
//!   intrinsic media metadata (`duration_ms`, `width x height`, `fps`, `has_audio`,
//!   `rotation_degrees`, normalized file stem) so re-importing the same clip from
//!   another directory or SAF URI still hits memory.
//! - Automatically persists semantic `ShotCard` understanding whenever `upsert_shots`
//!   writes summaries, tags, framing boxes, or embedded-text annotations.
//! - Automatically injects matched asset knowledge into `get_edit_brief` so the agent
//!   immediately knows which clips are already understood and which are new.

use super::*;
use std::collections::BTreeMap;

const ASSET_MEMORY_FILE: &str = "video_asset_memory.json";
const MAX_ASSET_MEMORY_ENTRIES: usize = 512;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct AssetMemoryStore {
    #[serde(default)]
    entries: BTreeMap<String, AssetMemoryEntry>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct AssetMemoryEntry {
    pub fingerprint: String,
    #[serde(default)]
    pub file_name: String,
    pub duration_ms: u64,
    pub width: u32,
    pub height: u32,
    #[serde(default)]
    pub has_audio: bool,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub hit_count: u32,
    #[serde(default)]
    pub shots: Vec<ShotCard>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct AssetMemoryMatch {
    pub asset_id: String,
    pub fingerprint: String,
    pub file_name: String,
    pub updated_at_ms: i64,
    pub shots: Vec<ShotCard>,
}

/// Normalizes a file name or label into a cross-path stem suitable for fingerprinting.
fn normalize_stem(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let base = trimmed
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or(trimmed);
    let stem = match base.rsplit_once('.') {
        Some((prefix, ext)) if !prefix.is_empty() && ext.len() <= 6 => prefix,
        _ => base,
    };
    stem.chars()
        .filter(|c| c.is_alphanumeric())
        .flat_map(|c| c.to_lowercase())
        .take(48)
        .collect()
}

/// Legacy v1 metadata fingerprint (cross-path, sensitive to file renaming).
pub(super) fn legacy_asset_fingerprint(probe: &MediaProbe, label: Option<&str>) -> String {
    let fps_tenths = if probe.fps.is_finite() && probe.fps > 0.0 {
        (probe.fps * 10.0).round() as u32
    } else {
        0
    };
    let stem = {
        let from_file = normalize_stem(&probe.file_name);
        if !from_file.is_empty() {
            from_file
        } else {
            label.map(normalize_stem).unwrap_or_default()
        }
    };
    format!(
        "v1:{}:{}x{}:{}:{}:{}:{}",
        probe.duration_ms,
        probe.width,
        probe.height,
        fps_tenths,
        u8::from(probe.has_audio),
        probe.rotation_degrees,
        stem,
    )
}

/// Computes the primary fingerprint for an asset.
/// Prefers the rename-proof v2 byte fingerprint (`content_hash` + `file_size_bytes`)
/// when probed by Android `SafMediaProber`, falling back to v1 metadata otherwise.
pub(super) fn asset_fingerprint(probe: &MediaProbe, label: Option<&str>) -> String {
    if let Some(hash) = probe
        .content_hash
        .as_deref()
        .map(str::trim)
        .filter(|h| h.len() >= 16)
    {
        let size = probe.file_size_bytes.unwrap_or(0);
        return format!("v2:hash:{}:{}", hash.to_ascii_lowercase(), size);
    }
    legacy_asset_fingerprint(probe, label)
}

/// Returns true when a `ShotCard` carries human/model semantic understanding rather than
/// raw physical scan telemetry alone.
pub(super) fn has_semantic_understanding(card: &ShotCard) -> bool {
    card.summary
        .as_deref()
        .is_some_and(|s| !s.trim().is_empty())
        || !card.tags.is_empty()
        || card.subject_box.is_some()
        || card.face_box.is_some()
        || card.avoid_rects.as_ref().is_some_and(|r| !r.is_empty())
        || card.has_embedded_text.is_some()
        || card
            .mood
            .as_deref()
            .is_some_and(|m| !m.trim().is_empty())
        || card
            .clip_name
            .as_deref()
            .is_some_and(|n| !n.trim().is_empty())
}

fn memory_path(store_dir: &Path) -> PathBuf {
    store_dir.join(ASSET_MEMORY_FILE)
}

fn load_store_sync(path: &Path) -> AssetMemoryStore {
    let Ok(bytes) = fs::read(path) else {
        return AssetMemoryStore::default();
    };
    serde_json::from_slice(&bytes).unwrap_or_default()
}

fn save_store_sync(path: &Path, store: &AssetMemoryStore) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = path.with_extension("json.tmp");
    let data = serde_json::to_vec_pretty(store)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    fs::write(&tmp, data)?;
    fs::rename(&tmp, path)?;
    Ok(())
}

const SHOT_OVERLAP_TOLERANCE_MS: u64 = 250;

/// Merges `incoming` semantic shot cards into `existing` cards for the same asset so
/// annotating a single new shot never wipes previously learned shots from earlier sessions.
fn merge_shot_cards(mut existing: Vec<ShotCard>, incoming: Vec<ShotCard>) -> Vec<ShotCard> {
    for card in incoming {
        let same_idx = existing.iter().position(|prev| {
            (!card.shot_id.is_empty() && prev.shot_id == card.shot_id)
                || (prev.start_ms.abs_diff(card.start_ms) <= SHOT_OVERLAP_TOLERANCE_MS
                    && prev.end_ms.abs_diff(card.end_ms) <= SHOT_OVERLAP_TOLERANCE_MS)
        });
        if let Some(idx) = same_idx {
            existing[idx] = card;
        } else {
            existing.push(card);
        }
    }
    existing.sort_by(|a, b| {
        a.start_ms
            .cmp(&b.start_ms)
            .then_with(|| a.end_ms.cmp(&b.end_ms))
            .then_with(|| a.shot_id.cmp(&b.shot_id))
    });
    existing
}

/// Upserts an asset memory entry with incremental shot merging and automatic `v1 -> v2`
/// fingerprint migration (removing the stale `v1` key once folded into `v2`).
fn upsert_memory_entry(
    store: &mut AssetMemoryStore,
    fp: String,
    legacy_fp: String,
    mut entry: AssetMemoryEntry,
) {
    let mut base_shots: Vec<ShotCard> = Vec::new();
    let mut base_hits: u32 = 0;

    if legacy_fp != fp {
        if let Some(old_v1) = store.entries.remove(&legacy_fp) {
            base_shots = merge_shot_cards(base_shots, old_v1.shots);
            base_hits = base_hits.saturating_add(old_v1.hit_count);
        }
    }
    if let Some(prev) = store.entries.get(&fp) {
        base_shots = merge_shot_cards(base_shots, prev.shots.clone());
        base_hits = base_hits.saturating_add(prev.hit_count);
    }

    entry.shots = merge_shot_cards(base_shots, entry.shots);
    entry.hit_count = base_hits.saturating_add(1);
    store.entries.insert(fp, entry);
}

fn prune_lru(store: &mut AssetMemoryStore) {
    if store.entries.len() <= MAX_ASSET_MEMORY_ENTRIES {
        return;
    }
    let mut keys_by_age: Vec<(String, i64)> = store
        .entries
        .iter()
        .map(|(k, v)| (k.clone(), v.updated_at_ms))
        .collect();
    keys_by_age.sort_by_key(|(_, ts)| *ts);
    let remove_count = store.entries.len().saturating_sub(MAX_ASSET_MEMORY_ENTRIES);
    for (key, _) in keys_by_age.into_iter().take(remove_count) {
        store.entries.remove(&key);
    }
}

fn probe_for_asset<'a>(
    probe: &'a MediaProbe,
    assets: &'a [MediaAsset],
    asset_id: &str,
) -> Option<(&'a MediaProbe, Option<&'a str>)> {
    if let Some(asset) = assets.iter().find(|a| a.asset_id == asset_id) {
        return Some((&asset.probe, asset.label.as_deref()));
    }
    if asset_id == PRIMARY_ASSET_ID || asset_id.is_empty() {
        return Some((probe, (!probe.file_name.is_empty()).then_some(probe.file_name.as_str())));
    }
    None
}

/// Persists semantic `ShotCard` understanding from a session into the cross-project
/// asset memory store. Best-effort: never fails the caller's edit transaction.
pub(super) async fn record_from_shots(
    state: &VideoStudioState,
    probe: MediaProbe,
    assets: Vec<MediaAsset>,
    shot_cards: Vec<ShotCard>,
) {
    let mut grouped: BTreeMap<String, Vec<ShotCard>> = BTreeMap::new();
    for card in shot_cards {
        if has_semantic_understanding(&card) {
            grouped
                .entry(card.asset_id.clone())
                .or_default()
                .push(card);
        }
    }
    if grouped.is_empty() {
        return;
    }

    let mut updates: Vec<(String, String, AssetMemoryEntry)> = Vec::new();
    let now_ms = chrono::Utc::now().timestamp_millis();
    for (asset_id, shots) in grouped {
        let Some((asset_probe, label)) = probe_for_asset(&probe, &assets, &asset_id) else {
            continue;
        };
        if asset_probe.duration_ms == 0 && asset_probe.width == 0 {
            continue;
        }
        let fp = asset_fingerprint(asset_probe, label);
        let legacy_fp = legacy_asset_fingerprint(asset_probe, label);
        let file_name = if !asset_probe.file_name.is_empty() {
            asset_probe.file_name.clone()
        } else {
            label.unwrap_or(&asset_id).to_owned()
        };
        updates.push((
            fp.clone(),
            legacy_fp,
            AssetMemoryEntry {
                fingerprint: fp,
                file_name,
                duration_ms: asset_probe.duration_ms,
                width: asset_probe.width,
                height: asset_probe.height,
                has_audio: asset_probe.has_audio,
                updated_at_ms: now_ms,
                hit_count: 1,
                shots,
            },
        ));
    }
    if updates.is_empty() {
        return;
    }

    let _guard = state.asset_memory_lock.lock().await;
    let path = memory_path(&state.store_dir);
    let _ = tokio::task::spawn_blocking(move || {
        let mut store = load_store_sync(&path);
        for (fp, legacy_fp, entry) in updates {
            upsert_memory_entry(&mut store, fp, legacy_fp, entry);
        }
        prune_lru(&mut store);
        let _ = save_store_sync(&path, &store);
    })
    .await;
}

/// Looks up saved cross-project visual understanding for every video/image asset in `plan`.
/// Returned `ShotCard`s have their `asset_id` remapped to the current plan's `asset_id`.
pub(super) async fn lookup_for_plan(
    state: &VideoStudioState,
    plan: &EditPlan,
) -> BTreeMap<String, AssetMemoryMatch> {
    let mut targets: Vec<(String, String, String)> = Vec::new();
    let mut seen_ids = std::collections::BTreeSet::new();
    for asset in &plan.assets {
        if matches!(asset.kind, AssetKind::Video | AssetKind::Image)
            && seen_ids.insert(asset.asset_id.clone())
        {
            targets.push((
                asset.asset_id.clone(),
                asset_fingerprint(&asset.probe, asset.label.as_deref()),
                legacy_asset_fingerprint(&asset.probe, asset.label.as_deref()),
            ));
        }
    }
    if seen_ids.insert(PRIMARY_ASSET_ID.to_owned()) && plan.probe.duration_ms > 0 {
        targets.push((
            PRIMARY_ASSET_ID.to_owned(),
            asset_fingerprint(&plan.probe, None),
            legacy_asset_fingerprint(&plan.probe, None),
        ));
    }
    if targets.is_empty() {
        return BTreeMap::new();
    }

    let _guard = state.asset_memory_lock.lock().await;
    let path = memory_path(&state.store_dir);
    tokio::task::spawn_blocking(move || {
        let store = load_store_sync(&path);
        let mut matched = BTreeMap::new();
        for (asset_id, primary_fp, legacy_fp) in targets {
            let (fp, entry) = if let Some(e) = store.entries.get(&primary_fp) {
                (primary_fp, e)
            } else if legacy_fp != primary_fp {
                let Some(e) = store.entries.get(&legacy_fp) else {
                    continue;
                };
                (legacy_fp, e)
            } else {
                continue;
            };
            if entry.shots.is_empty() {
                continue;
            }
            let shots = entry
                .shots
                .iter()
                .cloned()
                .map(|mut s| {
                    s.asset_id = asset_id.clone();
                    s
                })
                .collect();
            matched.insert(
                asset_id.clone(),
                AssetMemoryMatch {
                    asset_id,
                    fingerprint: fp,
                    file_name: entry.file_name.clone(),
                    updated_at_ms: entry.updated_at_ms,
                    shots,
                },
            );
        }
        matched
    })
    .await
    .unwrap_or_default()
}

/// Builds a compact JSON summary for a slice of semantic `ShotCard`s (for `get_edit_brief`
/// selective image omission and `assetMemory` auto-injection).
pub(super) fn compact_shot_summaries(shots: &[ShotCard]) -> Vec<Value> {
    shots
        .iter()
        .map(|s| {
            let mut obj = json!({
                "shotId": s.shot_id,
                "startMs": s.start_ms,
                "endMs": s.end_ms,
            });
            if let Some(summary) = &s.summary {
                obj["summary"] = json!(summary);
            }
            if !s.tags.is_empty() {
                obj["tags"] = json!(s.tags);
            }
            if let Some(scale) = s.shot_scale {
                obj["shotScale"] = json!(scale);
            }
            if let Some(embedded) = s.has_embedded_text {
                obj["hasEmbeddedText"] = json!(embedded);
            }
            if let Some(region) = &s.embedded_text_region {
                obj["embeddedTextRegion"] = json!(region);
            }
            if let Some(mood) = &s.mood {
                obj["mood"] = json!(mood);
            }
            if let Some(box_) = &s.subject_box {
                obj["subjectBox"] = json!(box_);
            }
            if let Some(avoid) = &s.avoid_rects {
                if !avoid.is_empty() {
                    obj["avoidRects"] = json!(avoid);
                }
            }
            obj
        })
        .collect()
}

pub(super) const MAX_BRIEF_MEMORY_ENTRIES: usize = 24;

fn extract_query_terms(text: &str) -> std::collections::BTreeSet<String> {
    let mut terms = std::collections::BTreeSet::new();
    let mut ascii_buf = String::new();
    let mut cjk_chars: Vec<char> = Vec::new();
    for ch in text.chars() {
        if ch.is_ascii_alphanumeric() {
            if !cjk_chars.is_empty() {
                for w in cjk_chars.windows(2) {
                    terms.insert(w.iter().collect());
                }
                cjk_chars.clear();
            }
            ascii_buf.push(ch.to_ascii_lowercase());
        } else if ('\u{4E00}'..='\u{9FFF}').contains(&ch) {
            if ascii_buf.len() >= 2 {
                terms.insert(std::mem::take(&mut ascii_buf));
            } else {
                ascii_buf.clear();
            }
            cjk_chars.push(ch);
        } else {
            if ascii_buf.len() >= 2 {
                terms.insert(std::mem::take(&mut ascii_buf));
            } else {
                ascii_buf.clear();
            }
            if !cjk_chars.is_empty() {
                for w in cjk_chars.windows(2) {
                    terms.insert(w.iter().collect());
                }
                cjk_chars.clear();
            }
        }
    }
    if ascii_buf.len() >= 2 {
        terms.insert(ascii_buf);
    }
    for w in cjk_chars.windows(2) {
        terms.insert(w.iter().collect());
    }
    terms
}

/// Selects up to `max_detailed` matched assets for `get_edit_brief` context injection.
/// When a footage pool exceeds `max_detailed` matched assets, ranks them by lexical overlap
/// against the active narration text so large (50–200 clip) pools never bloat the prompt.
pub(super) fn rank_memory_matches_for_brief<'a>(
    matches: &'a BTreeMap<String, AssetMemoryMatch>,
    narration_hint: &str,
    max_detailed: usize,
) -> (Vec<&'a AssetMemoryMatch>, Vec<String>) {
    if matches.len() <= max_detailed {
        return (matches.values().collect(), Vec::new());
    }
    let query_terms = extract_query_terms(narration_hint);
    let mut scored: Vec<(usize, i64, &AssetMemoryMatch)> = matches
        .values()
        .map(|m| {
            let mut score = 0usize;
            if !query_terms.is_empty() {
                let mut hay = String::new();
                for s in &m.shots {
                    if let Some(sum) = &s.summary {
                        hay.push_str(sum);
                        hay.push(' ');
                    }
                    for tag in &s.tags {
                        hay.push_str(tag);
                        hay.push(' ');
                    }
                    if let Some(mood) = &s.mood {
                        hay.push_str(mood);
                        hay.push(' ');
                    }
                    if let Some(name) = &s.clip_name {
                        hay.push_str(name);
                        hay.push(' ');
                    }
                }
                let hay_lower = hay.to_lowercase();
                for term in &query_terms {
                    if hay_lower.contains(term.as_str()) {
                        score += 1;
                    }
                }
            }
            (score, m.updated_at_ms, m)
        })
        .collect();
    scored.sort_by(|a, b| {
        b.0.cmp(&a.0)
            .then_with(|| b.1.cmp(&a.1))
            .then_with(|| a.2.asset_id.cmp(&b.2.asset_id))
    });
    let top: Vec<&AssetMemoryMatch> = scored.iter().take(max_detailed).map(|x| x.2).collect();
    let more: Vec<String> = scored
        .iter()
        .skip(max_detailed)
        .map(|x| x.2.asset_id.clone())
        .collect();
    (top, more)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_probe(file_name: &str, uri: Option<&str>) -> MediaProbe {
        MediaProbe {
            duration_ms: 12_400,
            width: 1080,
            height: 1920,
            fps: 30.0,
            has_audio: true,
            is_hdr: false,
            rotation_degrees: 0,
            file_name: file_name.to_owned(),
            content_uri: uri.map(str::to_owned),
            file_size_bytes: None,
            content_hash: None,
        }
    }

    #[test]
    fn fingerprint_is_stable_across_paths_and_content_uris() {
        let a = sample_probe(
            "/storage/emulated/0/DCIM/Qipao/A07_回眸.mp4",
            Some("content://media/external/video/media/101"),
        );
        let b = sample_probe(
            "A07_回眸.MOV",
            Some("content://com.android.providers.downloads.documents/document/999"),
        );
        assert_eq!(asset_fingerprint(&a, None), asset_fingerprint(&b, None));
    }

    #[test]
    fn fingerprint_distinguishes_different_durations() {
        let a = sample_probe("A07.mp4", None);
        let mut b = sample_probe("A07.mp4", None);
        b.duration_ms = 12_800;
        assert_ne!(asset_fingerprint(&a, None), asset_fingerprint(&b, None));
    }

    #[test]
    fn semantic_understanding_ignores_bare_physical_cards() {
        let bare = ShotCard {
            shot_id: "s1".into(),
            asset_id: "A".into(),
            start_ms: 0,
            end_ms: 4000,
            keyframe_ms: 2000,
            width: 1080,
            height: 1920,
            has_audio: false,
            summary: None,
            tags: vec![],
            subject_box: None,
            face_box: None,
            avoid_rects: None,
            subject_samples: None,
            shot_scale: None,
            motion_score: Some(0.35),
            sharpness_score: Some(0.82),
            has_embedded_text: None,
            embedded_text_region: None,
            mood: None,
            contact_sheet_label: Some("A01".into()),
            shot_kind: None,
            peak_ms: Some(1800),
            discard_reason: None,
            cluster_id: None,
            static_span_ms: None,
            keep_for_export: None,
            clip_name: None,
            transcript_snippet: None,
            has_speech: None,
        };
        assert!(!has_semantic_understanding(&bare));

        let mut understood = bare;
        understood.summary = Some("转身回眸，适合情绪收尾".into());
        assert!(has_semantic_understanding(&understood));
    }

    #[test]
    fn v2_byte_fingerprint_is_rename_proof() {
        let mut a = sample_probe("A07_回眸.mp4", Some("content://media/1"));
        a.file_size_bytes = Some(8_421_000);
        a.content_hash = Some("0123456789abcdef0123456789abcdef".into());

        let mut b = sample_probe("completely_renamed_clip.mov", Some("content://other/99"));
        b.file_size_bytes = Some(8_421_000);
        b.content_hash = Some("0123456789ABCDEF0123456789ABCDEF".into());

        assert_eq!(asset_fingerprint(&a, None), asset_fingerprint(&b, None));
        assert!(asset_fingerprint(&a, None).starts_with("v2:hash:"));
    }

    #[test]
    fn rank_memory_matches_prioritizes_narration_overlap_on_large_pools() {
        let mut map = BTreeMap::new();
        for i in 0..30 {
            let aid = format!("clip_{i:02}");
            let summary = if i == 27 {
                "旗袍背影行走，适合体态展示".to_owned()
            } else {
                "普通街景空镜".to_owned()
            };
            map.insert(
                aid.clone(),
                AssetMemoryMatch {
                    asset_id: aid.clone(),
                    fingerprint: format!("fp_{i}"),
                    file_name: format!("{aid}.mp4"),
                    updated_at_ms: i as i64,
                    shots: vec![ShotCard {
                        shot_id: format!("s_{i}"),
                        asset_id: aid,
                        start_ms: 0,
                        end_ms: 2000,
                        keyframe_ms: 1000,
                        width: 1080,
                        height: 1920,
                        has_audio: false,
                        summary: Some(summary),
                        tags: vec![],
                        subject_box: None,
                        face_box: None,
                        avoid_rects: None,
                        subject_samples: None,
                        shot_scale: None,
                        motion_score: None,
                        sharpness_score: None,
                        has_embedded_text: None,
                        embedded_text_region: None,
                        mood: None,
                        contact_sheet_label: None,
                        shot_kind: None,
                        peak_ms: None,
                        discard_reason: None,
                        cluster_id: None,
                        static_span_ms: None,
                        keep_for_export: None,
                        clip_name: None,
                        transcript_snippet: None,
                        has_speech: None,
                    }],
                },
            );
        }
        let (top, more) = rank_memory_matches_for_brief(&map, "这段文案讲旗袍体态展示", 5);
        assert_eq!(top.len(), 5);
        assert_eq!(more.len(), 25);
        assert_eq!(top[0].asset_id, "clip_27");
    }

    #[test]
    fn upsert_memory_entry_merges_shots_incrementally_and_migrates_v1_to_v2() {
        let mut store = AssetMemoryStore::default();
        let make_card = |id: &str, start: u64, end: u64, summary: &str| -> ShotCard {
            serde_json::from_value(json!({
                "shotId": id,
                "assetId": "a1",
                "startMs": start,
                "endMs": end,
                "keyframeMs": (start + end) / 2,
                "summary": summary,
            }))
            .expect("valid ShotCard")
        };
        let v1_fp = "v1:10000:1080x1920:300:1:0:qipao".to_owned();
        let v2_fp = "v2:hash:0123456789abcdef0123456789abcdef:4096".to_owned();

        // Session A saved 2 shots under legacy v1.
        upsert_memory_entry(
            &mut store,
            v1_fp.clone(),
            v1_fp.clone(),
            AssetMemoryEntry {
                fingerprint: v1_fp.clone(),
                file_name: "qipao.mp4".into(),
                duration_ms: 10_000,
                width: 1080,
                height: 1920,
                has_audio: true,
                updated_at_ms: 100,
                hit_count: 1,
                shots: vec![
                    make_card("s1", 1000, 3000, "背影行走"),
                    make_card("s2", 6000, 8000, "转身回眸"),
                ],
            },
        );

        // Session B probes v2 and only annotates 1 updated/new shot: must keep s1 and migrate v1->v2.
        upsert_memory_entry(
            &mut store,
            v2_fp.clone(),
            v1_fp.clone(),
            AssetMemoryEntry {
                fingerprint: v2_fp.clone(),
                file_name: "renamed_clip.mp4".into(),
                duration_ms: 10_000,
                width: 1080,
                height: 1920,
                has_audio: true,
                updated_at_ms: 200,
                hit_count: 1,
                shots: vec![make_card("s2_new", 6100, 7950, "转身回眸微笑特写")],
            },
        );

        assert!(!store.entries.contains_key(&v1_fp), "stale v1 key must be removed");
        let entry = store.entries.get(&v2_fp).expect("v2 entry must exist");
        assert_eq!(entry.hit_count, 2);
        assert_eq!(entry.shots.len(), 2, "untouched s1 must be preserved while overlapping s2 is updated");
        assert_eq!(entry.shots[0].summary.as_deref(), Some("背影行走"));
        assert_eq!(entry.shots[1].summary.as_deref(), Some("转身回眸微笑特写"));
    }
}
