//! Offline-first full-audio extraction & speech-to-text transcription lane for Agent MCP.
//!
//! Supports both:
//! - Session assets (`planId` + `assetId`, defaulting to `"primary"`), optionally writing the
//!   recognized word-timed transcript back onto the session as a new immutable version.
//! - Standalone local video/audio files (`filePath`, e.g. dropped directly into chat), without
//!   requiring an active Video Studio session.

use super::*;
use agclio_video_plan::{
    build_transcript_captions, hydrate_shot_cards_from_transcripts, render_srt, TokenKind,
};
use std::path::Path;

const DEFAULT_SRT_MAX_UNITS_PER_LINE: usize = 16;
use tokio::sync::oneshot;

#[derive(Debug, Clone, Copy, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct ListenRange {
    start_ms: u64,
    end_ms: u64,
    #[serde(default = "include_audio")]
    include_audio: bool,
}

fn include_audio() -> bool { true }

impl ListenRange {
    fn parse(args: &Value) -> Result<Self, &'static str> {
        let range: Self = serde_json::from_value(args.clone())
            .map_err(|_| "Supply integer startMs and endMs in source time")?;
        if range.start_ms >= range.end_ms || range.end_ms - range.start_ms > 15_000
            || range.end_ms > i64::MAX as u64 / 1000 {
            return Err("Select a positive source interval up to 15000 ms");
        }
        Ok(range)
    }

    fn respond(self, id: Value, receipt: TranscribeReceipt) -> mcp::McpReply {
        let Some(listen) = receipt.listen else {
            return mcp::mcp_tool_text(id, "Android did not return an audio preview".into(), true);
        };
        if listen.start_ms != self.start_ms || receipt.duration_ms == 0 ||
            receipt.duration_ms > self.end_ms - self.start_ms {
            return mcp::mcp_tool_text(id, "Audio preview interval mismatch".into(), true);
        }
        let meta = json!({
            "planId":receipt.plan_id, "assetId":receipt.asset_id,
            "startMs":self.start_ms, "endMs":self.start_ms + receipt.duration_ms,
            "durationMs":receipt.duration_ms, "timeBase":"relative to startMs",
            "text":receipt.plain_text, "engine":receipt.engine, "note":receipt.note,
            "estimatedWords":receipt.transcript.tokens.iter()
                .map(|t| json!([t.start_ms,t.end_ms,t.text])).collect::<Vec<_>>(),
            "peakDbfs":receipt.peak_dbfs, "audioProfile":receipt.audio_profile,
            "soundTags":listen.sound_tags, "sampleRate":16000, "channels":1
        });
        let mut content = vec![json!({"type":"text","text":meta.to_string()})];
        if self.include_audio {
            let Some(data) = listen.wav_base64.filter(|s| !s.is_empty()) else {
                return mcp::mcp_tool_text(id, "Android returned no WAV data".into(), true);
            };
            content.push(json!({"type":"audio","mimeType":"audio/wav","data":data}));
        }
        mcp::mcp_ok(id, json!({"isError":false,"content":content}))
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ListenReceipt {
    start_ms: u64,
    wav_base64: Option<String>,
    #[serde(default)]
    sound_tags: Vec<Value>,
}

#[derive(Debug, Clone)]
pub(super) struct TranscribeRequest {
    pub plan_id: Option<String>,
    pub asset_id: Option<String>,
    pub source_uri: Option<String>,
    pub file_path: Option<String>,
    pub scoped_source: Option<crate::services::attachment_resources::media::ScopedMediaFile>,
    pub language: String,
    pub save_audio: bool,
    pub prefer_offline: bool,
    pub listen: Option<ListenRange>,
}

pub(super) struct TranscribeWork {
    pub request: TranscribeRequest,
    pub result: Option<oneshot::Sender<Result<TranscribeReceipt, EditError>>>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct TranscribeReceipt {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub plan_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub asset_id: Option<String>,
    pub transcript: Transcript,
    #[serde(default)]
    pub plain_text: String,
    pub duration_ms: u64,
    #[serde(default)]
    pub engine: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub audio_file_path: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub audio_uri: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub audio_size_bytes: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub peak_dbfs: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub audio_profile: Option<AudioProfile>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub note: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    listen: Option<ListenReceipt>,
}

fn assemble_plain_text(transcript: &Transcript, fallback_plain: &str) -> String {
    let trimmed = fallback_plain.trim();
    if !trimmed.is_empty() {
        return trimmed.to_owned();
    }
    let mut out = String::new();
    let mut prev_ascii_word = false;
    for tok in &transcript.tokens {
        if tok.kind == TokenKind::Silence || tok.deleted {
            continue;
        }
        let piece = tok.text.trim();
        if piece.is_empty() {
            continue;
        }
        let first_ascii = piece.chars().next().is_some_and(|c| c.is_ascii_alphanumeric());
        if prev_ascii_word && first_ascii && !out.ends_with(' ') {
            out.push(' ');
        }
        out.push_str(piece);
        prev_ascii_word = piece.chars().last().is_some_and(|c| c.is_ascii_alphanumeric());
    }
    out.trim().to_owned()
}

pub(super) async fn update_session_transcript_core(
    state: &VideoStudioState,
    plan_id: &str,
    asset_id: Option<&str>,
    transcript: Transcript,
    audio_profile: Option<AudioProfile>,
) -> Result<PlanSnapshot, EditError> {
    let target_asset = asset_id
        .map(str::trim)
        .filter(|s| !s.is_empty() && *s != PRIMARY_ASSET_ID)
        .map(str::to_owned);
    let (snap, _) = transact(state, plan_id, move |loaded| {
        let mut record =
            loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        let mut active_req = record.active_request();
        let previous_tokens = effective_transcript(&record, &active_req).tokens.clone();
        let mut needs_rebuild = false;
        if let Some(aid) = target_asset {
            if let Some(asset) = record.assets.iter_mut().find(|a| a.asset_id == aid) {
                if let Some(profile) = audio_profile {
                    asset.audio_profile = Some(profile);
                }
            }
            record.asset_transcripts.insert(aid.clone(), transcript);
            if active_req
                .audio_tracks
                .iter()
                .any(|t| t.role == AudioTrackRole::Voiceover && t.asset_id == aid)
            {
                needs_rebuild = true;
            }
        } else {
            record.transcript = transcript;
            needs_rebuild = true;
        }
        hydrate_shot_cards_from_transcripts(
            &mut record.shot_cards,
            &record.transcript,
            &record.asset_transcripts,
        );
        if needs_rebuild {
            let prev_active = record.active_version;
            let next_ver = (record.versions.len() as u32) + 1;
            let effective = effective_transcript(&record, &active_req).clone();
            if effective.tokens != previous_tokens {
                active_req.token_corrections.clear();
                active_req.caption_translations.clear();
                active_req.translation_anchors.clear();
                active_req.caption_break_before.clear();
            }
            let new_plan = build_plan_with_assets(
                record.plan_id.clone(),
                next_ver,
                &record.probe,
                &record.assets,
                &effective,
                &active_req,
            );
            record.requests.push(active_req);
            record.redo_versions.clear();
            record.versions.push(new_plan);
            record.parent_versions.push(Some(prev_active));
            record.active_version = next_ver;
        }
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        let snap = snapshot(&record, record.active_version)?;
        Ok((record, snap, ()))
    })
    .await?;
    Ok(snap)
}

// The fileRef is a capability from the native send, not a self-asserted
// session ID or a raw filesystem pathname.
pub(super) async fn handle_media_listen(state:&VideoStudioState,id:Value,args:Value)->mcp::McpReply{
    let range=match ListenRange::parse(&args){Ok(v)=>v,Err(e)=>return mcp::mcp_tool_text(id,e.into(),true)};
    let Some(token)=args["fileRef"].as_str() else{return mcp::mcp_tool_text(id,"Use the fileRef supplied with the attachment".into(),true)};
    let Some(source)=crate::services::attachment_resources::media::resolve(&state.home_dir,&state.workspace_root,token) else{
        return mcp::mcp_tool_text(id,"Media attachment no longer available".into(),true);
    };
    let req=TranscribeRequest{plan_id:None,asset_id:None,source_uri:None,file_path:Some(source.path.clone()),scoped_source:Some(source),
        language:args["language"].as_str().filter(|s|!s.trim().is_empty()).unwrap_or("zh").to_owned(),save_audio:false,prefer_offline:true,listen:Some(range)};
    perform_listen(state,id,None,req,range).await
}

async fn perform_listen(state:&VideoStudioState,id:Value,plan:Option<EditPlan>,req:TranscribeRequest,range:ListenRange)->mcp::McpReply{
    match jobs::transcribe_media(state,plan,req).await{
        Ok(receipt)=>range.respond(id,receipt),
        Err((_,err))=>mcp::mcp_tool_text(id,err,true),
    }
}

pub(super) async fn handle_transcribe_media_mcp(
    state: &VideoStudioState,
    id: Value,
    args: Value,
) -> mcp::McpReply {
    let listen = if args["action"] == "listen_audio" {
        match ListenRange::parse(&args) {
            Ok(range) => Some(range),
            Err(e) => return mcp::mcp_tool_text(id, e.into(), true),
        }
    } else { None };
    let file_path = args
        .get("filePath")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    let language = args
        .get("language")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("zh")
        .to_owned();
    let save_audio = args.get("saveAudio").and_then(Value::as_bool).unwrap_or(true);
    let prefer_offline = args.get("preferOffline").and_then(Value::as_bool).unwrap_or(true);
    let update_session = args.get("updateSession").and_then(Value::as_bool).unwrap_or(true);
    let include_srt = args.get("includeSrt").and_then(Value::as_bool).unwrap_or(true);
    let srt_output_path = args
        .get("srtOutputPath")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    if srt_output_path.as_deref().is_some_and(|p| p.contains('\0')) {
        return mcp::mcp_tool_text(id, "Invalid srtOutputPath".to_owned(), true);
    }
    let save_srt = args
        .get("saveSrt")
        .and_then(Value::as_bool)
        .unwrap_or(include_srt || srt_output_path.is_some());
    let asset_id = args
        .get("assetId")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);

    let (plan_id_opt, plan_opt, source_uri_opt) = if let Some(ref path) = file_path {
        if path.contains('\0') {
            return mcp::mcp_tool_text(id, "Invalid filePath".to_owned(), true);
        }
        (None, None, None)
    } else {
        let plan_id = match resolve_target_plan_id(state, &args).await {
            Ok(pid) => pid,
            Err(err) => {
                return mcp::mcp_tool_text(
                    id,
                    format!("{err}（也可直接传 filePath 对本地视频或音频离线提取音频并转文字）"),
                    true,
                );
            }
        };
        let rec = match required_record(state, &plan_id).await {
            Ok(r) => r,
            Err((_, err)) => return mcp::mcp_tool_text(id, err, true),
        };
        let Some(plan) = rec.active_plan().cloned() else {
            return mcp::mcp_tool_text(id, "Active video version missing".to_owned(), true);
        };
        let uri = if let Some(ref aid) = asset_id {
            if aid == PRIMARY_ASSET_ID {
                plan.probe.content_uri.clone()
            } else {
                match plan.assets.iter().find(|a| a.asset_id == *aid) {
                    Some(asset) => asset.probe.content_uri.clone(),
                    None => {
                        return mcp::mcp_tool_text(
                            id,
                            format!("Asset not found in session: {aid}"),
                            true,
                        );
                    }
                }
            }
        } else {
            plan.probe.content_uri.clone()
        };
        (Some(plan_id), Some(plan), uri)
    };

    let req = TranscribeRequest {
        plan_id: plan_id_opt.clone(),
        asset_id: asset_id.clone(),
        source_uri: source_uri_opt,
        file_path: file_path.clone(),
        scoped_source: None,
        language,
        save_audio: listen.is_none() && save_audio,
        listen,
        prefer_offline,
    };

    if let Some(range)=listen {return perform_listen(state,id,plan_opt,req,range).await;}
    let receipt = match jobs::transcribe_media(state, plan_opt, req).await {
        Ok(r) => r,
        Err((_, err)) => return mcp::mcp_tool_text(id, err, true),
    };

    let plain_text = assemble_plain_text(&receipt.transcript, &receipt.plain_text);
    let packed = pack_transcript(&receipt.transcript, 500);
    let word_count = receipt
        .transcript
        .tokens
        .iter()
        .filter(|t| t.kind != TokenKind::Silence && !t.text.trim().is_empty())
        .count();

    let mut updated_version: Option<u32> = None;
    let mut session_sheet = None;
    if update_session {
        if let Some(ref pid) = plan_id_opt {
            if !receipt.transcript.tokens.is_empty() {
                match update_session_transcript_core(
                    state,
                    pid,
                    asset_id.as_deref(),
                    receipt.transcript.clone(),
                    receipt.audio_profile.clone(),
                )
                .await
                {
                    Ok(snap) => {
                        updated_version = Some(snap.active_version);
                        if asset_id.as_deref().unwrap_or(PRIMARY_ASSET_ID) == PRIMARY_ASSET_ID
                            && !snap.plan.captions.is_empty() {
                            session_sheet = Some(layout_edits::caption_sheet(&snap.plan));
                        }
                    }
                    Err((_, error)) => return mcp::mcp_tool_text(id, error, true),
                }
            }
        }
    }

    let mut notes: Vec<String> = receipt.note.into_iter().filter(|s| !s.trim().is_empty()).collect();
    let mut srt_text: Option<String> = None;
    let mut srt_file_path: Option<String> = None;
    let captions = build_transcript_captions(
        &receipt.transcript.tokens,
        receipt.duration_ms,
        DEFAULT_SRT_MAX_UNITS_PER_LINE,
    );
    if include_srt || save_srt {
        if !captions.is_empty() {
            let rendered = render_srt(&captions);
            if save_srt {
                match persist_srt_file(
                    state,
                    srt_output_path.as_deref(),
                    file_path.as_deref(),
                    plan_id_opt.as_deref(),
                    asset_id.as_deref(),
                    &rendered,
                )
                .await
                {
                    Ok(saved) => srt_file_path = Some(saved.to_string_lossy().into_owned()),
                    Err(err) => notes.push(format!("未能写入 .srt 文件：{err}")),
                }
            }
            if include_srt {
                srt_text = Some(rendered);
            }
        }
    }

    let mut payload = json!({
        "engine": receipt.engine,
        "durationMs": receipt.duration_ms,
        "tokenCount": word_count,
        "text": plain_text,
        "packedTranscript": packed.markdown,
    });
    payload["captionCount"] = json!(captions.len());
    payload["captionSheet"] = layout_edits::numbered_cues(&captions);
    if let Some(sheet) = session_sheet {
        payload["outputCaptionSheet"] = sheet;
    }
    if let Some(srt) = srt_text {
        payload["srt"] = json!(srt);
    }
    if let Some(srt_path) = srt_file_path {
        payload["srtFilePath"] = json!(srt_path);
    }
    if let Some(pid) = plan_id_opt {
        payload["planId"] = json!(pid);
    }
    if let Some(aid) = asset_id {
        payload["assetId"] = json!(aid);
    }
    if let Some(fp) = file_path {
        payload["sourceFilePath"] = json!(fp);
    }
    if let Some(audio_path) = receipt.audio_file_path {
        payload["audioFilePath"] = json!(audio_path);
    }
    if let Some(audio_uri) = receipt.audio_uri {
        payload["audioUri"] = json!(audio_uri);
    }
    if let Some(size) = receipt.audio_size_bytes {
        payload["audioSizeBytes"] = json!(size);
    }
    if let Some(dbfs) = receipt.peak_dbfs {
        payload["peakDbfs"] = json!(dbfs);
    }
    if let Some(ver) = updated_version {
        payload["updatedSession"] = json!(true);
        payload["activeVersion"] = json!(ver);
    }
    if !notes.is_empty() {
        payload["note"] = json!(notes.join(" "));
    }
    mcp::mcp_tool_json(id, &payload, false)
}

fn sanitize_file_stem(raw: &str) -> String {
    let cleaned: String = raw
        .chars()
        .map(|c| {
            if c.is_alphanumeric() || matches!(c, '-' | '_') || c as u32 >= 0x4E00 {
                c
            } else {
                '_'
            }
        })
        .collect();
    let trimmed = cleaned.trim_matches('_');
    if trimmed.is_empty() {
        "subtitles".to_owned()
    } else {
        trimmed.chars().take(64).collect()
    }
}

async fn persist_srt_file(
    state: &VideoStudioState,
    explicit_path: Option<&str>,
    source_file_path: Option<&str>,
    plan_id: Option<&str>,
    asset_id: Option<&str>,
    srt_content: &str,
) -> std::io::Result<PathBuf> {
    if let Some(explicit) = explicit_path {
        let target = PathBuf::from(explicit);
        if let Some(parent) = target.parent().filter(|p| !p.as_os_str().is_empty()) {
            tokio::fs::create_dir_all(parent).await?;
        }
        tokio::fs::write(&target, srt_content.as_bytes()).await?;
        return Ok(target);
    }

    if let Some(fp) = source_file_path {
        let src_path = Path::new(fp);
        if let Some(parent) = src_path.parent().filter(|p| !p.as_os_str().is_empty()) {
            if tokio::fs::metadata(parent).await.map(|m| m.is_dir()).unwrap_or(false) {
                let sibling = src_path.with_extension("srt");
                if tokio::fs::write(&sibling, srt_content.as_bytes()).await.is_ok() {
                    return Ok(sibling);
                }
            }
        }
    }

    let subtitles_dir = state.store_dir.join("subtitles");
    tokio::fs::create_dir_all(&subtitles_dir).await?;
    let stem = if let Some(fp) = source_file_path {
        Path::new(fp)
            .file_stem()
            .and_then(|s| s.to_str())
            .map(sanitize_file_stem)
            .unwrap_or_else(|| "subtitles".to_owned())
    } else {
        let pid = sanitize_file_stem(plan_id.unwrap_or("session"));
        let aid = sanitize_file_stem(asset_id.unwrap_or(PRIMARY_ASSET_ID));
        format!("{pid}_{aid}")
    };
    let target = subtitles_dir.join(format!("{stem}.srt"));
    tokio::fs::write(&target, srt_content.as_bytes()).await?;
    Ok(target)
}

#[cfg(test)]
mod tests;
