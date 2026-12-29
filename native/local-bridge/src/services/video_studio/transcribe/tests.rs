use super::*;
use crate::services::video_studio::tests::{seed, test_state};
use agclio_video_plan::Token;

#[test]
fn listen_requires_a_bounded_interval() {
    for args in [json!({}), json!({"startMs":3,"endMs":3}), json!({"startMs":0,"endMs":15001})] {
        assert!(ListenRange::parse(&args).is_err());
    }
    assert!(ListenRange::parse(&json!({"startMs":100,"endMs":15100})).unwrap().include_audio);
}

#[tokio::test]
async fn listen_returns_optional_audio_without_editing_the_session() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "listen").await;
    let version = required_record(&state, "listen").await.unwrap().active_plan().unwrap().version;
    for audio in [true, false] {
        let copy = state.clone();
        let waiting = tokio::spawn(async move {
            mcp::handle_mcp_tool(&copy, json!(79), "video_session", json!({
                "action":"listen_audio", "planId":"listen", "startMs":1200, "endMs":3200,
                "includeAudio":audio, "updateSession":true, "saveAudio":true
            })).await
        });
        let job = tokio::time::timeout(std::time::Duration::from_secs(1), async {
            loop {
                if let Some(c) = jobs::claim_for_test(&state, "ear", jobs::JobKind::Transcribe).await {
                    break c;
                }
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        assert_eq!(job["listen"],json!({"startMs":1200,"endMs":3200,"includeAudio":audio}));
        assert_eq!(job["transcribeSaveAudio"],false);
        let receipt: TranscribeReceipt = serde_json::from_value(json!({
            "transcript":{"tokens":[]}, "durationMs":2000, "plainText":"试听",
            "listen":{"startMs":1200,"wavBase64":"UklGRg==","soundTags":[{"event":"Speech"}]}
        })).unwrap();
        jobs::finish_transcribe_for_test(&state, job["jobId"].as_str().unwrap(), "ear", receipt).await;
        let bytes = axum::body::to_bytes(waiting.await.unwrap().into_body(), 4096).await.unwrap();
        let rpc: Value = serde_json::from_slice(&bytes).unwrap();
        let content = rpc["result"]["content"].as_array().unwrap();
        assert_eq!(content.len(), if audio {2} else {1});
        assert!(!content[0]["text"].as_str().unwrap().contains("UklGRg=="));
        if audio {
            assert_eq!(content[1],json!({"type":"audio","mimeType":"audio/wav","data":"UklGRg=="}));
        }
        assert_eq!(required_record(&state, "listen").await.unwrap().active_plan().unwrap().version,version);
    }
}

#[tokio::test]
async fn standalone_file_transcribe_returns_text_and_extracted_audio_without_session() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    let copy = state.clone();
    let waiting = tokio::spawn(async move {
        mcp::handle_mcp_tool(
            &copy,
            json!(77),
            "video_session",
            json!({
                "action": "transcribe_media",
                "filePath": "/sdcard/Movies/demo.mp4",
                "saveAudio": true,
                "preferOffline": true
            }),
        )
        .await
    });

    let claimed = tokio::time::timeout(std::time::Duration::from_secs(1), async {
        loop {
            if let Some(c) = jobs::claim_for_test(&state, "transcribe", jobs::JobKind::Transcribe).await {
                break c;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    assert_eq!(claimed["transcribeFilePath"], "/sdcard/Movies/demo.mp4");
    assert_eq!(claimed["transcribeSaveAudio"], true);
    assert_eq!(claimed["transcribePreferOffline"], true);
    let job_id = claimed["jobId"].as_str().unwrap().to_owned();

    jobs::finish_transcribe_for_test(
        &state,
        &job_id,
        "transcribe",
        TranscribeReceipt {
            plan_id: None,
            asset_id: None,
            transcript: Transcript {
                language: "zh".into(),
                tokens: vec![
                    Token { id: 0, text: "今天".into(), start_ms: 0, end_ms: 400, kind: TokenKind::Word, deleted: false, confidence: None, reason: None, timing_accuracy: Some("estimated".into()) },
                    Token { id: 1, text: "离线转写成功。".into(), start_ms: 420, end_ms: 1400, kind: TokenKind::Word, deleted: false, confidence: None, reason: None, timing_accuracy: Some("estimated".into()) },
                ],
            },
            plain_text: "今天离线转写成功。".into(),
            duration_ms: 1500,
            engine: "local_sensevoice".into(),
            audio_file_path: Some("/data/user/0/app/files/video_audio_extracts/audio_1.wav".into()),
            audio_uri: Some("content://app.fileprovider/files/video_audio_extracts/audio_1.wav".into()),
            audio_size_bytes: Some(48_044),
            peak_dbfs: Some(-4.2),
            audio_profile: None,
            listen: None,
            note: None,
        },
    )
    .await;

    let resp = waiting.await.unwrap();
    let bytes = axum::body::to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
    let rpc: Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(rpc["result"]["isError"], false);
    let payload: Value = serde_json::from_str(rpc["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(payload["engine"], "local_sensevoice");
    assert_eq!(payload["text"], "今天离线转写成功。");
    assert_eq!(payload["audioFilePath"], "/data/user/0/app/files/video_audio_extracts/audio_1.wav");
    assert!(payload["packedTranscript"].as_str().unwrap().contains("离线转写成功"));
    assert_eq!(payload["captionCount"], 1);
    let srt = payload["srt"].as_str().unwrap();
    assert!(srt.contains("00:00:00,000 --> 00:00:01,400"));
    assert!(srt.contains("今天离线转写成功"));
    let srt_path = payload["srtFilePath"].as_str().unwrap();
    assert!(srt_path.ends_with("demo.srt"));
    assert_eq!(std::fs::read_to_string(srt_path).unwrap(), srt);
}

#[tokio::test]
async fn standalone_transcribe_writes_sibling_or_explicit_srt_and_respects_include_srt_flag() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    let custom_srt = dir.path().join("exports").join("custom_out.srt");
    let copy = state.clone();
    let custom_srt_str = custom_srt.to_string_lossy().into_owned();
    let waiting = tokio::spawn(async move {
        mcp::handle_mcp_tool(
            &copy,
            json!(80),
            "video_session",
            json!({
                "action": "transcribe_media",
                "filePath": "/nonexistent/clip.mp4",
                "includeSrt": false,
                "srtOutputPath": custom_srt_str
            }),
        )
        .await
    });

    let claimed = tokio::time::timeout(std::time::Duration::from_secs(1), async {
        loop {
            if let Some(c) = jobs::claim_for_test(&state, "srt_w", jobs::JobKind::Transcribe).await {
                break c;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    let job_id = claimed["jobId"].as_str().unwrap().to_owned();

    jobs::finish_transcribe_for_test(
        &state,
        &job_id,
        "srt_w",
        TranscribeReceipt {
            plan_id: None,
            asset_id: None,
            transcript: Transcript {
                language: "zh".into(),
                tokens: vec![Token {
                    id: 0,
                    text: "只落盘不内联字幕".into(),
                    start_ms: 500,
                    end_ms: 2100,
                    kind: TokenKind::Word,
                    deleted: false,
                    confidence: None,
                    reason: None,
                    timing_accuracy: None,
                }],
            },
            plain_text: "只落盘不内联字幕".into(),
            duration_ms: 2500,
            engine: "local_sensevoice".into(),
            audio_file_path: None,
            audio_uri: None,
            audio_size_bytes: None,
            peak_dbfs: None,
            audio_profile: None,
            listen: None,
            note: None,
        },
    )
    .await;

    let resp = waiting.await.unwrap();
    let bytes = axum::body::to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
    let rpc: Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(rpc["result"]["isError"], false);
    let payload: Value = serde_json::from_str(rpc["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert!(payload.get("srt").is_none());
    assert_eq!(payload["captionCount"], 1);
    assert_eq!(payload["srtFilePath"], custom_srt.to_string_lossy().as_ref());
    let on_disk = std::fs::read_to_string(&custom_srt).unwrap();
    assert!(on_disk.contains("00:00:00,500 --> 00:00:02,100\n只落盘不内联字幕"));
}

#[tokio::test]
async fn session_transcribe_updates_primary_transcript_and_creates_new_version() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "vp_tr_sess").await;
    let copy = state.clone();
    let waiting = tokio::spawn(async move {
        mcp::handle_mcp_tool(
            &copy,
            json!(78),
            "video_session",
            json!({ "action": "transcribe_media", "planId": "vp_tr_sess" }),
        )
        .await
    });

    let claimed = tokio::time::timeout(std::time::Duration::from_secs(1), async {
        loop {
            if let Some(c) = jobs::claim_for_test(&state, "tr_w", jobs::JobKind::Transcribe).await {
                break c;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    assert_eq!(claimed["transcribeSourceUri"], "content://demo/1");
    let job_id = claimed["jobId"].as_str().unwrap().to_owned();

    jobs::finish_transcribe_for_test(
        &state,
        &job_id,
        "tr_w",
        TranscribeReceipt {
            plan_id: Some("vp_tr_sess".into()),
            asset_id: None,
            transcript: Transcript {
                language: "zh".into(),
                tokens: vec![Token {
                    id: 0,
                    text: "全新离线识别文案".into(),
                    start_ms: 200,
                    end_ms: 1800,
                    kind: TokenKind::Word,
                    deleted: false,
                    confidence: None,
                    reason: None,
                    timing_accuracy: Some("estimated".into()),
                }],
            },
            plain_text: "全新离线识别文案".into(),
            duration_ms: 8000,
            engine: "local_sensevoice".into(),
            audio_file_path: Some("/tmp/audio.wav".into()),
            audio_uri: None,
            audio_size_bytes: Some(256_000),
            peak_dbfs: Some(-3.0),
            audio_profile: None,
            listen: None,
            note: None,
        },
    )
    .await;

    let resp = waiting.await.unwrap();
    let bytes = axum::body::to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
    let rpc: Value = serde_json::from_slice(&bytes).unwrap();
    let payload: Value = serde_json::from_str(rpc["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(payload["captionSheet"]["timeline"], "source");
    assert_eq!(payload["outputCaptionSheet"]["version"], 2);
    assert_eq!(payload["updatedSession"], true);
    assert_eq!(payload["activeVersion"], 2);
    let rec = required_record(&state, "vp_tr_sess").await.unwrap();
    assert_eq!(rec.active_version, 2);
    assert_eq!(rec.transcript.tokens[0].text, "全新离线识别文案");
}

#[tokio::test]
async fn model_media_listen_uses_the_native_attachment_receipt_and_same_audio_job() {
    use crate::services::attachment_resources as resources;
    use crate::session_runtime::types::{ProviderId,SessionKey,SessionAttachment};
    use base64::Engine;
    let dir=tempfile::tempdir().unwrap();
    let state=test_state(dir.path());
    // Small real PCM16 WAV fixture, not a transcript masquerading as audio.
    let pcm=[0u8;32];
    let mut wav=b"RIFF".to_vec();
    wav.extend_from_slice(&(36+pcm.len() as u32).to_le_bytes());
    wav.extend_from_slice(b"WAVEfmt ");
    wav.extend_from_slice(&16u32.to_le_bytes());
    wav.extend_from_slice(&1u16.to_le_bytes());wav.extend_from_slice(&1u16.to_le_bytes());
    wav.extend_from_slice(&16000u32.to_le_bytes());wav.extend_from_slice(&32000u32.to_le_bytes());
    wav.extend_from_slice(&2u16.to_le_bytes());wav.extend_from_slice(&16u16.to_le_bytes());
    wav.extend_from_slice(b"data");wav.extend_from_slice(&(pcm.len() as u32).to_le_bytes());wav.extend_from_slice(&pcm);
    let path=dir.path().join("supplied.wav");std::fs::write(&path,&wav).unwrap();
    let attachments=[SessionAttachment{id:"user-audio".into(),name:"supplied.wav".into(),path:path.to_str().unwrap().into(),mime_type:Some("audio/wav".into()),reference:true,..Default::default()}];
    let mut params=json!({});
    for (provider,room,typed) in [(ProviderId::Codex,"ordinary",false),(ProviderId::Agy,"team-member",false),(ProviderId::Codex,"team-codex",true)]{
        let key=SessionKey::validated("work",provider,room.to_owned()).unwrap();
        let input=if typed {json!([{"type":"text","text":"listen"}])}else{json!("listen")};
        let (native_input,txn)=resources::stage_native_input(Some(&state.home_dir),Some(&state.workspace_root),&key,None,&attachments,&mut params,&input).await.unwrap();
        let native_input=native_input.unwrap();
        if typed {assert_eq!(native_input[0],input[0]);}
        let text=if typed {native_input.as_array().unwrap().last().unwrap()["text"].as_str().unwrap()}else{native_input.as_str().unwrap()};
        let token=text.split("fileRef=").last().unwrap().lines().next().unwrap().to_owned();
        let rejected=mcp::handle_mcp_tool(&state,json!(1),"media_listen",json!({"fileRef":path.to_str(),"startMs":0,"endMs":1})).await;
        let bytes=axum::body::to_bytes(rejected.into_body(),4096).await.unwrap();
        assert_eq!(serde_json::from_slice::<Value>(&bytes).unwrap()["result"]["isError"],true);
        let copy=state.clone();let call_token=token.clone();
        let waiting=tokio::spawn(async move{mcp::handle_mcp_tool(&copy,json!(2),"media_listen",json!({"fileRef":call_token,"startMs":0,"endMs":1})).await});
        let job=tokio::time::timeout(std::time::Duration::from_secs(1),async{loop{
            if let Some(c)=jobs::claim_for_test(&state,"ear",jobs::JobKind::Transcribe).await{break c;}
            tokio::task::yield_now().await;
        }}).await.unwrap();
        assert_eq!(job["scopedMedia"]["path"],path.to_str().unwrap());
        assert_eq!(job["transcribeSaveAudio"],false);
        let data=base64::engine::general_purpose::STANDARD.encode(&wav);
        let receipt:TranscribeReceipt=serde_json::from_value(json!({"transcript":{"tokens":[]},"durationMs":1,"listen":{"startMs":0,"wavBase64":data}})).unwrap();
        jobs::finish_transcribe_for_test(&state,job["jobId"].as_str().unwrap(),"ear",receipt).await;
        let reply=axum::body::to_bytes(waiting.await.unwrap().into_body(),4096).await.unwrap();
        let result:Value=serde_json::from_slice(&reply).unwrap();
        let audio=&result["result"]["content"][1];
        assert_eq!(audio["mimeType"],"audio/wav");
        assert_eq!(base64::engine::general_purpose::STANDARD.decode(audio["data"].as_str().unwrap()).unwrap(),wav);
        resources::abort_native(Some(&state.home_dir),txn,true).await;
        assert!(resources::media::resolve(&state.home_dir,&state.workspace_root,&token).is_none());
    }
}
