use super::*;

pub(super) async fn read(
    state: &VideoStudioState,
    id: Value,
    plan_id: &str,
    args: Value,
) -> McpReply {
    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Inspect {
        version: Option<u32>,
        #[serde(default)]
        composite_preview: bool,
        #[serde(default)]
        qa_guides: bool,
        sample_preset: Option<String>,
        sample_page: Option<usize>,
        start_ms: Option<u64>,
        end_ms: Option<u64>,
        max_segments: Option<usize>,
        export_job_id: Option<String>,
        frame_times_ms: Option<Vec<u64>>,
        #[serde(default)]
        sampling: timeline::Sampling,
        #[serde(default)]
        scene_overview: bool,
        asset_id: Option<String>,
    }
    let req = match serde_json::from_value::<Inspect>(args) {
        Ok(value) => value,
        Err(err) => return mcp_tool_text(id, format!("Invalid inspection arguments: {err}"), true),
    };
    let composed = req.composite_preview || req.sampling.composed();
    if composed
        && (req.asset_id.is_some()
            || req.export_job_id.is_some()
            || req.scene_overview
            || req.sampling == timeline::Sampling::Scene)
    {
        return mcp_tool_text(
            id,
            "Composition preview uses the fixed output timeline only".into(),
            true,
        );
    }
    if !composed && (req.sample_preset.is_some() || req.qa_guides || req.sample_page.is_some()) {
        return mcp_tool_text(
            id,
            "Set compositePreview=true for sampling presets and guides".into(),
            true,
        );
    }
    if composed
        && req.frame_times_ms.is_some()
        && (req.sample_preset.is_some() || req.sample_page.is_some())
    {
        return mcp_tool_text(
            id,
            "Choose explicit frameTimesMs or preset sampling".into(),
            true,
        );
    }
    let record = match required_shared_record(state, plan_id).await {
        Ok(record) => record,
        Err((_, err)) => return mcp_tool_text(id, err, true),
    };
    if let Some(job) = req.export_job_id {
        if req.asset_id.is_some() || req.scene_overview || req.sampling == timeline::Sampling::Scene
        {
            return mcp_tool_text(
                id,
                "Use exportJobId with optional frameTimesMs only".into(),
                true,
            );
        }
        return match jobs::review_export(
            state,
            &record,
            &job,
            req.version,
            req.frame_times_ms,
            req.sampling,
        )
        .await
        {
            Ok(receipt) => {
                let (image, mut meta) = receipt.into_mcp_parts();
                if let Some(obj) = meta.as_object_mut() {
                    obj.remove("assetId");
                }
                meta["visual"] =
                    json!("Rendered export frames at measured presentation timestamps");
                meta["exportJobId"] = json!(job);
                mcp_ok(
                    id,
                    json!({"isError":false,"content":[{"type":"text","text":meta.to_string()},image]}),
                )
            }
            Err((_, message)) => mcp_tool_text(id, message, true),
        };
    }
    let snap = match snapshot(&record, req.version.unwrap_or(record.active_version)) {
        Ok(snap) => snap,
        Err((_, err)) => return mcp_tool_text(id, err, true),
    };
    let page = match timeline::page(&snap.plan, req.start_ms, req.end_ms, req.max_segments) {
        Ok(page) => page,
        Err((_, err)) => return mcp_tool_text(id, err, true),
    };
    let mut summary = json!({
        "planId": snap.plan_id,
        "activeVersion": record.active_version,
        "parentVersion": record.parent(record.active_version),
        "redoVersion": record.redo_versions.last(),
        "version": snap.plan.version,
        "versionCount": snap.version_count,
        "probe": snap.plan.probe,
        "assets": snap.plan.assets,
        "audioTracks": snap.plan.audio_tracks,
        "ducking": snap.plan.ducking,
        "voiceDenoise": snap.plan.voice_denoise,
        "voiceDenoiseStrength": snap.plan.voice_denoise_strength,
        "overlays": snap.plan.overlays,
        "shortFormPreset": snap.plan.short_form_preset,
        "pipTracks": snap.plan.pip_tracks,
        "transcribedAssetIds": record.asset_transcripts.keys().cloned().collect::<Vec<_>>(),
        "request": snap.request,
        "stats": snap.plan.stats,
        "captionCount": snap.plan.captions.len(),
        "segmentCount": snap.plan.kept_segments.len(),
        "timeline": page
    });
    summary["canvasLayout"] = json!(snap.plan.canvas_layout);
    if !composed && req.asset_id.is_none() {
        summary["framingQa"] = agclio_video_plan::framing::qa::report(
            &snap.plan,
            &snap.request,
            req.start_ms.unwrap_or(0),
            req.end_ms.unwrap_or(snap.plan.stats.output_duration_ms),
            req.max_segments.unwrap_or(32).clamp(1, 256),
            None,
        );
    }
    let visual = if composed {
        let times = if let Some(times) = req.frame_times_ms {
            times
        } else {
            let mut times = std::collections::BTreeSet::new();
            let preset = req.sample_preset.as_deref().unwrap_or("smart_qa");
            for seg in &snap.plan.kept_segments {
                let a = seg.out_start_ms;
                let b = seg.out_end_ms;
                if b <= a {
                    continue;
                }
                let mid = a + (b - a) / 2;
                let offset = 150.min((b - a - 1) / 2);
                let peak = snap
                    .request
                    .framing
                    .iter()
                    .filter(|c| c.asset_id == seg.asset_id)
                    .filter_map(|c| c.peak_ms)
                    .find(|t| *t >= seg.src_start_ms && *t < seg.src_end_ms)
                    .map(|t| seg.output_at_source(t).clamp(a, b - 1));
                match preset {
                    "segment_midpoints" => {
                        times.insert(mid);
                    }
                    "cut_edges" => {
                        times.extend([a + offset, b - 1 - offset]);
                    }
                    "action_peaks" => {
                        times.insert(peak.unwrap_or(mid));
                    }
                    "smart_qa" => {
                        times.insert(peak.unwrap_or(mid));
                        if seg.transition_in.is_some() {
                            times.insert(a + offset);
                        }
                        if seg.transition_out.is_some() {
                            times.insert(b - 1 - offset);
                        }
                    }
                    _ => return mcp_tool_text(id, "Unknown samplePreset".into(), true),
                }
            }
            if preset == "smart_qa" {
                for (a, b) in snap
                    .plan
                    .overlays
                    .iter()
                    .map(|o| (o.out_start_ms, o.out_end_ms))
                    .chain(
                        snap.plan
                            .pip_tracks
                            .iter()
                            .map(|o| (o.out_start_ms, o.out_end_ms)),
                    )
                    .chain(
                        snap.plan
                            .captions
                            .iter()
                            .map(|o| (o.out_start_ms, o.out_end_ms)),
                    )
                {
                    if b > a && times.range(a..b).next().is_none() {
                        times.insert(a + (b - a) / 2);
                    }
                }
            }
            times.retain(|t| {
                *t >= req.start_ms.unwrap_or(0)
                    && *t < req.end_ms.unwrap_or(snap.plan.stats.output_duration_ms)
            });
            let index = req.sample_page.unwrap_or(0);
            summary["sampleCount"] = json!(times.len());
            if times.len() > index.saturating_add(1).saturating_mul(12) {
                summary["nextSamplePage"] = json!(index + 1);
            }
            times
                .into_iter()
                .skip(index.saturating_mul(12))
                .take(12)
                .collect()
        };
        if times.is_empty() {
            return mcp_tool_text(
                id,
                "No composition frames in this range or page. Check samplePage and output times."
                    .into(),
                true,
            );
        }
        if times.len() <= 12 {
            summary["framingQa"] = agclio_video_plan::framing::qa::report(
                &snap.plan,
                &snap.request,
                0,
                0,
                0,
                Some(&times),
            );
        }
        let sampling = if req.qa_guides {
            timeline::Sampling::Guided
        } else {
            timeline::Sampling::Composition
        };
        Some(jobs::read_frames(state, snap.plan, times, sampling, None).await)
    } else if req.scene_overview {
        if req.frame_times_ms.is_some() {
            return mcp_tool_text(
                id,
                "Choose sceneOverview or explicit frameTimesMs, not both".into(),
                true,
            );
        }
        let default_end = req
            .asset_id
            .as_deref()
            .filter(|id| !id.is_empty() && *id != agclio_video_plan::PRIMARY_ASSET_ID)
            .and_then(|id| snap.plan.assets.iter().find(|a| a.asset_id == id))
            .map(|a| a.probe.duration_ms)
            .unwrap_or(snap.plan.stats.output_duration_ms);
        let start = req.start_ms.unwrap_or(0);
        let end = req.end_ms.unwrap_or(default_end);
        Some(jobs::read_scenes(state, snap.plan, start, end, req.asset_id).await)
    } else if let Some(times) = req.frame_times_ms {
        if req.sampling == timeline::Sampling::Scene {
            return mcp_tool_text(
                id,
                "Use sceneOverview for an automatic scene survey".into(),
                true,
            );
        }
        Some(jobs::read_frames(state, snap.plan, times, req.sampling, req.asset_id).await)
    } else {
        None
    };
    if let Some(visual) = visual {
        match visual {
            Ok(visual) => {
                let (image, metadata) = visual.into_mcp_parts();
                if composed {
                    agclio_video_plan::framing::qa::attach_captions(
                        &mut summary["framingQa"],
                        &metadata["frames"],
                    );
                }
                summary["visual"] = metadata;
                mcp_ok(
                    id,
                    json!({"isError": false, "content": [{"type": "text", "text": summary.to_string()}, image]}),
                )
            }
            Err((_, err)) => {
                summary["visualError"] = Value::String(err);
                mcp_tool_text(id, summary.to_string(), true)
            }
        }
    } else {
        mcp_tool_text(id, summary.to_string(), false)
    }
}
