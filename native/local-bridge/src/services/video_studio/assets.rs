use super::*;

pub(super) async fn add_asset_core(
    state: &VideoStudioState,
    plan_id: &str,
    body: AddAssetBody,
) -> Result<(PlanSnapshot, MediaAsset), EditError> {
    transact(state, plan_id, move |loaded| {
        let mut record =
            loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        if body.dub_version.is_some_and(|v| v != record.active_version) {
            return Err(edit_error(
                StatusCode::CONFLICT,
                "Caption version changed during dubbing. Refresh and retry.",
            ));
        }
        let raw_id = body
            .asset_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| {
                let mut index = record.assets.len() + 1;
                while record
                    .assets
                    .iter()
                    .any(|a| a.asset_id == format!("asset_{index}"))
                {
                    index += 1;
                }
                format!("asset_{index}")
            });
        if raw_id == PRIMARY_ASSET_ID || !valid_plan_id(&raw_id) {
            return Err(edit_error(
                StatusCode::BAD_REQUEST,
                "Invalid assetId (must be alphanumeric/_/- and not 'primary')",
            ));
        }
        let asset = MediaAsset {
            asset_id: raw_id.clone(),
            kind: body.kind,
            probe: body.probe,
            label: body.label,
            audio_profile: body.audio_profile,
        };
        if let Some(existing) = record.assets.iter_mut().find(|a| a.asset_id == raw_id) {
            if existing != &asset && body.transcript.is_none() {
                record.asset_transcripts.remove(&raw_id);
            }
            *existing = asset.clone();
        } else {
            record.assets.push(asset.clone());
        }
        if let Some(ref asset_transcript) = body.transcript {
            record
                .asset_transcripts
                .insert(raw_id.clone(), asset_transcript.clone());
        }
        let parent = record.active_version;
        let mut next_req = record.active_request();
        if body.use_as_voiceover {
            let dubbed = body.dub_version.is_some();
            if !dubbed {
                next_req.token_corrections.clear();
                next_req.caption_break_before.clear();
                next_req.caption_translations.clear();
                next_req.translation_anchors.clear();
            }
            let vo_patch = EditPatch {
                add_clip_ops: if dubbed {
                    vec![]
                } else {
                    vec![ClipEditOp::SetClipAudio {
                        segment_index: None,
                        volume: Some(0.0),
                        muted: Some(true),
                    }]
                },
                remove_audio_track_ids: vec!["aligned_dub".to_owned()],
                add_audio_tracks: vec![AudioTrackClip {
                    clip_id: if dubbed {
                        "aligned_dub"
                    } else {
                        "voiceover_primary"
                    }
                    .to_owned(),
                    asset_id: raw_id.clone(),
                    role: if dubbed {
                        AudioTrackRole::Dubbing
                    } else {
                        AudioTrackRole::Voiceover
                    },
                    src_start_ms: 0,
                    src_end_ms: (asset.probe.duration_ms > 0).then_some(asset.probe.duration_ms),
                    out_start_ms: 0,
                    out_end_ms: None,
                    volume: 1.0,
                    looping: false,
                    fade_in_ms: 40,
                    fade_out_ms: 80,
                    duck_under_speech: false,
                    speed_changes: Vec::new(),
                    word_anchor: None,
                }],
                ..Default::default()
            };
            next_req.apply_patch(vo_patch);
        }
        let next_version = record.versions.len() as u32 + 1;
        let next_plan = build_plan_with_assets(
            record.plan_id.clone(),
            next_version,
            &record.probe,
            &record.assets,
            effective_transcript(&record, &next_req),
            &next_req,
        );
        record.requests.push(next_req);
        record.redo_versions.clear();
        record.versions.push(next_plan);
        record
            .parent_versions
            .resize(next_version.saturating_sub(1) as usize, None);
        record.parent_versions.push(Some(parent));
        record.active_version = next_version;
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        let snap = snapshot(&record, record.active_version)?;
        Ok((record, snap, asset))
    })
    .await
}

