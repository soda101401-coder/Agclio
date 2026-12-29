use crate::breaks::{contains_cjk, visual_units};
use crate::model::{AudioTrackClip, CaptionEvent, EditRequest, KeptSegment, PlanStats, Token};
const MAX_CJK_CPS: f32 = 13.0;
const MAX_LATIN_CPS: f32 = 20.0;
const MIN_COMFORTABLE_CUE_MS: u64 = 300;

pub(super) fn build(
    tokens: &[Token],
    segments: &[KeptSegment],
    tracks: &[AudioTrackClip],
    req: &EditRequest,
    limit: usize,
    stats: &mut PlanStats,
) -> Vec<CaptionEvent> {
    let layout = req.caption_style.as_ref().and_then(|s| s.layout);
    let limit = layout.map_or(limit, |l| l.line_units().min(limit));
    let mut captions = crate::captions::build_events(
        tokens,
        segments,
        tracks,
        req.caption_preset,
        limit,
        &req.caption_break_before,
        &req.token_corrections,
    );
    if req.show_bilingual_captions && !req.caption_translations.is_empty() {
        for cue in &mut captions {
            if let Some(sec) = req.caption_translations.get(&cue.index) {
                let trimmed = sec.trim();
                if !trimmed.is_empty() {
                    cue.secondary_text = Some(trimmed.to_owned());
                }
            }
        }
    }
    // Subtitle QC checks: reading speed (CPS) & flash-cue guard.
    let mut fast_cues = 0usize;
    let mut flash_cues = 0usize;
    for cue in &captions {
        let dur_ms = cue.out_end_ms.saturating_sub(cue.out_start_ms);
        if dur_ms < MIN_COMFORTABLE_CUE_MS {
            flash_cues += 1;
        }
        if dur_ms > 0 {
            let cps = visual_units(&cue.text) / (dur_ms as f32 / 1000.0);
            let limit = if contains_cjk(&cue.text) {
                MAX_CJK_CPS
            } else {
                MAX_LATIN_CPS
            };
            if cps > limit {
                fast_cues += 1;
            }
        }
    }
    if fast_cues > 0 {
        stats.warnings.push(format!(
            "{fast_cues} subtitle cue(s) exceed comfortable reading speed; consider shorter lines or slower pacing."
        ));
    }
    if flash_cues > 0 {
        stats.warnings.push(format!(
            "{flash_cues} subtitle cue(s) are shorter than {MIN_COMFORTABLE_CUE_MS}ms."
        ));
    }

    captions
}
