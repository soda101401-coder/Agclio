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

// The header shares the record's atomic rename. Older readers ignore the extra field.
#[derive(Serialize)]
struct StoredSession<'a> {
    #[serde(rename = "_summary")]
    summary: SessionSummary,
    #[serde(flatten)]
    record: &'a SessionRecord,
}

pub(super) fn write_record(writer: impl io::Write, record: &SessionRecord) -> io::Result<()> {
    serde_json::to_writer(
        writer,
        &StoredSession {
            summary: session_summary_from(record),
            record,
        },
    )
    .map_err(io::Error::other)
}

fn read_summary(dir: &Path, id: &str) -> Option<SessionSummary> {
    use io::Read;
    let mut reader = io::BufReader::new(fs::File::open(dir.join(format!("{id}.json"))).ok()?);
    const PREFIX: &[u8] = br#"{"_summary":"#;
    let mut prefix = [0; PREFIX.len()];
    if reader.read_exact(&mut prefix).is_ok() && prefix == PREFIX {
        let mut de = serde_json::Deserializer::from_reader(reader);
        if let Ok(summary) = SessionSummary::deserialize(&mut de) {
            return (summary.plan_id == id).then_some(summary);
        }
    }
    // Legacy drafts gain the header on the next edit. Do not cache a full history on list.
    let record = load_record_blocking(dir, id).ok()??;
    (record.plan_id == id).then(|| session_summary_from(&record))
}

pub(super) async fn list_session_summaries(state: &VideoStudioState) -> Vec<SessionSummary> {
    let dir = state.store_dir.clone();
    let mut summaries: Vec<_> = state
        .sessions
        .lock()
        .await
        .values()
        .map(session_summary_from)
        .collect();
    let loaded: std::collections::HashSet<_> =
        summaries.iter().map(|s| s.plan_id.clone()).collect();
    let cold = tokio::task::spawn_blocking(move || {
        list_record_ids_blocking(&dir)
            .unwrap_or_default()
            .into_iter()
            .filter(|id| !loaded.contains(id))
            .filter_map(|id| read_summary(&dir, &id))
            .collect::<Vec<_>>()
    })
    .await
    .unwrap_or_default();
    summaries.extend(cold);
    summaries.sort_by(|a, b| {
        b.updated_at_ms
            .cmp(&a.updated_at_ms)
            .then_with(|| b.plan_id.cmp(&a.plan_id))
    });
    summaries
}