/// Resolve only IDs actually referenced by the edit. No media I/O under the project lock.
pub(super) fn register_catalog(
    record: &mut SessionRecord,
    req: &EditRequest,
    store: &Path,
) -> Result<(), EditError> {
    let mut ids = std::collections::BTreeSet::new();
    ids.extend(req.audio_tracks.iter().map(|t| &t.asset_id));
    ids.extend(req.pip_tracks.iter().map(|t| &t.asset_id));
    ids.extend(req.overlays.iter().filter_map(|t| t.asset_id.as_ref()));
    for op in &req.clip_ops {
        match op {
            ClipEditOp::InsertBroll { asset_id, .. } | ClipEditOp::AppendClip { asset_id, .. } => {
                ids.insert(asset_id);
            }
            ClipEditOp::AssembleTimeline { clips, .. } => {
                ids.extend(clips.iter().map(|c| &c.asset_id))
            }
            _ => {}
        }
    }
    let mut bgm = None;
    for id in ids {
        if id.is_empty()
            || id == PRIMARY_ASSET_ID
            || record.assets.iter().any(|a| a.asset_id == *id)
        {
            continue;
        }
        let resolved = if let Some(e) = sfx_catalog::BUILTIN_SFX
            .iter()
            .find(|e| e.asset_id == id.as_str())
        {
            Some((e.title.to_owned(), AssetKind::Audio, 0, 0, e.duration_ms))
        } else if let Some(e) = sticker_catalog::CATALOG_STICKERS
            .iter()
            .find(|e| e.asset_id == id.as_str())
        {
            Some((e.title.to_owned(), AssetKind::Image, 0, 0, 0))
        } else if let Some(e) = broll_catalog::CURATED_BROLL
            .iter()
            .find(|e| e.asset_id == id.as_str())
        {
            Some((e.title.to_owned(), AssetKind::Image, e.width, e.height, 0))
        } else if id.starts_with("broll_") && valid_plan_id(id) {
            fs::read(store.join("stock").join(format!("{id}.json")))
                .ok()
                .and_then(|data| serde_json::from_slice(&data).ok())
        } else {
            bgm.get_or_insert_with(|| bgm_catalog::load_entries_blocking(store))
                .iter()
                .find(|e| e.asset_id == *id)
                .map(|e| (e.title.clone(), AssetKind::Audio, 0, 0, e.duration_ms))
        };
        let Some((title, kind, width, height, duration_ms)) = resolved else {
            return Err(edit_error(
                StatusCode::BAD_REQUEST,
                format!("Unknown assetId {id}. Register or search the asset before editing."),
            ));
        };
        record.assets.push(MediaAsset {
            asset_id: id.clone(),
            label: Some(title),
            audio_profile: None,
            probe: MediaProbe {
                width,
                height,
                duration_ms,
                has_audio: kind == AssetKind::Audio,
                fps: 30.,
                is_hdr: false,
                rotation_degrees: 0,
                file_name: String::new(),
                content_uri: None,
                file_size_bytes: None,
                content_hash: None,
            },
            kind,
        });
    }
    Ok(())
}

pub(super) fn validate_tracks(plan: &EditPlan, previous: &EditPlan) -> Result<(), EditError> {
    let mut end = 0;
    for pip in &plan.pip_tracks {
        if plan
            .assets
            .iter()
            .any(|a| a.asset_id == pip.asset_id && a.kind == AssetKind::Video)
        {
            if pip.out_start_ms < end {
                return Err(edit_error(StatusCode::BAD_REQUEST,format!("Video PiP {} overlaps another video PiP before {end}ms. Move or trim one of the tracks.",pip.pip_id)));
            }
            end = pip.out_end_ms;
        }
    }
    if let Some(w) = plan
        .stats
        .warnings
        .iter()
        .find(|w| w.starts_with("Ignored ") && !previous.stats.warnings.contains(w))
    {
        return Err(edit_error(StatusCode::BAD_REQUEST, w.to_owned()));
    }
    Ok(())
}


pub(super) async fn rename_asset_core(
    state: &VideoStudioState,
    plan_id: &str,
    asset_id: &str,
    raw_label: Option<String>,
) -> Result<(PlanSnapshot, MediaAsset), EditError> {
    let target_id = asset_id.trim().to_owned();
    if target_id == PRIMARY_ASSET_ID || !valid_plan_id(&target_id) {
        return Err(edit_error(
            StatusCode::BAD_REQUEST,
            "Invalid assetId (must be alphanumeric/_/- and not 'primary')",
        ));
    }
    let cleaned = raw_label
        .map(|s| s.trim().chars().take(80).collect::<String>())
        .filter(|s| !s.is_empty());
    transact(state, plan_id, move |loaded| {
        let mut record =
            loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        let updated = {
            let slot = record
                .assets
                .iter_mut()
                .find(|a| a.asset_id == target_id)
                .ok_or_else(|| edit_error(StatusCode::NOT_FOUND, format!("Asset not found: {target_id}")))?;
            slot.label = cleaned;
            slot.clone()
        };
        let parent = record.active_version;
        let next_req = record.active_request();
        let next_version = record.versions.len() as u32 + 1;
        let next_plan = build_plan_with_assets(
            record.plan_id.clone(),
            next_version,
            &record.probe,
            &record.assets,
            effective_transcript(&record, &next_req),
            &next_req,
        );
        record.requests.push(next_req);
        record.redo_versions.clear();
        record.versions.push(next_plan);
        record
            .parent_versions
            .resize(next_version.saturating_sub(1) as usize, None);
        record.parent_versions.push(Some(parent));
        record.active_version = next_version;
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        let snap = snapshot(&record, record.active_version)?;
        Ok((record, snap, updated))
    })
    .await
}

fn count_asset_references(req: &EditRequest, asset_id: &str) -> usize {
    let audio = req.audio_tracks.iter().filter(|t| t.asset_id == asset_id).count();
    let overlays = req
        .overlays
        .iter()
        .filter(|o| o.asset_id.as_deref() == Some(asset_id))
        .count();
    let pips = req.pip_tracks.iter().filter(|p| p.asset_id == asset_id).count();
    let clips = req
        .clip_ops
        .iter()
        .filter(|op| match op {
            ClipEditOp::AppendClip { asset_id: id, .. }
            | ClipEditOp::InsertBroll { asset_id: id, .. } => id == asset_id,
            _ => false,
        })
        .count();
    audio + overlays + pips + clips
}

