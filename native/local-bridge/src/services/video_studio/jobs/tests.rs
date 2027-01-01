use super::*;
use crate::services::video_studio::tests::{test_state,seed};
const FIXTURE_JPEG:&str="/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAA0JCgsKCA0LCgsODg0PEyAVExISEyccHhcgLikxMC4pLSwzOko+MzZGNywtQFdBRkxOUlNSMj5aYVpQYEpRUk//2wBDAQ4ODhMREyYVFSZPNS01T09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT0//wAARCAAIAAgDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDJooor3zyj/9k=";
#[tokio::test]
async fn host_claims_fixed_version_once_and_reports_actual_file() {
    let dir=tempfile::tempdir().unwrap();
    let state=test_state(dir.path());
    seed(&state,"p").await;
    let job=enqueue(&state,"p",ExportBody{version:Some(1),resolution:"source".into(),include_srt:true,ai_interpolation:true,wait_seconds:None}).await.unwrap();
    assert_eq!(state.host_work.active_count(),1, "accepted but unclaimed export keeps host work");
    assert!(!state.host_work.close_if_idle(||true));
    apply_patch_core(&state,"p",EditPatch{caption_preset:Some(agclio_video_plan::CaptionPreset::Off),..Default::default()}).await.unwrap();
    assert!(host_authorized(&state,&HeaderMap::new()).is_err());
    let mut headers=HeaderMap::new();headers.insert("x-agclio-host-control","a".repeat(64).parse().unwrap());
    assert!(host_authorized(&state,&headers).is_ok());
    let claim=claim_core(&state,ClaimBody{worker_id:"owner".into(),job_id:None,kind:JobKind::Export}).await.unwrap().unwrap();
    assert_eq!(claim.plan.as_ref().unwrap().version,1);
    assert_eq!(state.host_work.active_count(),1);
    assert_eq!(claim.view.job_id,job.job_id);
    assert_eq!(serde_json::to_value(&claim).unwrap()["aiInterpolation"], true);
    let same=claim_core(&state,ClaimBody{worker_id:"owner".into(),job_id:None,kind:JobKind::Export}).await.unwrap().unwrap();
    assert_eq!(same.view.job_id,job.job_id);
    assert_eq!(same.plan.as_ref().unwrap().version,1);
    assert_eq!(claim.srt.as_deref(),Some(render_srt(&claim.plan.as_ref().unwrap().captions).as_str()));
    assert!(claim_core(&state,ClaimBody{worker_id:"other".into(),job_id:Some(job.job_id.clone()),kind:JobKind::Export}).await.unwrap().is_none());
    assert!(finish_core(&state,&job.job_id,FinishBody{worker_id:"other".into(),status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,error:None,visual:None}).await.is_err());
    assert!(finish_core(&state,&job.job_id,FinishBody{worker_id:"owner".into(),status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,error:None,visual:None}).await.is_err());
    let artifact=Artifact{file_uri:"content://agclio/video/actual.mp4".into(),size_bytes:100,duration_ms:1000,srt_uri:None,quality:None,qa:Some(ArtifactQa{passed:true,display_width:720,display_height:1280,..Default::default()})};
    let done=finish_core(&state,&job.job_id,FinishBody{worker_id:"owner".into(),status:JobStatus::Completed,voiceover:None,transcribe:None,artifact:Some(artifact.clone()),error:None,visual:None}).await.unwrap();
    assert_eq!(done.status,JobStatus::Completed);
    assert_eq!(state.host_work.active_count(),0);
    assert_eq!(done.artifact.unwrap().file_uri,artifact.file_uri);
    let record=required_record(&state,"p").await.unwrap();
    assert!(review_export(&state,&record,&job.job_id,Some(2),None,Sampling::Nearest).await.is_err());
    let reader=state.clone();
    let export_id=job.job_id.clone();
    let waiting=tokio::spawn(async move {
        review_export(&reader,&record,&export_id,Some(1),Some(vec![500]),Sampling::Nearest).await
    });
    let frames=tokio::time::timeout(std::time::Duration::from_secs(1),async {
        loop {
            if let Some(claim)=claim_core(&state,ClaimBody{worker_id:"review".into(),job_id:None,kind:JobKind::Frames}).await.unwrap() {
                break claim;
            }
            tokio::task::yield_now().await;
        }
    }).await.unwrap();
    assert_eq!(frames.export_uri.as_deref(),Some(artifact.file_uri.as_str()));
    assert_eq!(frames.view.version,1);
    let output=&frames.plan.as_ref().unwrap().assets[0].probe;
    assert_eq!((output.width,output.height,output.rotation_degrees),(720,1280,0));
    let visual=VisualReceipt{plan_id:"p".into(),version:1,mime_type:"image/jpeg".into(),
        image_data:FIXTURE_JPEG.into(),width:8,height:8,sampling:Sampling::Nearest,
        frames:vec![FrameInfo{caption_bounds:None,border_black_ratio:None,index:0,requested_output_ms:500,requested_source_ms:500,
            actual_source_ms:Some(510),actual_output_ms:Some(510),x:0,y:0,width:8,height:8}],
        scenes:vec![],asset_id:frames.asset_id};
    finish_core(&state,&frames.view.job_id,FinishBody{worker_id:"review".into(),
        status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,
        visual:Some(visual),error:None}).await.unwrap();
    assert_eq!(waiting.await.unwrap().unwrap().frames[0].actual_output_ms,Some(510));
    assert_eq!(state.host_work.active_count(),0);
    assert_eq!(cancel_core(&state,&job.job_id).await.unwrap().status,JobStatus::Completed);
}
#[tokio::test]
async fn model_rpc_to_host_handlers_to_model_completion() {
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
    async fn body(response:Response)->Value {
        let raw=axum::body::to_bytes(response.into_body(),1024*1024).await.unwrap();
        serde_json::from_slice(&raw).unwrap()
    }
    fn rpc(args:Value)->Json<Value>{Json(json!({"jsonrpc":"2.0","id":1,"method":"tools/call",
        "params":{"name":"video_export","arguments":args}}))}
    let response=mcp::video_mcp(State(state.clone()),HeaderMap::new(),rpc(json!({"planId":"p","version":1}))).await;
    let queued:Value=serde_json::from_str(body(response).await["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    let id=queued["jobId"].as_str().unwrap().to_owned();
    assert_eq!(queued["status"],"queued");
    let denied=claim(State(state.clone()),HeaderMap::new(),Json(ClaimBody{worker_id:"host".into(),job_id:Some(id.clone()),kind:JobKind::Export})).await;
    assert_eq!(denied.status(),StatusCode::FORBIDDEN);
    let mut headers=HeaderMap::new();headers.insert("x-agclio-host-control","a".repeat(64).parse().unwrap());
    let received=body(claim(State(state.clone()),headers.clone(),Json(ClaimBody{worker_id:"host".into(),job_id:Some(id.clone()),kind:JobKind::Export})).await).await;
    assert_eq!(received["job"]["version"],1);
    assert_eq!(received["job"]["plan"]["version"],1);
    let done=body(finish(State(state.clone()),headers,AxumPath(id.clone()),Json(FinishBody{worker_id:"host".into(),status:JobStatus::Completed,
        voiceover:None,transcribe:None,artifact:Some(Artifact{file_uri:"content://agclio/video/result".into(),size_bytes:101,duration_ms:2222,srt_uri:None,quality:None,qa:None}),error:None,visual:None})).await).await;
    assert_eq!(done["job"]["status"],"completed");
    let response=mcp::video_mcp(State(state),HeaderMap::new(),rpc(json!({"jobId":id}))).await;
    let result:Value=serde_json::from_str(body(response).await["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(result["artifact"]["fileUri"],"content://agclio/video/result");
    assert_eq!(result["status"],"completed");
}


#[tokio::test]
async fn bounded_frame_read_returns_one_real_jpeg_payload_to_waiting_rpc_lane() {
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
    let export=enqueue(&state,"p",ExportBody{version:None,resolution:"720p".into(),include_srt:false,ai_interpolation:false,wait_seconds:None}).await.unwrap();
    let copy=state.clone();
    let waiting=tokio::spawn(async move{
        mcp::video_mcp(State(copy),HeaderMap::new(),Json(json!({"jsonrpc":"2.0","id":9,
            "method":"tools/call","params":{"name":"video_inspect","arguments":{"planId":"p","version":1,"frameTimesMs":[0]}}}))).await
    });
    let claimed=tokio::time::timeout(std::time::Duration::from_secs(1),async{
        loop{
            if let Some(claimed)=claim_core(&state,ClaimBody{worker_id:"frames".into(),job_id:None,kind:JobKind::Frames}).await.unwrap(){
                break claimed;
            }
            tokio::task::yield_now().await;
        }
    }).await.unwrap();
    assert_eq!(claimed.view.kind,JobKind::Frames);
    assert_eq!(get_core(&state,&export.job_id).await.unwrap().status,JobStatus::Queued);
    let sample=&claimed.samples.as_ref().unwrap()[0];
    let visual=VisualReceipt{plan_id:"p".into(),version:1,mime_type:"image/jpeg".into(),
        image_data:FIXTURE_JPEG.into(),width:8,height:8,sampling:Sampling::Sync,
        frames:vec![FrameInfo{caption_bounds:None,border_black_ratio:None,index:0,requested_output_ms:0,requested_source_ms:sample.requested_source_ms,
            actual_source_ms:Some(sample.requested_source_ms),actual_output_ms:Some(0),x:0,y:0,width:8,height:8}],scenes:vec![],asset_id:None};
    let done=finish_core(&state,&claimed.view.job_id,FinishBody{worker_id:"frames".into(),
        status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,visual:Some(visual),error:None}).await.unwrap();
    assert_eq!(done.status,JobStatus::Completed);
    assert_eq!(state.host_work.active_count(),1,"unclaimed export is still accepted work");
    assert_eq!(cancel_core(&state,&export.job_id).await.unwrap().status,JobStatus::Cancelled);
    assert_eq!(state.host_work.active_count(),0);
    let response=waiting.await.unwrap();
    let bytes=axum::body::to_bytes(response.into_body(),2*1024*1024).await.unwrap();
    let result:Value=serde_json::from_slice(&bytes).unwrap();
    assert_eq!(result["result"]["isError"],false);
    assert_eq!(result["result"]["content"][1]["type"],"image");
    assert_eq!(result["result"]["content"][1]["mimeType"],"image/jpeg");
    let summary:Value=serde_json::from_str(result["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert!(summary["visual"].get("imageData").is_none());
    assert_eq!(summary["visual"]["frames"][0]["actualOutputMs"],0);
    assert_eq!(summary["timeline"]["version"],1);
    assert!(serde_json::to_value(get_core(&state,&claimed.view.job_id).await.unwrap()).unwrap().get("imageData").is_none());
}

#[tokio::test]
async fn scene_overview_is_one_bounded_job_for_the_fixed_output_range() {
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
    let copy=state.clone();
    let waiting=tokio::spawn(async move{
        mcp::video_mcp(State(copy),HeaderMap::new(),Json(json!({"jsonrpc":"2.0","id":8,
            "method":"tools/call","params":{"name":"video_inspect","arguments":{"planId":"p","version":1,"startMs":0,"endMs":2000,"sceneOverview":true}}}))).await
    });
    let claim=tokio::time::timeout(std::time::Duration::from_secs(1),async{
        loop{
            if let Some(claimed)=claim_core(&state,ClaimBody{worker_id:"scene".into(),job_id:None,kind:JobKind::Frames}).await.unwrap(){break claimed;}
            tokio::task::yield_now().await;
        }
    }).await.expect("scene overview produced no Android job");
    let wire=serde_json::to_value(&claim).unwrap();
    assert_eq!(wire["sampling"],"scene");
    assert_eq!(wire["rangeStartMs"],0);
    assert_eq!(wire["rangeEndMs"],2000);
    let samples=claim.samples.unwrap();
    assert!(!samples.is_empty() && samples.len()<=48);
    assert!(samples.iter().all(|s|s.requested_output_ms<2000));
    let sample=&samples[0];
    let visual=|approximate| VisualReceipt{plan_id:"p".into(),version:1,mime_type:"image/jpeg".into(),
        image_data:FIXTURE_JPEG.into(),width:8,height:8,sampling:Sampling::Scene,
        frames:vec![FrameInfo{caption_bounds:None,border_black_ratio:None,index:sample.index,requested_output_ms:sample.requested_output_ms,
            requested_source_ms:sample.requested_source_ms,actual_source_ms:Some(sample.requested_source_ms),
            actual_output_ms:Some(sample.requested_output_ms),x:0,y:0,width:8,height:8}],
        scenes:vec![SceneInfo{start_ms:0,end_ms:2000,representative_index:sample.index,approximate}],asset_id:None};
    let receipt=|approx|FinishBody{worker_id:"scene".into(),status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,visual:Some(visual(approx)),error:None};
    assert!(finish_core(&state,&claim.view.job_id,receipt(false)).await.is_err());
    let done=finish_core(&state,&claim.view.job_id,receipt(true)).await.unwrap();
    assert_eq!(done.status,JobStatus::Completed);
    let response=waiting.await.unwrap();
    let bytes=axum::body::to_bytes(response.into_body(),2*1024*1024).await.unwrap();
    let result:Value=serde_json::from_slice(&bytes).unwrap();
    assert_eq!(result["result"]["isError"],false);
    assert_eq!(result["result"]["content"][1]["type"],"image");
    let summary:Value=serde_json::from_str(result["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(summary["visual"]["scenes"][0]["approximate"],true);
    assert!(summary["visual"].get("imageData").is_none());
}

#[tokio::test]
async fn quick_agent_brief_claims_ten_samples_for_ten_seconds_and_keeps_detail_inspection() {
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
    let mut probe=required_record(&state,"p").await.unwrap().probe;
    probe.duration_ms=10000;
    probe.file_name="ten-seconds.mp4".into();
    probe.content_uri=Some("content://demo/ten-seconds".into());
    add_asset_core(&state,"p",AddAssetBody{
        dub_version:None,asset_id:Some("ten-seconds".into()),kind:AssetKind::Video,probe,label:None,
        transcript:None,use_as_voiceover:false,audio_profile:None,
    }).await.unwrap();
    let record=required_record(&state,"p").await.unwrap();
    let plan=record.active_plan().unwrap();
    // The explicit detail route still has its original 500ms sample budget.
    let detail=timeline::asset_scene_samples(plan,"ten-seconds",0,10000).unwrap();
    assert_eq!(detail.len(),20);
    assert_eq!(detail.last().unwrap().requested_source_ms,9500);

    let copy=state.clone();
    let waiting=tokio::spawn(async move{
        mcp::video_mcp(State(copy),HeaderMap::new(),Json(json!({"jsonrpc":"2.0","id":90,
            "method":"tools/call","params":{"name":"video_storyboard","arguments":{
                "action":"get_edit_brief","planId":"p","surveyAssetIds":["ten-seconds"]}}}))).await
    });
    let claimed=tokio::time::timeout(std::time::Duration::from_secs(1),async{
        loop{
            if let Some(job)=claim_core(&state,ClaimBody{worker_id:"quick".into(),job_id:None,kind:JobKind::Frames}).await.unwrap(){break job;}
            tokio::task::yield_now().await;
        }
    }).await.unwrap();
    let wire=serde_json::to_value(&claimed).unwrap();
    assert_eq!(wire["rangeStartMs"],0);
    assert_eq!(wire["rangeEndMs"],10000);
    assert_eq!(claimed.view.version,plan.version);
    assert_eq!(claimed.asset_id.as_deref(),Some("ten-seconds"));
    let samples=claimed.samples.as_ref().unwrap();
    assert_eq!(samples.len(),10);
    assert_eq!(samples.first().unwrap().requested_source_ms,0);
    let last=samples.last().unwrap();
    assert_eq!(last.requested_source_ms,9999);
    assert_eq!(state.host_work.active_count(),1, "one asset, one batched frame job");
    let visual=VisualReceipt{plan_id:"p".into(),version:plan.version,mime_type:"image/jpeg".into(),
        image_data:FIXTURE_JPEG.into(),width:8,height:8,sampling:Sampling::Scene,
        frames:vec![FrameInfo{caption_bounds:None,border_black_ratio:None,index:last.index,requested_output_ms:last.requested_output_ms,
            requested_source_ms:last.requested_source_ms,actual_source_ms:Some(9967),actual_output_ms:Some(9967),x:0,y:0,width:8,height:8}],
        scenes:vec![SceneInfo{start_ms:0,end_ms:10000,representative_index:last.index,approximate:true}],
        asset_id:claimed.asset_id.clone()};
    finish_core(&state,&claimed.view.job_id,FinishBody{worker_id:"quick".into(),status:JobStatus::Completed,
        artifact:None,voiceover:None,transcribe:None,visual:Some(visual),error:None}).await.unwrap();
    let response=waiting.await.unwrap();
    let bytes=axum::body::to_bytes(response.into_body(),2*1024*1024).await.unwrap();
    let result:Value=serde_json::from_slice(&bytes).unwrap();
    assert_eq!(result["result"]["isError"],false);
    let content=result["result"]["content"].as_array().unwrap();
    assert_eq!(content.len(),2,"one text manifest and one contact sheet");
    assert_eq!(content[1]["type"],"image");
    let summary:Value=serde_json::from_str(content[0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(summary["survey"][0]["requestedSourceFrameCount"],10);
    assert_eq!(summary["survey"][0]["approximate"],true);
    assert_eq!(summary["survey"][0]["requestedSourceTimesMs"][9],9999);
    assert_eq!(summary["contactSheets"][0]["frames"][0]["actualSourceMs"],9967);
    assert_eq!(state.host_work.active_count(),0);
}

#[tokio::test]
async fn cancellation_and_receipt_race_preserves_canonical_result() {
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
    let job=enqueue(&state,"p",ExportBody{version:None,resolution:"720p".into(),include_srt:false,ai_interpolation:false,wait_seconds:None}).await.unwrap();
    claim_core(&state,ClaimBody{worker_id:"w".into(),job_id:None,kind:JobKind::Export}).await.unwrap();
    assert_eq!(cancel_core(&state,&job.job_id).await.unwrap().status,JobStatus::Cancelling);
    let done=finish_core(&state,&job.job_id,FinishBody{worker_id:"w".into(),status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,error:None,visual:None}).await.unwrap();
    assert_eq!(done.status,JobStatus::Cancelled);
    assert!(done.artifact.is_none());
    let retry=finish_core(&state,&job.job_id,FinishBody{worker_id:"w".into(),status:JobStatus::Cancelled,artifact:None,voiceover:None,transcribe:None,error:None,visual:None}).await.unwrap();
    assert_eq!(retry.status,JobStatus::Cancelled);
}

#[tokio::test]
async fn multi_asset_frame_read_targets_registered_secondary_asset() {
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
    let broll_probe = MediaProbe {
        duration_ms: 8_000, width: 1080, height: 1920, fps: 30.0,
        has_audio: false, is_hdr: false, rotation_degrees: 0,
        file_name: "broll_ad.mp4".into(),
        content_uri: Some("content://agclio/broll/1".into()),
        file_size_bytes: None,
        content_hash: None,
    };
    add_asset_core(&state, "p", AddAssetBody {
        dub_version: None,
        asset_id: Some("broll_1".into()),
        kind: agclio_video_plan::AssetKind::Video,
        probe: broll_probe,
        label: Some("product_shot".into()),
        transcript: None,
        use_as_voiceover: false,
        audio_profile: None,
    }).await.unwrap();

    let copy=state.clone();
    let waiting=tokio::spawn(async move{
        mcp::video_mcp(State(copy),HeaderMap::new(),Json(json!({"jsonrpc":"2.0","id":19,
            "method":"tools/call","params":{"name":"video_inspect","arguments":{
                "planId":"p","assetId":"broll_1","frameTimesMs":[500, 6000]
            }}}))).await
    });
    let claimed=tokio::time::timeout(std::time::Duration::from_secs(1),async{
        loop{
            if let Some(claimed)=claim_core(&state,ClaimBody{worker_id:"frames".into(),job_id:None,kind:JobKind::Frames}).await.unwrap(){
                break claimed;
            }
            tokio::task::yield_now().await;
        }
    }).await.unwrap();
    assert_eq!(claimed.asset_id.as_deref(), Some("broll_1"));
    let samples=claimed.samples.as_ref().unwrap();
    assert_eq!(samples.len(), 2);
    assert_eq!(samples[1].requested_source_ms, 6000);
    let visual=VisualReceipt{
        plan_id:"p".into(),version:claimed.view.version,mime_type:"image/jpeg".into(),
        image_data:FIXTURE_JPEG.into(),width:16,height:8,sampling:Sampling::Sync,
        frames:vec![
            FrameInfo{caption_bounds:None,border_black_ratio:None,index:0,requested_output_ms:500,requested_source_ms:500,actual_source_ms:Some(500),actual_output_ms:Some(500),x:0,y:0,width:8,height:8},
            FrameInfo{caption_bounds:None,border_black_ratio:None,index:1,requested_output_ms:6000,requested_source_ms:6000,actual_source_ms:Some(6000),actual_output_ms:Some(6000),x:8,y:0,width:8,height:8},
        ],
        scenes:vec![],
        asset_id:Some("broll_1".into()),
    };
    let done=finish_core(&state,&claimed.view.job_id,FinishBody{worker_id:"frames".into(),
        status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,visual:Some(visual),error:None}).await.unwrap();
    assert_eq!(done.status,JobStatus::Completed);
    let response=waiting.await.unwrap();
    let bytes=axum::body::to_bytes(response.into_body(),2*1024*1024).await.unwrap();
    let result:Value=serde_json::from_slice(&bytes).unwrap();
    assert_eq!(result["result"]["isError"],false);
    let summary:Value=serde_json::from_str(result["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(summary["visual"]["assetId"],"broll_1");
}

#[tokio::test]
async fn video_export_wait_seconds_returns_completed_artifact_in_one_call() {
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
    let copy=state.clone();
    let waiting=tokio::spawn(async move{
        mcp::video_mcp(State(copy),HeaderMap::new(),Json(json!({"jsonrpc":"2.0","id":21,
            "method":"tools/call","params":{"name":"video_export","arguments":{
                "planId":"p","version":1,"resolution":"1080p","waitSeconds":5
            }}}))).await
    });
    let claimed=tokio::time::timeout(std::time::Duration::from_secs(1),async{
        loop{
            if let Some(claimed)=claim_core(&state,ClaimBody{worker_id:"host".into(),job_id:None,kind:JobKind::Export}).await.unwrap(){
                break claimed;
            }
            tokio::task::yield_now().await;
        }
    }).await.unwrap();
    finish_core(&state,&claimed.view.job_id,FinishBody{
        worker_id:"host".into(),
        status:JobStatus::Completed,
        artifact:Some(Artifact{
            file_uri:"content://agclio/video/fast_done.mp4".into(),
            size_bytes:2048,
            duration_ms:3000,
            srt_uri:None,
            quality:None,
            qa:None,
        }),
        voiceover:None,
        transcribe:None,
        error:None,
        visual:None,
    }).await.unwrap();
    let response=waiting.await.unwrap();
    let bytes=axum::body::to_bytes(response.into_body(),1024*1024).await.unwrap();
    let rpc_res:Value=serde_json::from_slice(&bytes).unwrap();
    let payload:Value=serde_json::from_str(rpc_res["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(payload["status"],"completed");
    assert_eq!(payload["artifact"]["fileUri"],"content://agclio/video/fast_done.mp4");
    assert_eq!(payload["job"]["status"],"completed");
}

fn artifact_receipt(worker:&str)->FinishBody{
    FinishBody{worker_id:worker.into(),status:JobStatus::Completed,
        artifact:Some(Artifact{file_uri:"content://agclio/video/confirmed.mp4".into(),size_bytes:1024,duration_ms:3000,
            srt_uri:None,quality:None,qa:None}),voiceover:None,transcribe:None,visual:None,error:None}
}
fn export_spec()->ExportBody{
    ExportBody{version:Some(1),resolution:"source".into(),include_srt:false,ai_interpolation:false,wait_seconds:None}
}

#[tokio::test]
async fn terminal_export_receipt_survives_bridge_restart_without_replaying_unknown(){
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
    let job=enqueue(&state,"p",export_spec()).await.unwrap();
    claim_core(&state,ClaimBody{worker_id:"host".into(),job_id:Some(job.job_id.clone()),kind:JobKind::Export}).await.unwrap().unwrap();
    finish_core(&state,&job.job_id,artifact_receipt("host")).await.unwrap();
    assert!(!state.jobs.inner.lock().await.entries.contains_key(&job.job_id));
    let unknown=enqueue(&state,"p",export_spec()).await.unwrap();
    claim_core(&state,ClaimBody{worker_id:"host".into(),job_id:Some(unknown.job_id.clone()),kind:JobKind::Export}).await.unwrap().unwrap();
    let restarted=test_state(dir.path());
    let done=wait_for_terminal(&restarted,&job.job_id,20).await.unwrap();
    assert_eq!(done.status,JobStatus::Completed);
    assert_eq!(done.artifact.unwrap().file_uri,"content://agclio/video/confirmed.mp4");
    assert!(finish_core(&restarted,&job.job_id,artifact_receipt("other")).await.is_err());
    let mut retry=artifact_receipt("host");retry.artifact.as_mut().unwrap().file_uri="content://wrong/retry".into();
    let same=finish_core(&restarted,&job.job_id,retry).await.unwrap();
    assert_eq!(same.artifact.unwrap().file_uri,"content://agclio/video/confirmed.mp4");
    assert!(get_core(&restarted,&unknown.job_id).await.is_err());
    assert!(finish_core(&restarted,&unknown.job_id,artifact_receipt("host")).await.is_err());
    assert!(claim_core(&restarted,ClaimBody{worker_id:"host".into(),job_id:None,kind:JobKind::Export}).await.unwrap().is_none());
    assert_eq!(restarted.host_work.active_count(),0);
}
#[tokio::test]
async fn deleted_and_recreated_project_cannot_inherit_late_export_receipts(){
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
    let complete=enqueue(&state,"p",export_spec()).await.unwrap();
    claim_core(&state,ClaimBody{worker_id:"host".into(),job_id:Some(complete.job_id.clone()),kind:JobKind::Export}).await.unwrap().unwrap();
    finish_core(&state,&complete.job_id,artifact_receipt("host")).await.unwrap();
    let late=enqueue(&state,"p",export_spec()).await.unwrap();
    claim_core(&state,ClaimBody{worker_id:"host".into(),job_id:Some(late.job_id.clone()),kind:JobKind::Export}).await.unwrap().unwrap();
    delete_session_core(&state,"p").await.unwrap();
    // Recreate precisely the same version/payload to exercise the incarnation
    // fence, not merely a mismatched version/content check.
    seed(&state,"p").await;
    let fresh=enqueue(&state,"p",export_spec()).await.unwrap();
    assert!(get_core(&state,&complete.job_id).await.is_err());
    assert_eq!(finish_core(&state,&late.job_id,artifact_receipt("host")).await.unwrap().status,JobStatus::Completed);
    claim_core(&state,ClaimBody{worker_id:"host".into(),job_id:Some(fresh.job_id.clone()),kind:JobKind::Export}).await.unwrap().unwrap();
    finish_core(&state,&fresh.job_id,artifact_receipt("host")).await.unwrap();
    let restarted=test_state(dir.path());
    assert!(get_core(&restarted,&complete.job_id).await.is_err());
    assert!(get_core(&restarted,&late.job_id).await.is_err());
    assert_eq!(get_core(&restarted,&fresh.job_id).await.unwrap().status,JobStatus::Completed);
}
#[tokio::test]
async fn export_receipt_commit_failure_keeps_native_work_and_can_retry_same_result(){
    let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
    let job=enqueue(&state,"p",export_spec()).await.unwrap();
    claim_core(&state,ClaimBody{worker_id:"host".into(),job_id:Some(job.job_id.clone()),kind:JobKind::Export}).await.unwrap().unwrap();
    let db=crate::services::app_db::open_write(&state.store_dir).unwrap();
    db.execute_batch("CREATE TRIGGER fail_receipt BEFORE INSERT ON video_export_receipts BEGIN SELECT RAISE(ABORT,'injected failure');END;").unwrap();
    assert!(finish_core(&state,&job.job_id,artifact_receipt("host")).await.is_err());
    assert_eq!(get_core(&state,&job.job_id).await.unwrap().status,JobStatus::Running);
    assert_eq!(state.host_work.active_count(),1);
    db.execute_batch("DROP TRIGGER fail_receipt;").unwrap();
    drop(db);
    assert_eq!(finish_core(&state,&job.job_id,artifact_receipt("host")).await.unwrap().status,JobStatus::Completed);
    assert_eq!(state.host_work.active_count(),0);
}
