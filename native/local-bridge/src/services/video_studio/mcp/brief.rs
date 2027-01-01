use super::*;
use agclio_video_plan::model::AssetRole;
use std::collections::BTreeMap;
use std::time::Instant;

// Only accept the two contextual fields on storyboard calls. All other editing
// instructions belong to the sheet or an explicit video_plan transaction.
pub(super) fn context(args: &Value) -> Result<EditPatch, String> {
    let mut patch = EditPatch::default();
    if let Some(value) = args.get("assetRoles") {
        patch.asset_roles = serde_json::from_value(value.clone())
            .map_err(|e| format!("Invalid assetRoles: {e}"))?;
    }
    if let Some(value) = args.get("scriptSource") {
        patch.script_source = serde_json::from_value(value.clone())
            .map_err(|e| format!("Invalid scriptSource: {e}"))?;
    }
    Ok(patch)
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct Options {
    asset_id: Option<String>,
    survey_asset_ids: Option<Vec<String>>,
    survey_missing: bool,
    skip_reviewed_assets: Option<bool>,
    max_sheets: Option<usize>,
    include_contact_sheets: bool,
    include_transcript: Option<bool>,
    include_timeline: Option<bool>,
    pause_split_ms: Option<u64>,
    transcribe_missing: bool,
    language: Option<String>,
}

pub(super) async fn read(
    state: &VideoStudioState,
    id: Value,
    plan_id: &str,
    args: &Value,
    patch: EditPatch,
) -> McpReply {
    let started = Instant::now();
    let opt: Options = match serde_json::from_value(args.clone()) {
        Ok(o) => o,
        Err(e) => return mcp_tool_text(id, format!("Invalid brief options: {e}"), true),
    };
    let mut record = match required_record(state, plan_id).await {
        Ok(r) => r,
        Err((_, e)) => return mcp_tool_text(id, e, true),
    };
    let Some(plan) = record.active_plan().cloned() else {
        return mcp_tool_text(id, "Active video version missing".into(), true);
    };
    if let Some(key) = patch
        .asset_roles
        .keys()
        .find(|key| !plan.assets.iter().any(|a| &a.asset_id == *key))
    {
        return mcp_tool_text(id, format!("Unknown assetId {key}"), true);
    }
    let mut request = record.active_request();
    request.apply_patch(patch);
    let (memory_matches, saved_recipes) = tokio::join!(
        asset_memory::lookup_for_plan(state, &plan),
        workflow_recipes::list_recipes(state, None),
    );
    let sheets = std::mem::take(&mut record.contact_sheets);
    let shot_cards_snapshot = record.shot_cards.clone();
    let (speech, (mut visual, mut images, newly_surveyed)) = tokio::join!(
        speech_sources(state, &plan, &request, &opt, &mut record),
        visual_sources(
            state,
            &plan,
            &request,
            &opt,
            &sheets,
            &shot_cards_snapshot,
            &memory_matches,
        )
    );
    record.contact_sheets = sheets;

    // Persist freshly surveyed contact sheets to disk so repeated `get_edit_brief`
    // calls hit local cache instead of re-decoding source videos.
    let mut auto_cached_count = 0usize;
    if !newly_surveyed.is_empty() {
        let count = newly_surveyed.len();
        if let Ok((_, total_sheets)) =
            storyboard::save_contact_sheets_core(state, plan_id, newly_surveyed, false).await
        {
            auto_cached_count = count;
            visual["totalContactSheetCount"] = json!(total_sheets);
        }
    }
    if let Some(policy) = visual.get_mut("imagePolicy").and_then(Value::as_object_mut) {
        policy.insert("autoCachedSheetCount".into(), json!(auto_cached_count));
    }

    let mut brief = match storyboard::summarize(
        &mut record,
        &request,
        opt.pause_split_ms.unwrap_or(450),
        opt.include_transcript.unwrap_or(true),
        opt.include_timeline.unwrap_or(true),
    ) {
        Ok(value) => value,
        Err((_, e)) => return mcp_tool_text(id, e, true),
    };
    brief["transcriptionAttempts"] = json!(speech);
    if !saved_recipes.is_empty() {
        brief["savedRecipes"] = json!(workflow_recipes::compact_recipe_index(&saved_recipes));
    }
    if !memory_matches.is_empty() {
        let total_visual_assets = plan
            .assets
            .iter()
            .filter(|a| matches!(a.kind, AssetKind::Video | AssetKind::Image))
            .count()
            .max(1);
        let matched_count = memory_matches.len();
        let new_count = total_visual_assets.saturating_sub(matched_count);
        let narration_hint = brief
            .get("narrationBeats")
            .and_then(Value::as_array)
            .map(|beats| {
                beats
                    .iter()
                    .filter_map(|b| b.get("text").and_then(Value::as_str))
                    .collect::<Vec<_>>()
                    .join(" ")
            })
            .unwrap_or_default();
        let (ranked, more_ids) = asset_memory::rank_memory_matches_for_brief(
            &memory_matches,
            &narration_hint,
            asset_memory::MAX_BRIEF_MEMORY_ENTRIES,
        );
        let truncated = !more_ids.is_empty();
        let entries: Vec<Value> = ranked
            .into_iter()
            .map(|m| {
                json!({
                    "assetId": m.asset_id,
                    "fileName": m.file_name,
                    "updatedAtMs": m.updated_at_ms,
                    "shots": asset_memory::compact_shot_summaries(&m.shots),
                })
            })
            .collect();
        let mut mem_json = json!({
            "totalVisualAssets": total_visual_assets,
            "matchedAssetCount": matched_count,
            "newAssetCount": new_count,
            "entries": entries,
        });
        if truncated {
            mem_json["truncated"] = json!(true);
            mem_json["moreMatchedAssetIds"] = json!(more_ids);
        }
        brief["assetMemory"] = mem_json;
    }
    if let (Some(out), Value::Object(fields)) = (brief.as_object_mut(), visual) {
        out.extend(fields);
    }
    brief["briefElapsedMs"] = json!(started.elapsed().as_millis());
    images.insert(0, json!({"type":"text","text":brief.to_string()}));
    mcp_ok(id, json!({"isError":false,"content":images}))
}

async fn speech_sources(
    state: &VideoStudioState,
    plan: &EditPlan,
    request: &EditRequest,
    opt: &Options,
    record: &mut SessionRecord,
) -> Vec<Value> {
    let plan_id = plan.plan_id.as_str();
    let mut speech = Vec::new();
    if opt.transcribe_missing && opt.include_transcript != Some(false) {
        // Explicitly assigned speech sources only. Read-only preview: the
        // transcript belongs to this brief, never overwrite edited captions.
        for a in &plan.assets {
            let key = &a.asset_id;
            if !matches!(
                request.asset_roles.get(key),
                Some(AssetRole::Speech | AssetRole::Voiceover | AssetRole::Reference)
            ) || !a.probe.has_audio
            {
                continue;
            }
            let previous = if key == PRIMARY_ASSET_ID {
                Some(&record.transcript)
            } else {
                record.asset_transcripts.get(key)
            };
            if previous.is_some_and(storyboard::has_words) {
                continue;
            }
            let now = Instant::now();
            let job = transcribe::TranscribeRequest {
                plan_id: Some(plan_id.into()),
                asset_id: Some(key.clone()),
                source_uri: a.probe.content_uri.clone(),
                file_path: None,
                scoped_source: None,
                language: opt.language.clone().unwrap_or_else(|| "zh".into()),
                save_audio: false,
                prefer_offline: true,
                listen: None,
            };
            let mut status = match jobs::transcribe_media(state, Some(plan.clone()), job).await {
                Ok(result) => {
                    let t = result.transcript;
                    let words = storyboard::has_words(&t);
                    if words {
                        if key == PRIMARY_ASSET_ID {
                            record.transcript = t;
                        } else {
                            record.asset_transcripts.insert(key.clone(), t);
                        }
                    }
                    json!({"status":if words {"ready"} else {"no_words"}})
                }
                Err((_, message)) => json!({"status":"failed","error":message}),
            };
            status["assetId"] = json!(key);
            status["elapsedMs"] = json!(now.elapsed().as_millis());
            speech.push(status);
        }
    }
    speech
}

async fn visual_sources(
    state: &VideoStudioState,
    plan: &EditPlan,
    request: &EditRequest,
    opt: &Options,
    sheets: &[ContactSheetArtifact],
    shot_cards: &[ShotCard],
    memory_matches: &BTreeMap<String, asset_memory::AssetMemoryMatch>,
) -> (Value, Vec<Value>, Vec<ContactSheetArtifact>) {
    let plan_id = plan.plan_id.as_str();
    let mut brief = json!({});
    let survey = opt.survey_missing || opt.survey_asset_ids.is_some();
    let skip_reviewed = opt
        .skip_reviewed_assets
        .unwrap_or(opt.survey_asset_ids.is_none());
    let cap = opt
        .max_sheets
        .unwrap_or(if survey { 8 } else { 4 })
        .clamp(1, 8);
    let mut images = Vec::new();
    let mut manifest = Vec::new();
    let mut newly_surveyed = Vec::new();
    let mut omitted_count = 0usize;

    if survey {
        let mut ids = opt.survey_asset_ids.clone().unwrap_or_else(|| {
            plan.assets
                .iter()
                .filter(|a| {
                    a.kind == AssetKind::Video
                        && opt.asset_id.as_ref().is_none_or(|k| k == &a.asset_id)
                        && !matches!(
                            request.asset_roles.get(&a.asset_id),
                            Some(AssetRole::Bgm | AssetRole::Ambience | AssetRole::Voiceover)
                        )
                })
                .map(|a| a.asset_id.clone())
                .collect()
        });
        let mut seen = std::collections::BTreeSet::new();
        ids.retain(|key| seen.insert(key.clone()));
        if ids.len() > cap {
            brief["remainingAssetIds"] = json!(ids.split_off(cap));
        }
        let mut results = Vec::new();
        for key in ids {
            let now = Instant::now();
            let mut result = json!({"assetId":key});

            // Selective image policy (inspired by agent-vscreen/ImagePolicy):
            // when an asset already has semantic understanding in this session or
            // cross-project asset memory and wasn't explicitly forced, omit the
            // image payload and return its structured summary + timecodes instead.
            if skip_reviewed {
                let session_shots: Vec<ShotCard> = shot_cards
                    .iter()
                    .filter(|c| c.asset_id == key && asset_memory::has_semantic_understanding(c))
                    .cloned()
                    .collect();
                if !session_shots.is_empty() {
                    result["source"] = json!("session_shots");
                    result["imageOmitted"] = json!(true);
                    result["knownShotCount"] = json!(session_shots.len());
                    result["knownSummary"] = json!(asset_memory::compact_shot_summaries(&session_shots));
                    result["elapsedMs"] = json!(now.elapsed().as_millis());
                    omitted_count += 1;
                    results.push(result);
                    continue;
                }
                if let Some(mem) = memory_matches.get(&key) {
                    result["source"] = json!("asset_memory");
                    result["imageOmitted"] = json!(true);
                    result["knownShotCount"] = json!(mem.shots.len());
                    result["knownSummary"] = json!(asset_memory::compact_shot_summaries(&mem.shots));
                    result["elapsedMs"] = json!(now.elapsed().as_millis());
                    omitted_count += 1;
                    results.push(result);
                    continue;
                }
            }

            let cached = sheets.iter().find(|sheet| {
                sheet.asset_id.as_ref() == Some(&key)
                    || sheet.cells.iter().any(|c| c.asset_id == key)
            });
            let sheet = if let Some(s) = cached {
                storyboard::load_images(state, plan_id, vec![s.clone()])
                    .await
                    .ok()
                    .and_then(|mut sheets| sheets.pop())
                    .filter(|s| !s.jpeg_base64.is_empty())
            } else {
                None
            };
            if let Some(sheet) = sheet {
                result["source"] = json!("saved");
                result["imageIndex"] = json!(images.len());
                append_sheet(sheet, &mut images, &mut manifest);
            } else {
                match jobs::survey_source(state, plan, &key).await {
                    Ok((receipt, requested_times)) => {
                        // Expose requested coverage separately from the actual
                        // representative PTS in the scene manifest.
                        result["approximate"] = json!(true);
                        result["requestedSourceFrameCount"] = json!(requested_times.len());
                        result["requestedSourceTimesMs"] = json!(requested_times);
                        newly_surveyed.push(receipt.to_contact_sheet_artifact(&key));
                        let (image, meta) = receipt.into_mcp_parts();
                        result["source"] = json!("scene");
                        result["imageIndex"] = json!(images.len());
                        images.push(image);
                        manifest.push(meta);
                    }
                    Err((_, error)) => result["error"] = json!(error),
                }
            }
            result["elapsedMs"] = json!(now.elapsed().as_millis());
            results.push(result);
        }
        brief["survey"] = json!(results);
        brief["imagePolicy"] = json!({
            "skipReviewedAssets": skip_reviewed,
            "omittedImageCount": omitted_count,
            "sentImageCount": images.len(),
            "quickSurvey": {
                "approximate": true,
                "targetSampleIntervalMs": timeline::QUICK_SURVEY_INTERVAL_MS,
                "maxSamplesPerAsset": timeline::QUICK_SURVEY_MAX_SAMPLES,
                "detailTool": "video_inspect(sceneOverview=true, assetId, startMs, endMs)",
            },
        });
    } else if opt.include_contact_sheets {
        let selected = sheets
            .iter()
            .filter(|s| {
                opt.asset_id.as_ref().is_none_or(|key| {
                    s.asset_id.as_ref() == Some(key) || s.cells.iter().any(|c| &c.asset_id == key)
                })
            })
            .take(cap)
            .cloned()
            .collect();
        match storyboard::load_images(state, plan_id, selected).await {
            Ok(sheets) => {
                for s in sheets {
                    if !s.jpeg_base64.is_empty() {
                        append_sheet(s, &mut images, &mut manifest);
                    }
                }
            }
            Err((_, e)) => brief["contactSheetError"] = json!(e),
        }
    }
    brief["totalContactSheetCount"] = json!(sheets.len());
    brief["returnedContactSheetCount"] = json!(images.len());
    brief["contactSheets"] = Value::Array(manifest);
    (brief, images, newly_surveyed)
}

fn append_sheet(
    sheet: agclio_video_plan::ContactSheetArtifact,
    images: &mut Vec<Value>,
    manifest: &mut Vec<Value>,
) {
    manifest.push(json!({"sheetId":sheet.sheet_id,"assetId":sheet.asset_id,"samplingMode":sheet.sampling_mode,"grid":format!("{}x{}",sheet.cols,sheet.rows),"cells":sheet.cells}));
    images.push(json!({"type":"image","data":sheet.jpeg_base64,"mimeType":sheet.mime_type}));
}