pub(super) async fn remove_asset_core(
    state: &VideoStudioState,
    plan_id: &str,
    asset_id: &str,
    force: bool,
) -> Result<(PlanSnapshot, usize), EditError> {
    let target_id = asset_id.trim().to_owned();
    if target_id == PRIMARY_ASSET_ID || !valid_plan_id(&target_id) {
        return Err(edit_error(
            StatusCode::BAD_REQUEST,
            "Invalid assetId (must be alphanumeric/_/- and not 'primary')",
        ));
    }
    transact(state, plan_id, move |loaded| {
        let mut record =
            loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        if !record.assets.iter().any(|a| a.asset_id == target_id) {
            return Err(edit_error(
                StatusCode::NOT_FOUND,
                format!("Asset not found: {target_id}"),
            ));
        }
        let parent = record.active_version;
        let mut next_req = record.active_request();
        let ref_count = count_asset_references(&next_req, &target_id);
        if ref_count > 0 && !force {
            return Err(edit_error(
                StatusCode::CONFLICT,
                format!("Asset '{target_id}' is referenced {ref_count} time(s) on active tracks"),
            ));
        }
        if ref_count > 0 {
            next_req.audio_tracks.retain(|t| t.asset_id != target_id);
            next_req
                .overlays
                .retain(|o| o.asset_id.as_deref() != Some(target_id.as_str()));
            next_req.pip_tracks.retain(|p| p.asset_id != target_id);
            next_req.clip_ops.retain(|op| match op {
                ClipEditOp::AppendClip { asset_id: id, .. }
                | ClipEditOp::InsertBroll { asset_id: id, .. } => id != &target_id,
                _ => true,
            });
        }
        next_req.framing.retain(|f| f.asset_id != target_id);
        record.assets.retain(|a| a.asset_id != target_id);
        record.asset_transcripts.remove(&target_id);
        record.shot_cards.retain(|c| c.asset_id != target_id);
        let next_version = record.versions.len() as u32 + 1;
        let next_plan = build_plan_with_assets(
            record.plan_id.clone(),
            next_version,
            &record.probe,
            &record.assets,
            effective_transcript(&record, &next_req),
            &next_req,
        );
        record.requests.push(next_req);
        record.redo_versions.clear();
        record.versions.push(next_plan);
        record
            .parent_versions
            .resize(next_version.saturating_sub(1) as usize, None);
        record.parent_versions.push(Some(parent));
        record.active_version = next_version;
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        let snap = snapshot(&record, record.active_version)?;
        Ok((record, snap, ref_count))
    })
    .await
}

#[cfg(test)]
mod asset_mgmt_tests {
    use super::*;
    use crate::services::video_studio::tests::{seed, test_state};

    #[tokio::test]
    async fn rename_and_remove_asset_enforces_reference_safety() {
        let dir = tempfile::tempdir().unwrap();
        let state = test_state(dir.path());
        seed(&state, "p_assets").await;

        let (_, added) = add_asset_core(
            &state,
            "p_assets",
            AddAssetBody {
                asset_id: Some("vo_1".into()),
                kind: AssetKind::Audio,
                probe: serde_json::from_value(json!({
                    "durationMs": 4000,
                    "width": 0,
                    "height": 0,
                    "fps": 0.0,
                    "hasAudio": true,
                    "fileName": "vo.m4a"
                })).unwrap(),
                label: Some("Old VO".into()),
                use_as_voiceover: true,
                dub_version: None,
                transcript: None,
                audio_profile: None,
            },
        )
        .await
        .unwrap();
        assert_eq!(added.label.as_deref(), Some("Old VO"));

        let (renamed_snap, renamed) = rename_asset_core(
            &state,
            "p_assets",
            "vo_1",
            Some("  Intro Narration  ".into()),
        )
        .await
        .unwrap();
        assert_eq!(renamed.label.as_deref(), Some("Intro Narration"));
        assert!(renamed_snap.plan.assets.iter().any(|a| a.asset_id == "vo_1" && a.label.as_deref() == Some("Intro Narration")));

        // Referenced by voiceover track -> safe remove rejects with 409
        let err = remove_asset_core(&state, "p_assets", "vo_1", false).await.unwrap_err();
        assert_eq!(err.0, StatusCode::CONFLICT);

        // Force remove removes both asset and referencing audio track
        let (removed_snap, removed_refs) = remove_asset_core(&state, "p_assets", "vo_1", true).await.unwrap();
        assert_eq!(removed_refs, 1);
        assert!(!removed_snap.plan.assets.iter().any(|a| a.asset_id == "vo_1"));
        assert!(!removed_snap.plan.audio_tracks.iter().any(|t| t.asset_id == "vo_1"));
    }
}
