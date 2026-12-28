//! Resolve manual timeline coordinates against the actual active immutable plan
//! while holding the existing project mutation transaction.
use super::*;
use agclio_video_plan::{RangeAction,RangeTimeline,TimelineRangeEdit};
use agclio_video_plan::timeline_ranges::overlay;

fn valid(r:&TimelineRangeEdit,duration:u64)->Result<(),EditError>{
    if r.start_ms>=r.end_ms || r.end_ms>duration {
        return Err(edit_error(StatusCode::BAD_REQUEST,format!("Time range must be nonempty and within 0–{duration}ms")));
    }
    Ok(())
}

pub(super) fn normalize_initial(req:&mut EditRequest,duration:u64)->Result<(),EditError>{
    let mut normalized=Vec::new();
    for r in req.range_edits.drain(..) {
        if r.timeline!=RangeTimeline::Source {
            return Err(edit_error(StatusCode::BAD_REQUEST,"Initial range coordinates must use source time"));
        }
        valid(&r,duration)?;
        overlay(&mut normalized,r);
    }
    req.range_edits=normalized;
    Ok(())
}

pub(super) fn resolve_patches(patches:Vec<EditPatch>,active:&EditPlan)->Result<Vec<EditPatch>,EditError>{
    // All output coordinates in this batch refer to the same pre-edit version.
    // Source operations retain their absolute media coordinates.
    let expected=patches.iter().find_map(|p|p.expected_version);
    let mut resolved=Vec::with_capacity(patches.len());
    for mut patch in patches {
        if patch.expected_version.or(expected).is_some_and(|v| v!=active.version) {
            return Err(edit_error(StatusCode::CONFLICT,format!("Timeline version changed to {}; inspect it before applying these coordinates",active.version)));
        }
        let mut source=Vec::new();
        for edit in patch.range_edits.drain(..) {
            if edit.timeline==RangeTimeline::Source {
                valid(&edit,active.probe.duration_ms)?;
                source.push(edit);
                continue;
            }
            if expected.is_none() {
                return Err(edit_error(StatusCode::BAD_REQUEST,"Output time ranges require expectedVersion from video_inspect"));
            }
            valid(&edit,active.stats.output_duration_ms)?;
            let begin=active.kept_segments.partition_point(|s|s.out_end_ms<=edit.start_ms);
            let pieces: Vec<_> = active.kept_segments[begin..].iter()
                .take_while(|s|s.out_start_ms<edit.end_ms)
                .filter(|s| s.is_primary_asset())
                .filter_map(|s|{
                    let start=s.out_start_ms.max(edit.start_ms);
                    let end=s.out_end_ms.min(edit.end_ms);
                    if start >= end { return None; }
                    let speed = s.speed.clamp(0.25, 4.0) as f64;
                    let src_start = if (s.speed - 1.0).abs() < 1e-4 {
                        s.src_start_ms + (start - s.out_start_ms)
                    } else {
                        (s.src_start_ms + (((start - s.out_start_ms) as f64) * speed).round() as u64).min(s.src_end_ms)
                    };
                    let src_end = if (s.speed - 1.0).abs() < 1e-4 {
                        s.src_start_ms + (end - s.out_start_ms)
                    } else {
                        (s.src_start_ms + (((end - s.out_start_ms) as f64) * speed).round() as u64).min(s.src_end_ms)
                    };
                    (src_start < src_end).then(|| TimelineRangeEdit::source(edit.action, src_start, src_end))
                }).collect();
            if pieces.is_empty(){return Err(edit_error(StatusCode::BAD_REQUEST,"Output range does not intersect a retained primary segment"));}
            // Restore across a join includes omitted source between the two
            // retained endpoints. Guard against reordered segments where first > last.
            if edit.action==RangeAction::Restore {
                let first=pieces[0];
                let last=pieces[pieces.len()-1];
                if first.start_ms < last.end_ms {
                    source.push(TimelineRangeEdit::source(edit.action,first.start_ms,last.end_ms));
                } else {
                    source.extend(pieces);
                }
            }else{source.extend(pieces);}
        }
        patch.range_edits=source;
        resolved.push(patch);
    }
    Ok(resolved)
}
