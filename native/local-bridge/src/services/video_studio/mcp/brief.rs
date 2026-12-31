use super::*;
use agclio_video_plan::model::AssetRole;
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
) -> Response {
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
    let sheets = std::mem::take(&mut record.contact_sheets);
    let (speech, (visual, mut images)) = tokio::join!(
        speech_sources(state, &plan, &request, &opt, &mut record),
        visual_sources(state, &plan, &request, &opt, &sheets)
    );
    record.contact_sheets = sheets;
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
) -> (Value, Vec<Value>) {
    let plan_id = plan.plan_id.as_str();
    let mut brief = json!({});
    let survey = opt.survey_missing || opt.survey_asset_ids.is_some();
    let cap = opt
        .max_sheets
        .unwrap_or(if survey { 8 } else { 4 })
        .clamp(1, 8);
    let mut images = Vec::new();
    let mut manifest = Vec::new();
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
                    Ok(receipt) => {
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
    (brief, images)
}

fn append_sheet(
    sheet: agclio_video_plan::ContactSheetArtifact,
    images: &mut Vec<Value>,
    manifest: &mut Vec<Value>,
) {
    manifest.push(json!({"sheetId":sheet.sheet_id,"assetId":sheet.asset_id,"samplingMode":sheet.sampling_mode,"grid":format!("{}x{}",sheet.cols,sheet.rows),"cells":sheet.cells}));
    images.push(json!({"type":"image","data":sheet.jpeg_base64,"mimeType":sheet.mime_type}));
}
