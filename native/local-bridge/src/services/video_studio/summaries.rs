use super::*;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct SessionSummary {
    pub(super) plan_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(super) title: Option<String>,
    pub(super) file_name: String,
    pub(super) content_uri: Option<String>,
    pub(super) active_version: u32,
    pub(super) version_count: usize,
    pub(super) source_duration_ms: u64,
    pub(super) output_duration_ms: u64,
    pub(super) saved_ms: u64,
    pub(super) saved_ratio: f32,
    pub(super) segment_count: usize,
    pub(super) style: agclio_video_plan::EditStyle,
    pub(super) aspect_ratio: agclio_video_plan::AspectRatio,
    pub(super) caption_preset: agclio_video_plan::CaptionPreset,
    pub(super) updated_at_ms: i64,
}

pub(super) fn session_summary_from(rec: &SessionRecord) -> SessionSummary {
    let active = rec.active_plan();
    SessionSummary {
        plan_id: rec.plan_id.clone(),
        title: rec.title.clone(),
        file_name: rec.probe.file_name.clone(),
        content_uri: rec.probe.content_uri.clone(),
        active_version: rec.active_version,
        version_count: rec.versions.len(),
        source_duration_ms: active
            .map(|p| p.stats.source_duration_ms)
            .unwrap_or(rec.probe.duration_ms),
        output_duration_ms: active
            .map(|p| p.stats.output_duration_ms)
            .unwrap_or(rec.probe.duration_ms),
        saved_ms: active.map(|p| p.stats.saved_ms).unwrap_or(0),
        saved_ratio: active.map(|p| p.stats.saved_ratio).unwrap_or(0.0),
        segment_count: active.map(|p| p.stats.segment_count).unwrap_or(0),
        style: active
            .map(|p| p.style)
            .unwrap_or(agclio_video_plan::EditStyle::Natural),
        aspect_ratio: active
            .map(|p| p.aspect_ratio)
            .unwrap_or(agclio_video_plan::AspectRatio::Portrait9x16),
        caption_preset: active
            .map(|p| p.caption_preset)
            .unwrap_or(agclio_video_plan::CaptionPreset::Clean),
        updated_at_ms: rec.updated_at_ms,
    }
}

pub(super) async fn list_session_summaries(state:&VideoStudioState)->Result<session_store::DraftList,String> {
    let dir=state.store_dir.clone();
    // SQLite is the sole list authority, including the currently committed warm drafts.
    tokio::task::spawn_blocking(move ||session_store::list(&dir)).await
        .map_err(|e|format!("List video drafts task failed: {e}"))?
        .map_err(|e|format!("Failed to list video drafts: {e}"))
}
