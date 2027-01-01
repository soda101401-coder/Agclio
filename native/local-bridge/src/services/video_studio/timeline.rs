use super::*;
use agclio_video_plan::{AssetKind, KeptSegment, MediaAsset};

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all="snake_case")]
pub(super) enum Sampling { #[default] Sync, Nearest, Scene, Composition, Guided }
impl Sampling {
    pub(super) fn composed(self)->bool { matches!(self,Self::Composition|Self::Guided) }
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all="camelCase")]
pub(super) struct Sample {
    pub index:usize,
    pub requested_output_ms:u64,
    pub requested_source_ms:u64,
    pub source_start_ms:u64,
    pub source_end_ms:u64,
    pub output_start_ms:u64,
}

fn segment_at(plan:&EditPlan,out_ms:u64)->Option<&KeptSegment>{
    let i=plan.kept_segments.partition_point(|s| s.out_end_ms<=out_ms);
    plan.kept_segments.get(i).filter(|s|s.out_start_ms<=out_ms&&out_ms<s.out_end_ms)
}

pub(super) fn samples(plan:&EditPlan,times:&[u64])->Result<Vec<Sample>,EditError>{
    if times.is_empty() || times.len()>12 {
        return Err(edit_error(StatusCode::BAD_REQUEST,"Give 1–12 output-timeline frame times per contact sheet"));
    }
    map_samples(plan,times)
}

fn map_samples(plan:&EditPlan,times:&[u64])->Result<Vec<Sample>,EditError>{
    times.iter().enumerate().map(|(index,&output)|{
        let s=segment_at(plan,output).ok_or_else(||edit_error(StatusCode::BAD_REQUEST,format!("Output time {output}ms is outside a kept segment")))?;
        let source = s.source_at_output(output).min(s.src_end_ms.saturating_sub(1));
        if source>=s.src_end_ms { return Err(edit_error(StatusCode::INTERNAL_SERVER_ERROR,"Inconsistent source timeline")); }
        Ok(Sample{index,requested_output_ms:output,requested_source_ms:source,source_start_ms:s.src_start_ms,source_end_ms:s.src_end_ms,output_start_ms:s.out_start_ms})
    }).collect()
}

/// Coarse bounded source survey across the actual requested output range.
pub(super) fn scene_samples(plan:&EditPlan,start:u64,end:u64)->Result<Vec<Sample>,EditError>{
    if start>=end || end>plan.stats.output_duration_ms {
        return Err(edit_error(StatusCode::BAD_REQUEST,"Scene overview needs a nonempty retained output range"));
    }
    let duration=end-start;
    let count=duration.div_ceil(500).clamp(1,48);
    // Uniform baseline over the range. Include real retained starts where they
    // fit the same budget; this gives short cut boundaries a chance to appear.
    let mut times:std::collections::BTreeSet<u64>=(0..count).map(|i|start+((duration as u128*i as u128/count as u128) as u64)).collect();
    let first=plan.kept_segments.partition_point(|s|s.out_end_ms<=start);
    for seg in plan.kept_segments[first..].iter().take_while(|s|s.out_start_ms<end) {
        if times.len()>=48 {break;}
        times.insert(seg.out_start_ms.max(start));
    }
    map_samples(plan,&times.into_iter().collect::<Vec<_>>())
}

pub(super) fn resolve_visual_asset<'a>(plan:&'a EditPlan, asset_id:&str)->Result<&'a MediaAsset,EditError>{
    let asset = plan.assets.iter().find(|a| a.asset_id == asset_id)
        .ok_or_else(|| edit_error(StatusCode::NOT_FOUND, format!("Unknown assetId '{asset_id}'")))?;
    if asset.kind == AssetKind::Audio {
        return Err(edit_error(StatusCode::BAD_REQUEST, format!("Asset '{asset_id}' is audio-only and has no video frames")));
    }
    if asset.probe.duration_ms == 0 {
        return Err(edit_error(StatusCode::BAD_REQUEST, format!("Asset '{asset_id}' has zero video duration")));
    }
    Ok(asset)
}

pub(super) fn asset_samples(plan:&EditPlan,asset_id:&str,times:&[u64])->Result<Vec<Sample>,EditError>{
    if times.is_empty() || times.len()>12 {
        return Err(edit_error(StatusCode::BAD_REQUEST,"Give 1–12 source-timeline frame times per contact sheet"));
    }
    let asset=resolve_visual_asset(plan,asset_id)?;
    let dur=asset.probe.duration_ms;
    times.iter().enumerate().map(|(index,&t)|{
        if t>=dur {
            return Err(edit_error(StatusCode::BAD_REQUEST,format!("Asset '{asset_id}' time {t}ms exceeds duration {dur}ms")));
        }
        Ok(Sample{index,requested_output_ms:t,requested_source_ms:t,source_start_ms:0,source_end_ms:dur,output_start_ms:0})
    }).collect()
}

