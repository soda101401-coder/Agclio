use super::*;
use crate::model::TokenKind;

fn token(id: usize, start: u64, end: u64, kind: TokenKind) -> Token {
    Token {
        id,
        text: String::new(),
        start_ms: start,
        end_ms: end,
        kind,
        deleted: false,
        confidence: None,
        reason: None,
        timing_accuracy: Some("vad".into()),
    }
}

fn probe(duration_ms: u64) -> MediaProbe {
    MediaProbe { duration_ms, width: 1080, height: 1920, fps: 30.0, has_audio: true,
        is_hdr: false, rotation_degrees: 0, file_name: "vad.mp4".into(), content_uri: None , file_size_bytes: None, content_hash: None}
}

fn alternating() -> Transcript {
    Transcript { language: "zh".into(), tokens: vec![
        token(0, 0, 1000, TokenKind::Word),
        token(1, 1000, 4000, TokenKind::Silence),
        token(2, 4000, 5009, TokenKind::Word),
    ] }
}

#[test]
fn explicit_vad_pause_keeps_the_existing_60_40_beat_and_clamps_to_media() {
    let plan = build_plan("p", 1, &probe(5000), &alternating(), &EditRequest::default());
    assert_eq!(plan.stats.pause_cuts, 1);
    assert_eq!(plan.kept_segments.len(), 2);
    assert_eq!(plan.kept_segments[0].src_end_ms, 1132);
    assert_eq!(plan.kept_segments[1].src_start_ms, 3912);
    assert_eq!(plan.kept_segments[1].src_end_ms, 5000);
    assert_eq!(plan.stats.output_duration_ms, 2220);
    assert!(plan.tokens[1].deleted);
    assert_eq!(plan.tokens[1].reason.as_deref(), Some("pause"));
    assert_eq!(plan.tokens[2].end_ms, 5000);
    assert!(plan.captions.is_empty());
}

#[test]
fn disabled_or_manually_restored_vad_pause_keeps_full_media() {
    let mut req = EditRequest::default();
    req.remove_pauses = false;
    let plan = build_plan("p", 1, &probe(5000), &alternating(), &req);
    assert_eq!(plan.stats.output_duration_ms, 5000);
    assert!(!plan.tokens[1].deleted);
    req.remove_pauses = true;
    req.restore_token_ids = vec![1];
    let restored = build_plan("p", 2, &probe(5000), &alternating(), &req);
    assert_eq!(restored.stats.output_duration_ms, 5000);
    assert!(!restored.tokens[1].deleted);
}

#[test]
fn short_pause_and_all_silence_are_not_removed_automatically() {
    let short = Transcript { language: "zh".into(), tokens: vec![
        token(0, 0, 1000, TokenKind::Word),
        token(1, 1000, 1300, TokenKind::Silence),
        token(2, 1300, 2000, TokenKind::Word),
    ] };
    assert_eq!(build_plan("p", 1, &probe(2000), &short, &EditRequest::default()).stats.output_duration_ms, 2000);
    let silence = Transcript { language: "zh".into(), tokens: vec![token(0, 0, 5009, TokenKind::Silence)] };
    assert_eq!(build_plan("p", 1, &probe(5000), &silence, &EditRequest::default()).stats.output_duration_ms, 5000);
}

#[test]
fn source_ranges_cut_and_restore_exact_nonverbal_media_without_padding() {
    let probe = MediaProbe { duration_ms: 10_000, width: 1920,height:1080,fps:30.0,has_audio:false,is_hdr:false,rotation_degrees:0,file_name:"silent.mp4".into(),content_uri:None , file_size_bytes: None, content_hash: None};
    let t=Transcript { language:"zh".into(),tokens:vec![] };
    let mut req=EditRequest::default();
    req.apply_patch(serde_json::from_value(serde_json::json!({"rangeEdits":[
        {"action":"cut","startMs":2000,"endMs":6000},
        {"action":"restore","startMs":3000,"endMs":5000},
        {"action":"cut","startMs":4000,"endMs":4500}
    ]})).unwrap());
    let p=build_plan("range",1,&probe,&t,&req);
    let pts:Vec<_>=p.kept_segments.iter().map(|s|(s.src_start_ms,s.src_end_ms,s.out_start_ms,s.out_end_ms)).collect();
    assert_eq!(pts,vec![(0,2000,0,2000),(3000,4000,2000,3000),(4500,5000,3000,3500),(6000,10000,3500,7500)]);
    assert_eq!(p.stats.output_duration_ms,7500);
}

#[test]
fn explicit_partial_word_range_does_not_emit_a_complete_deleted_subtitle() {
    let probe=MediaProbe{duration_ms:3000,width:1920,height:1080,fps:30.0,has_audio:true,is_hdr:false,rotation_degrees:0,file_name:"speech.mp4".into(),content_uri:None, file_size_bytes: None, content_hash: None};
    let transcript=Transcript{language:"en".into(),tokens:vec![
        Token{id:1,text:"hello".into(),start_ms:100,end_ms:900,kind:TokenKind::Word,deleted:false,confidence:None,reason:None,timing_accuracy:None},
        Token{id:2,text:"world".into(),start_ms:1000,end_ms:2100,kind:TokenKind::Word,deleted:false,confidence:None,reason:None,timing_accuracy:None},
    ]};
    let mut req=EditRequest::default();
    req.apply_patch(serde_json::from_value(serde_json::json!({"rangeEdits":[{"action":"cut","startMs":100,"endMs":500}]})).unwrap());
    let p=build_plan("words",1,&probe,&transcript,&req);
    assert_eq!(p.tokens[0].reason.as_deref(),Some("partial_range_cut"));
    assert!(p.captions.iter().all(|c|!c.token_ids.contains(&1) && c.out_end_ms<=p.stats.output_duration_ms));
    assert!(p.captions.iter().any(|c|c.token_ids.contains(&2)));
    req.apply_patch(serde_json::from_value(serde_json::json!({"rangeEdits":[{"action":"restore","startMs":100,"endMs":500}]})).unwrap());
    let restored=build_plan("words",2,&probe,&transcript,&req);
    assert!(restored.captions.iter().any(|c|c.token_ids.contains(&1)));
}

#[test]
fn entire_explicit_cut_stays_empty_instead_of_restoring_the_source() {
    let probe=MediaProbe{duration_ms:1000,width:1920,height:1080,fps:30.0,has_audio:false,is_hdr:false,rotation_degrees:0,file_name:"silent.mp4".into(),content_uri:None, file_size_bytes: None, content_hash: None};
    let t=Transcript{language:"en".into(),tokens:vec![]};
    let mut req=EditRequest::default();
    req.apply_patch(serde_json::from_value(serde_json::json!({"rangeEdits":[{"action":"cut","startMs":0,"endMs":1000}]})).unwrap());
    assert_eq!(build_plan("blank",1,&probe,&t,&req).stats.output_duration_ms,0);
    req.apply_patch(serde_json::from_value(serde_json::json!({"clearRangeEdits":true})).unwrap());
    assert_eq!(build_plan("blank",2,&probe,&t,&req).stats.output_duration_ms,1000);
}