pub(super) fn asset_scene_samples(plan:&EditPlan,asset_id:&str,start:u64,end:u64)->Result<Vec<Sample>,EditError>{
    let asset=resolve_visual_asset(plan,asset_id)?;
    let dur=asset.probe.duration_ms;
    if start>=end || end>dur {
        return Err(edit_error(StatusCode::BAD_REQUEST,format!("Asset '{asset_id}' scene overview range must be within 0–{dur}ms")));
    }
    let span=end-start;
    let count=span.div_ceil(500).clamp(1,48);
    let times:Vec<u64>=(0..count).map(|i|start+((span as u128*i as u128/count as u128) as u64)).collect();
    times.into_iter().enumerate().map(|(index,t)|{
        Ok(Sample{index,requested_output_ms:t,requested_source_ms:t,source_start_ms:0,source_end_ms:dur,output_start_ms:0})
    }).collect()
}

/// First-pass source recognition, not detailed scene inspection. The user
/// can request a denser sceneOverview or exact timestamps for uncertain spans.
pub(super) const QUICK_SURVEY_INTERVAL_MS:u64=1000;
pub(super) const QUICK_SURVEY_MAX_SAMPLES:u64=12;

pub(super) fn quick_survey_times(duration:u64)->Result<Vec<u64>,EditError>{
    if duration==0 {
        return Err(edit_error(StatusCode::BAD_REQUEST,"Quick survey needs a nonempty source"));
    }
    let count=duration.div_ceil(QUICK_SURVEY_INTERVAL_MS).clamp(1,QUICK_SURVEY_MAX_SAMPLES);
    // Cover the whole asset even at the long-clip cap. Request the final valid
    // source timestamp rather than leaving an unobserved tail of up to one
    // stride. A subsecond clip has only one budgeted sample, at its end.
    if count==1 {return Ok(vec![duration-1]);}
    Ok((0..count).map(|i|((duration-1) as u128*i as u128/(count-1) as u128) as u64).collect())
}

pub(super) fn asset_quick_survey_samples(plan:&EditPlan,asset_id:&str)->Result<Vec<Sample>,EditError>{
    let duration=resolve_visual_asset(plan,asset_id)?.probe.duration_ms;
    asset_samples(plan,asset_id,&quick_survey_times(duration)?)
}

/// Compact ranged rows on the immutable output timeline. Column names are sent once.
pub(super) fn page(plan:&EditPlan,start:Option<u64>,end:Option<u64>,limit:Option<usize>)->Result<Value,EditError>{
    let duration=plan.stats.output_duration_ms;
    let start=start.unwrap_or(0);
    let end=end.unwrap_or(duration);
    if start>end||end>duration{return Err(edit_error(StatusCode::BAD_REQUEST,
        format!("Output timeline range must be within 0–{duration}ms")));}
    let limit=limit.unwrap_or(32).clamp(1,256);
    let from=plan.kept_segments.partition_point(|s|s.out_end_ms<=start);
    let matching=plan.kept_segments[from..].iter().take_while(|s|s.out_start_ms<end);
    let mut rows=Vec::new();let mut next=None;
    if start!=end {
        for seg in matching {
            if rows.len()==limit {next=Some(seg.out_start_ms);break;}
            rows.push(json!([seg.index,seg.asset_id,seg.src_start_ms,seg.src_end_ms,seg.out_start_ms,seg.out_end_ms,
                seg.speed,seg.scale,seg.focus_x,seg.focus_y,seg.audio_fade_ms,seg.speed_changes.len(),seg.crop_rect]));
        }
    }
    Ok(json!({"version":plan.version,"timeUnit":"ms","rangeType":"output","startMs":start,"endMs":end,
        "segmentCount":plan.kept_segments.len(),"columns":["id","assetId","sourceStartMs","sourceEndMs","outputStartMs","outputEndMs","speed","scale","focusX","focusY","audioFadeMs","speedChangeCount","cropRect"],
        "rows":rows,"nextStartMs":next}))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn fast_survey_counts_and_covers_entire_source() {
        for (duration,count) in [(1,1),(999,1),(1000,1),(1001,2),(9999,10),(10000,10),
            (10001,11),(12000,12),(12001,12),(120000,12),(u64::MAX,12)] {
            let times=quick_survey_times(duration).unwrap();
            assert_eq!(times.len(),count,"duration={duration}");
            assert_eq!(times.last(),Some(&(duration-1)));
            assert!(times.windows(2).all(|pair|pair[0]<pair[1]));
            assert!(times.iter().all(|t|*t<duration));
            if count>1 {assert_eq!(times[0],0);}
        }
        assert!(quick_survey_times(0).is_err());
    }

    #[tokio::test]
    async fn timeline_reads_real_segments_and_maps_boundaries_without_reloading_version(){
        let dir=tempfile::tempdir().unwrap();
        let state=crate::services::video_studio::tests::test_state(dir.path());
        crate::services::video_studio::tests::seed(&state,"p").await;
        let record=required_record(&state,"p").await.unwrap();
        let plan=record.plan(1).unwrap();
        let seg=&plan.kept_segments[0];
        let s=samples(plan,&[seg.out_start_ms,seg.out_end_ms-1]).unwrap();
        assert_eq!(s[0].requested_source_ms,seg.src_start_ms);
        assert_eq!(s[1].requested_source_ms,seg.src_end_ms-1);
        assert!(samples(plan,&[plan.stats.output_duration_ms]).is_err());
        let page=page(plan,None,None,Some(1)).unwrap();
        assert_eq!(page["rows"].as_array().unwrap().len(),1);
        if plan.kept_segments.len()>1{assert_eq!(page["nextStartMs"],plan.kept_segments[1].out_start_ms);}
    }
}
