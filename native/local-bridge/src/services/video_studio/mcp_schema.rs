use serde_json::{json, Value};

pub(super) const VIDEO_MCP_INSTRUCTIONS: &str = "For a supplied chat media attachment, use media_listen(fileRef, startMs, endMs) only if you need to inspect a bounded audio excerpt; no video project is needed. Prefer native media input when available.\n\
For video editing work only, use the supplied planId for every project call and the supplied assetId for that source when supported. If no plan was supplied, let the first edit brief resolve latest or use video_session(action=\"list\"/\"latest\"); reuse the returned planId. Do not switch to latest after an explicit ID fails. Full workflow reference is also installed in video-edit SKILL.md. Route by task scope:\n\
- FAST PATH (targeted edits on an active plan — beauty/pro-color sliders, subtitle text/color/style/font, BGM/SFX/volume/ducking, speed/transition/effect tweaks, or direct export): SKIP surveyMissing=true frame extraction. Call video_plan directly (read video_transcript(captionSheet=true) first only when editing subtitle text/cues, or call video_export(..., waitSeconds=45) directly for export).\n\
- FULL CUT PATH (multi-clip assembly, rough cuts, B-roll matching, reframing, or visual storytelling): choose scriptSource (user_text/original/voiceover/reference/visual), call video_storyboard(action=\"get_edit_brief\", surveyMissing=true) once with assetRoles by ID (transcribeMissing=true only for required speech/voiceover/reference), and repeat scriptSource + assetRoles on compile=true or video_plan to persist them. Fresh quick surveys target 1 fps (max 12 source samples/asset); use video_inspect(sceneOverview=true) or explicit frameTimesMs only for uncertain spans.\n\
- Batch edits in ONE call: after reading contact sheets, call video_storyboard(action=\"upsert_shots\", shots=[...], sheet={...}, compile=true) or set_sheet(sheet={...}, compile=true) to label, arrange, and compile atomically; use video_plan(patches=[...]) for multi-step tweaks.\n\
- Incremental review & anti-loop guardrails: inspect the diff returned by video_plan/compile. If diff.visualReviewNeeded=false (audio/volume/BGM/ducking-only edits), SKIP visual review. If diff.recommendedInspectScope is \"changed_segments\" or \"captions_only\", pass diff.recommendedTimesMs to video_inspect(compositePreview=true, frameTimesMs=...) instead of a full smart_qa sweep; use samplePreset=\"smart_qa\" only for full-edit verification before export. If diagnostics.loopWarning appears, stop micro-tweaking and switch shots or undo to suggestedUndoVersion.\n\
- Listen to tone, sound events or a mix with video_session(action=\"listen_audio\", startMs=12000, endMs=18000). Use the supplied assetId for source media or pass the exported fileUri as filePath for a mix. Clients without audio input use includeAudio=false for local analysis.\n\
- Voiceover, bilingual subtitles & dubbing: video_session(action=\"synthesize_voiceover\") generates controllable TTS voiceover (OpenAI-compatible self-hosted Qwen3-TTS/VoxCPM2, Azure Speech with style/pitch, or local Kokoro fallback); for bilingual/overseas dubbing, read numbered cues via video_transcript(captionSheet=true), write translated secondary lines via video_plan(captionTranslations={\"1\":\"...\"}, showBilingualCaptions=true), then use video_session(action=\"synthesize_voiceover\", alignToCaptions=true). video_session(action=\"transcribe_media\") extracts full audio and runs offline SenseVoice STT for clean text, timed transcript, and SRT.\n\
- Framing & typography: for reference-audio recuts set referenceAudio=true, preserve source timing and mute new footage. Cut for action/speech first with original color and straight cuts; mark subjectBox, faceBox, source-time subjectSamples, and avoidRects, compile by shotId, then set canvasLayout (repeat_vertical pairs with unlocked layoutPreset=split) and respect locked typography. Read framingQa for normalized visible fractions and caption overlap; undo/redo with video_session(expectedVersion=activeVersion).\n\
- Export in ONE call: call video_export(..., waitSeconds=45) so Android Media3 finishes and returns the verified artifact + QA without polling loops (pass waitSeconds=0 only for fire-and-forget).\n\
- Other tools: video_trends reads Trend Browser snapshots; video_inspect reads sources, composite previews or completed exports; video_transcript reads detailed transcripts or captionSheet; video_session also handles list/latest/list_bgm/list_sfx/list_stickers/search_broll/add_asset/undo/redo/select_version.";

const PLAN_ID_HINT: &str = "Use the supplied planId. Only when no planId was supplied may you discover or default to latest.";

pub(super) fn tool_definitions() -> Value {
    let source = json!({"type":"string","enum":["auto","original","user_text","reference","visual","voiceover"],"description":"Narrative driver. user_text uses the supplied copy directly. Set referenceAudio separately for original sound."});
    let roles = json!({"type":"object","additionalProperties":{"type":"string","enum":["auto","visual","speech","reference","voiceover","bgm","ambience"]},"description":"Map assetId to purpose. visual mutes clip and derived speech. Independent audio tracks retain their mix. auto clears that role. Brief overrides are read-only. Compile or video_plan saves changes."});
    Value::Array(vec![
        json!({
            "name":"media_listen",
            "description":"Listen to an actual audio interval of a supplied audio/video attachment, without creating a video editing project. Use the opaque fileRef supplied with the attachment. Returns WAV audio (16 kHz mono), optional local transcript and sound analysis. Native media can be consumed directly where supported.",
            "inputSchema":{"type":"object","properties":{"fileRef":{"type":"string"},"startMs":{"type":"integer","minimum":0},"endMs":{"type":"integer","minimum":1},"includeAudio":{"type":"boolean","default":true},"language":{"type":"string"}},"required":["fileRef","startMs","endMs"],"additionalProperties":false}
        }),
        json!(
        {
            "name": "video_session",
            "description": "Discover, rename, or delete saved video editing drafts (list/latest/rename/delete), list built-in CC0 sound effects (list_sfx), list saved personal BGM tracks (list_bgm), list curated MIT 3D online stickers that Android auto-downloads on demand (list_stickers), register extra media assets (add_asset), audition a source interval (listen_audio), extract full audio & transcribe video/audio offline into clean text, timed transcript, and SRT subtitles (transcribe_media, works on session assets or standalone filePath), synthesize narration voiceover directly onto the timeline (synthesize_voiceover), or roll back / switch active plan version (undo/redo/select_version).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["list", "latest", "rename", "delete", "list_sfx", "list_bgm", "list_stickers", "search_broll", "add_asset", "listen_audio", "transcribe_media", "synthesize_voiceover", "undo", "redo", "select_version"] },
                    "category": { "type": "string", "description": "Optional category filter: transition/pop_ui/impact/chime for list_sfx, face_cover/nature/people/accent for list_stickers, or city_life/tech_work/nature_mood/food_coffee for search_broll." },
                    "query": { "type": "string", "description": "Optional keyword filter when action is list_bgm, list_stickers, or search_broll." },
                    "mediaType": { "type": "string", "enum": ["all", "video", "image"], "description": "Optional media kind filter for search_broll (default 'all')." },
                    "orientation": { "type": "string", "enum": ["portrait", "landscape", "square"], "description": "Optional orientation hint for Pexels live search in search_broll." },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 20, "description": "Max items returned by search_broll (default 8)." },
                    "tag": { "type": "string", "description": "Optional mood/scene tag filter when action is list_bgm." },
                    "title": { "type": "string", "description": "Custom draft title (max 80 chars; empty string clears back to fileName) when action is rename." },
                    "planId": { "type": "string", "description": "Use the supplied planId. Only when no planId was supplied may you discover or default to latest. Deletion requires an explicit ID. Standalone filePath listening/transcription needs no plan." },
                    "assetId": { "type": "string", "description": "Use the supplied assetId for listen_audio or transcribe_media; defaults to primary only when no source was specified." },
                    "filePath": { "type": "string", "description": "Optional local video or audio file path for listen_audio or transcribe_media (e.g. a video dropped directly into chat); works standalone without an existing editing session." },
                    "language": { "type": "string", "description": "Optional language code for listen_audio or transcribe_media (default 'zh')." },
                    "startMs": { "type":"integer", "minimum":0, "description":"listen_audio inclusive source start, in milliseconds." },
                    "endMs": { "type":"integer", "minimum":1, "description":"listen_audio exclusive source end. Request up to 15 seconds per call." },
                    "includeAudio": { "type":"boolean", "description":"listen_audio returns an MCP WAV block by default. Set false for local text, events and rhythm only." },
                    "saveAudio": { "type": "boolean", "description": "For transcribe_media: keep the extracted full 16kHz WAV audio file on disk and return audioFilePath/audioUri (default true)." },
                    "preferOffline": { "type": "boolean", "description": "For transcribe_media: prefer on-device offline SenseVoice model first before any configured cloud ASR fallback (default true)." },
                    "updateSession": { "type": "boolean", "description": "For transcribe_media on a session asset: write the recognized transcript back into the session and rebuild captions (default true)." },
                    "includeSrt": { "type": "boolean", "description": "For transcribe_media: include formatted SubRip (.srt) subtitle text and captionCount directly in the response (default true; works standalone without an editing session)." },
                    "saveSrt": { "type": "boolean", "description": "For transcribe_media: save the generated .srt subtitle file to disk and return srtFilePath (defaults to true when includeSrt is true or srtOutputPath is set)." },
                    "srtOutputPath": { "type": "string", "description": "Optional explicit file path where transcribe_media should write the generated .srt subtitle file (defaults to sibling <name>.srt when writable, else local studio subtitles folder)." },
                    "expectedVersion":{"type":"integer","description":"For undo, redo or select_version, pass the active version you reviewed. A mismatch leaves the current edit intact."},
                    "version": { "type": "integer", "description": "1-based version number to activate when action is select_version." },
                    "asset": { "type": "object", "description": "Media asset to register when action is add_asset ({assetId, kind: video|image|audio, probe, label, audioProfile})." },
                    "alignToCaptions": {"type":"boolean","description":"For synthesize_voiceover, use all current captionTranslations in their original output time windows, preserving gaps. Overrides script. Shorten any reported overlong cue and retry."},
                    "script": { "type": "string", "description": "Narration script text to synthesize into a 24kHz WAV voiceover + exact sentence-timed transcript and attach as primary voiceover (uses configured official Microsoft Azure Speech online TTS first, falling back to local Kokoro)." },
                    "speaker": { "type": "string", "description": "Optional voice ID for synthesize_voiceover, e.g. Azure neural voices (zh-CN-XiaoxiaoNeural, zh-CN-YunxiNeural, zh-CN-YunjianNeural, zh-CN-YunyangNeural) or local Kokoro voice ID; omit to use the user's configured default voice." },
                    "speed": { "type": "number", "description": "Optional speech speed multiplier (0.7..1.5, default 1.05) for synthesize_voiceover." },
                    "pitch": { "type": "number", "description": "Optional pitch adjustment in semitones (-6.0..6.0, default 0) for synthesize_voiceover (supported on Azure Speech)." },
                    "style": { "type": "string", "description": "Optional speaking style for synthesize_voiceover, e.g. narration-relaxed, cheerful, excited, newscast, calm (Azure Speech)." },
                    "instructions": { "type": "string", "description": "Optional natural-language timbre/emotion/rhythm instruction for synthesize_voiceover (OpenAI-compatible models such as Qwen3-TTS VoiceDesign, VoxCPM2, gpt-4o-mini-tts)." }
                },
                "required": ["action"]
            }
        }),
        json!({
            "name": "video_inspect",
            "description": "Read fixed-version output timeline ranges with source/output times and segment IDs; request a source sheet, a rendered compositePreview or an export sheet. Defaults to the currently selected version.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": PLAN_ID_HINT },
                    "version": { "type": "integer", "description": "Immutable plan version (defaults to active at request)." },
                    "startMs": { "type": "integer", "description": "Output timeline range start." },
                    "endMs": { "type": "integer", "description": "Exclusive output range end." },
                    "maxSegments": { "type": "integer", "description": "Page size (default 32, max 256). Follow nextStartMs." },
                    "compositePreview":{"type":"boolean","description":"Render a fixed-version composition sheet with edits, PiP, layout and captions. Use output frameTimesMs or a preset. For raw assets and exported MP4 use separate requests."},
                    "samplePreset":{"type":"string","enum":["smart_qa","segment_midpoints","cut_edges","action_peaks"],"description":"smart_qa covers shot peaks or midpoints plus otherwise unseen overlays and captions."},
                    "samplePage":{"type":"integer","minimum":0,"description":"Zero-based preset page, up to 12 frames. Follow nextSamplePage."},
                    "qaGuides":{"type":"boolean","description":"Draw preview-only frame, split and caption guides after measuring edge darkness."},
                    "exportJobId": {"type":"string","description":"Read actual rendered MP4 frames from a completed export of this plan. Omit frameTimesMs to sample the timeline and layer midpoints. Never mix with assetId or sceneOverview."},
                    "frameTimesMs": { "type": "array", "items":{"type":"integer"}, "description":"Optional 1–12 times in ms on the output timeline or selected asset." },
                    "sceneOverview":{"type":"boolean","description":"Return one bounded coarse visual survey with approximate scene intervals and up to 12 representative source frames. Uses startMs/endMs; no frameTimesMs needed."},
                    "sampling": { "type": "string", "enum":["sync","nearest"], "description":"Explicit source frame seek strategy, defaults to sync for quick overview." },
                    "assetId": { "type": "string", "description": "Use the supplied assetId to inspect registered raw source frames/scenes before placing footage on the timeline." }
                }
            }
        }),
        json!({
            "name": "video_transcript",
            "description": "Return the 10x compressed phrase-level transcript with [#token_id | start-end] markers for accurate cuts and subtitle fixes.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": PLAN_ID_HINT },
                    "assetId": { "type": "string", "description": "Use the supplied assetId for an imported audio/voiceover transcript; defaults to primary narration when no source was specified." },
                    "captionSheet": { "type":"boolean", "description":"Read all numbered output captions with start/end milliseconds for the selected version." },
                    "silenceThresholdMs": { "type": "integer", "description": "Pause grouping threshold in ms (default 500)." },
                    "version": { "type": "integer", "description": "Read an immutable plan version." },
                    "startMs": { "type":"integer", "description":"Source transcript range start." },
                    "endMs": { "type":"integer", "description":"Exclusive source transcript range end." }
                }
            }
        }),
        {
            let mut props = match json!({
                "planId": { "type": "string", "description": PLAN_ID_HINT },
                "shortFormPreset": { "type": "string", "enum": ["none", "feed_ad", "talking_head", "commentary_montage"], "description": "Curated short-form style preset setting pacing, 9:16 framing, caption style, and ducking guardrails." },
                "style": { "type": "string", "enum": ["tight", "natural", "podcast"] },
                "aspectRatio": { "type": "string", "enum": ["9:16", "16:9", "1:1", "original"] },
                "framing":{"type":"array","items":{"type":"object"},"description":"Replace all framing records, or [] to clear. Each uses assetId, startMs, endMs (source clock), subjectBox, optional faceBox, subjectSamples, peakMs and avoidRects."},
                "mergeFraming":{"type":"array","items":{"type":"object"},"description":"Replace only the supplied framing records by assetId + source startMs/endMs. Supply complete annotations for those shots."},
                "framingShotIds":{"type":"array","items":{"type":"string"},"description":"Refresh framing from these indexed shot IDs after upsert_shots, keeping current clip edits and timing."},
                "canvasLayout":{"type":"string","enum":["single","repeat_vertical","repeat_horizontal","center_band"],"description":"Whole-video layout before titles and captions. Repeat the same cell vertically or horizontally, or center it at half height."},
                "referenceAudio":{"type":"boolean","description":"Use the primary audio from time zero as one continuous bed, replacing detached speech and muting main video clips. Match output duration to source."},
                "layoutPreset": { "type": "string", "enum": ["portrait", "split", "landscape"], "description": "Choose single-line typography and canvas for an unlocked plan. Read captionStyle.layout in get_edit_brief/video_inspect. When locked, update title text and timing within the saved layout." },
                "captionPreset": { "type": "string", "enum": ["clean", "bold_card", "minimal", "off"] },
                "captionFontId": { "type": "string", "description": "Optional user-imported local font ID (e.g. font_a1b2c3d4e5f6) applied to captions and optionally titles." },
                "clearCaptionFontId": { "type": "boolean" },
                "applyFontToTitles": { "type": "boolean", "description": "Whether captionFontId also applies to title/callout overlays (default true)." },
                "clearCaptionStyle": { "type": "boolean" },
                "captionTranslations": { "type": "object", "additionalProperties": { "type": "string" }, "description": "Full replacement map of 1-based caption cue index (as string key, e.g. '1') to secondary/translated subtitle text for bilingual captions and bilingual SRT export." },
                "mergeCaptionTranslations": { "type": "object", "additionalProperties": { "type": "string" }, "description": "Incremental upsert of 1-based caption cue translations (empty string removes a cue's translation)." },
                "clearCaptionTranslations": { "type": "boolean" },
                "showBilingualCaptions": { "type": "boolean", "description": "Show or hide secondary/translated bilingual subtitle lines (default true when translations are present)." },
                "removeFillers": { "type": "boolean" },
                "removeRetakes": { "type": "boolean" },
                "removePauses": { "type": "boolean" },
                "punchIn": { "type": "boolean" },
                "addCutTokenIds": { "type": "array", "items": { "type": "integer" } },
                "addRestoreTokenIds": { "type": "array", "items": { "type": "integer" } },
                "expectedVersion": { "type":"integer","description":"Required for output time coordinates; active immutable version from video_inspect." },
                "rangeEdits": {"type":"array","items":{"type":"object","required":["action","startMs","endMs"],"properties":{
                    "action":{"type":"string","enum":["cut","restore"]},
                    "startMs":{"type":"integer"},"endMs":{"type":"integer"},
                    "timeline":{"type":"string","enum":["source","output"]}
                }}},
                "clearRangeEdits":{"type":"boolean"}
            }) {
                Value::Object(m) => m,
                _ => unreachable!(),
            };
            props.insert("captionStyle".into(), json!({
                    "type": "object",
                    "description": "Restrained subtitle palette & stroke config. Recommended curated palettes by scene tone: (1) Clean talking-head: textColor=#FFFFFF, outline=true, outlineColor=#0C0C0E, outlineWidth=0.35, background=null (or gradient_fade #000000 alpha=0.65 on bright scenes); (2) Warm vlog: textColor=#FFF8EC, outline=true, outlineColor=#2B1E16, outlineWidth=0.35, background={style:gradient_fade,color:#1A1410,alpha:0.62}; (3) Cool/night/tech: textColor=#FFFFFF, outline=true, outlineColor=#0F1B2D, outlineWidth=0.35, background={style:gradient_fade,color:#14243B,alpha:0.68}; (4) High-contrast emphasis: textColor=#FFD166, outline=true, outlineColor=#111215, outlineWidth=0.40, background={style:per_line,color:#14171F,alpha:0.78}; (5) Minimal light strip: textColor=#111215, outline=false, background={style:per_line,color:#FFFFFF,alpha:0.90}. Any valid #RRGGBB hex is accepted.",
                    "properties": {
                        "textColor": { "type": "string", "description": "Subtitle fill hex color (#RRGGBB, default #FFFFFF)." },
                        "outline": { "type": "boolean", "description": "Enable crisp glyph stroke (default true)." },
                        "outlineColor": { "type": "string", "description": "Stroke hex color (#RRGGBB, default #0C0C0E)." },
                        "outlineWidth": { "type": "number", "description": "Normalized stroke thickness in 0.0..1.0 (default 0.35; hairline ~0.2, bold ~0.6)." },
                        "softFadeMs": { "type": "integer", "description": "Soft alpha fade-in/out duration in ms (0..600, default 120)." },
                        "wordHighlight": { "type": "boolean", "description": "Enable karaoke-style active-word highlight using word timestamps (default false)." },
                        "highlightColor": { "type": "string", "description": "Active-word highlight hex color (#RRGGBB, default #FFD166)." },
                        "wordPop": { "type": "boolean", "description": "Slightly scale up (1.16x) the currently spoken word when wordHighlight is enabled (default false)." },
                        "background": {
                            "type": "object",
                            "description": "Optional subtitle backdrop strip.",
                            "properties": {
                                "style": { "type": "string", "enum": ["none", "gradient_fade", "per_line", "block"] },
                                "color": { "type": "string", "description": "Backdrop hex color (#RRGGBB, default #000000)." },
                                "alpha": { "type": "number", "description": "Backdrop opacity 0.0..1.0 (default 0.68)." },
                                "roundRadius": { "type": "number", "description": "Normalized corner radius 0.0..1.0 (default 0.25)." },
                                "padding": { "type": "number", "description": "Normalized strip padding 0.0..1.0 (default 0.35)." }
                            }
                        }
                    }
                }));
            if let Value::Object(extra) = json!({
                "scriptSource": source,
                "assetRoles": roles,
                "mergeTokenCorrections": {"type":"object","additionalProperties":{"type":"string"},"description":"Batch text and punctuation fixes by tokenId from captionSheet.details. Empty string hides a word without cutting media. Pass expectedVersion."},
                "tokenCorrections": {"type":"object","additionalProperties":{"type":"string"},"description":"Replace all token-level text corrections."},
                "captionBreakBefore": {"type":"array","items":{"type":"integer"},"description":"Replace explicit breaks before these token IDs. Use [] to restore automatic segmentation."},
                "mergeReplaceTerms": { "type": "object", "additionalProperties": { "type": "string" } },
                "overridePauseMs": { "type": "integer" },
                "clearOverridePauseMs": { "type": "boolean" },
                "overrideMinCutMs": { "type": "integer" },
                "clearOverrideMinCutMs": { "type": "boolean" },
                "overrideMaxCaptionChars": { "type": "integer" },
                "clearOverrideMaxCaptionChars": { "type": "boolean" },
                "addClipOps": clip_ops_schema(),
                "clearClipOps": { "type": "boolean" },
                "addAudioTracks": audio_tracks_schema(),
                "removeAudioTrackIds": { "type": "array", "items": { "type": "string" } },
                "clearAudioTracks": { "type": "boolean" },
                "ducking": { "type": "object", "description": "Sidechain auto-ducking config ({enabled, attackMs, releaseMs, duckDb, speechThresholdDb})." },
                "voiceDenoise": { "type": "boolean", "description": "Enable on-device GTCRN AI speech denoising on primary talking-head / detached voice tracks (default false)." },
                "voiceDenoiseStrength": { "type": "number", "description": "GTCRN AI speech denoising blend strength in 0.0..1.0 (default 0.85)." },
                "addOverlays": overlays_schema(),
                "removeOverlayIds": { "type": "array", "items": { "type": "string" } },
                "clearOverlays": { "type": "boolean" },
                "addPipTracks": { "type": "array", "items": { "type": "object" }, "description": "Upsert Picture-in-Picture video/image tracks ({pipId, assetId, outStartMs, outEndMs, x, y, scale, mask, keyframes})." },
                "removePipTrackIds": { "type": "array", "items": { "type": "string" } },
                "clearPipTracks": { "type": "boolean" },
                "patches": { "type":"array","items":{"type":"object"},"description":"Optional ordered EditPatch objects applied together after any top-level patch, creating only one new version." }
            }) {
                props.extend(extra);
            }
            json!({
                "name": "video_plan",
                "description": "Apply an incremental EditPatch or ordered patches as ONE native edit transaction and return the new immutable version and diff.",
                "inputSchema": {
                    "type": "object",
                    "properties": Value::Object(props)
                }
            })
        },
        {
            let mut tool = json!({
                "name": "video_storyboard",
            "description": "One-shot audio+visual brief (get_edit_brief, optionally with 3x3 contact sheets), Shot-Cards, Shot-Sheet arrangement + atomic compile (compile=true), and deadband-smoothed 16:9->9:16 auto-reframe.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": {
                        "type": "string",
                        "enum": ["get_edit_brief", "upsert_shots", "list_shots", "save_contact_sheets", "get_contact_sheets", "set_sheet", "get_sheet", "update_entry", "compile_sheet", "compute_reframe", "save_recipe", "list_recipes", "get_recipe", "apply_recipe", "delete_recipe", "get_diagnostics"]
                    },
                    "planId": { "type": "string", "description": PLAN_ID_HINT },
                    "scriptSource":source, "assetRoles":roles,
                    "surveyMissing":{"type":"boolean","description":"Brief: survey video sources, one saved sheet or fresh approximate quick survey each (target one frame/sec, max 12 source samples per asset, entire clip coverage). Use video_inspect(sceneOverview=true) for a denser uncertain span. Defaults to 8 assets per batch. imageIndex is zero-based, excluding the text block."},
                    "surveyAssetIds":{"type":"array","items":{"type":"string"},"description":"Select raw sources for the batch in order, including primary. Use remainingAssetIds for the next batch."},
                    "skipReviewedAssets":{"type":"boolean","description":"Brief: omit images for assets already understood in session shotCards or cross-project assetMemory and return their semantic summaries instead (default true for surveyMissing, false when explicit surveyAssetIds are given)."},
                    "transcribeMissing":{"type":"boolean","description":"Brief: read missing speech for roles speech, reference and voiceover. Returns temporary transcripts. For versioned captions use video_session transcribe_media."},
                    "language":{"type":"string","description":"Language for missing speech, default zh."},
                    "pauseSplitMs": { "type": "integer", "description": "Pause split threshold in ms for get_edit_brief narrationBeats (default 450)." },
                    "includeTranscript": { "type": "boolean", "description": "For get_edit_brief: include 10x packed narration transcript (default true)." },
                    "includeTimeline": { "type": "boolean", "description": "For get_edit_brief: include compact output timeline segments (default true)." },
                    "includeContactSheets": { "type": "boolean", "description": "For get_edit_brief: attach up to maxSheets 3x3 contact sheet images in the same response (default false; set true to inspect everything in 1 turn)." },
                    "shots": { "type": "array", "items": { "type": "object" }, "description": "ShotCard entries for upsert_shots ({shotId, assetId, startMs, endMs, keyframeMs, summary, tags, subjectBox, faceBox, avoidRects, subjectSamples, shotScale, motionScore, sharpnessScore, hasEmbeddedText, embeddedTextRegion, mood, contactSheetLabel, shotKind, peakMs, discardReason, clusterId, staticSpanMs, keepForExport, clipName})." },
                    "includeDiscarded": { "type": "boolean", "description": "When true in list_shots, includes locally filtered discard/waste shots (default false)." },
                    "contactSheets": { "type": "array", "items": { "type": "object" }, "description": "ContactSheetArtifact array for save_contact_sheets." },
                    "maxSheets": { "type": "integer", "description": "Maximum number of 3x3 contact sheets to return in get_contact_sheets or get_edit_brief(includeContactSheets=true) (default 4, max 8)." },
                    "replaceAll": { "type": "boolean", "description": "When true in upsert_shots, replaces existing catalog." },
                    "assetId": { "type": "string", "description": "Use the supplied assetId as the filter in list_shots/get_contact_sheets or source in compute_reframe when applicable." },
                    "tag": { "type": "string", "description": "Optional keyword/tag filter in list_shots." },
                    "sheet": { "type": "object", "description": "ShotSheet payload for set_sheet, or optional batched ShotSheet to save right after upsert_shots in the same call ({title, preset, audioDriven, entries})." },
                    "compile": { "type": "boolean", "description": "For set_sheet, update_entry, or upsert_shots(with sheet): immediately compile the saved ShotSheet into a new EditPlan version in the same call (default false)." },
                    "entry": { "type": "object", "description": "Single ShotSheetEntry for update_entry (approve, replace, or skip one shot)." },
                    "targetAspectRatio": { "type": "string", "enum": ["9:16", "16:9", "1:1", "original"] },
                    "targetWindowRatio":{"type":"number","description":"Cell width divided by height, e.g. 1.125 for two rows on a portrait canvas. Preserves the plan aspect."},
                    "samples": { "type": "array", "items": { "type": "object" }, "description": "Time-stamped subject/face boxes ({timeMs, subject: {left, top, right, bottom, confidence}}) for compute_reframe." },
                    "config": { "type": "object", "description": "Optional ReframeConfig ({smoothingAlpha, deadband, minKeyframeGapMs, maxKeyframes, defaultFocusY})." },
                    "applyToSegmentIndex": { "type": "integer", "description": "Optional segment index to apply computed crop + keyframes immediately." },
                    "applyToAllSegments": { "type": "boolean", "description": "When true, applies computed crop + keyframes to all segments." },
                    "cropFitMode": { "type": "string", "enum": ["fill", "blur_bg", "pad_black"] }
                },
                "required": ["action"]
            }
            });
            if let Some(props) = tool["inputSchema"]["properties"].as_object_mut() {
                props.insert("recipe".into(), json!({ "type": "object", "description": "Custom template (WorkflowRecipe) payload for save_recipe ({recipeId?, name, tags?, outputTemplate?, workflowSteps, notes?}). outputTemplate is strongly typed (aspectRatio, canvasLayout, layoutPreset, captionPreset, captionStyle, captionFontId, applyFontToTitles, shortFormPreset, style, referenceAudio, ducking, voiceDenoise, colorGrade, transitionStyle)." }));
                props.insert("recipeId".into(), json!({ "type": "string", "description": "Recipe ID for get_recipe / apply_recipe / delete_recipe." }));
                props.insert("fromVersion".into(), json!({ "type": "integer", "description": "Optional plan version for save_recipe to snapshot outputTemplate directly from a finished EditPlan (including calibrated captionStyle/layout & font), merged with any explicit recipe.outputTemplate overrides." }));
                props.insert("fromCurrentPlan".into(), json!({ "type": "boolean", "description": "When true in save_recipe, snapshots outputTemplate from the active plan version of planId." }));
            }
            tool
        },
        json!({
            "name": "video_export",
            "description": "Queue an actual Android Media3 export of a fixed version. Pass waitSeconds (e.g. 45, range 0..120) to wait in ONE call until completion and receive the verified artifact + QA without polling loops. Also supports status/cancel by jobId (waitSeconds works on status checks too).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": PLAN_ID_HINT },
                    "version": { "type": "integer", "description": "Specific immutable plan version (defaults to active when submitted)." },
                    "jobId": { "type": "string", "description": "Submitted job ID; returns actual status and artifact (or waits up to waitSeconds for terminal state)." },
                    "action": { "type": "string", "enum": ["status", "cancel"] },
                    "resolution": { "type": "string", "enum": ["1080p", "720p", "source"] },
                    "includeSrt": { "type": "boolean" },
                    "aiInterpolation": { "type": "boolean", "default": false, "description": "Enable on-device RIFE for requested SDR slow motion. Downloads a verified 10.6 MB model on first use. Read artifact.quality.interpolatedFrames after completion." },
                    "waitSeconds": { "type": "integer", "description": "Wait up to N seconds (0..120) for Android export to reach completed/failed/cancelled in the same call. Recommended: 45 to avoid polling turns; 0 returns immediately." }
                }
            }
        }),
        json!({
            "name": "video_trends",
            "description": "Read or manage vertical trend snapshots captured from Agclio's built-in Trend Browser (list summaries, get full items/excerpt, or delete).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["list", "get", "delete"] },
                    "snapshotId": { "type": "string", "description": "Optional snapshot ID for get/delete (get defaults to latest captured snapshot)." }
                },
                "required": ["action"]
            }
        }),
    ])
}


fn clip_ops_schema() -> Value {
    let transition = json!({
        "type": "object",
        "properties": {
            "kind": { "type": "string", "enum": ["none", "fade_black", "flash_white", "zoom_in", "zoom_out", "slide_left", "slide_right", "slide_up", "wipe_left", "circle_iris", "blur_dissolve", "glitch_cut", "spin_blur"] },
            "durationMs": { "type": "integer", "minimum": 50, "maximum": 2000 }
        }
    });
    let color_grade = json!({
        "type": "object",
        "properties": {
            "preset": { "type": "string", "enum": ["warm", "cool", "cinematic", "vivid", "bw", "film_kodak", "fuji_clean", "cyber_neon", "matte_fade", "golden_hour"] },
            "brightness": { "type": "number", "minimum": -1.0, "maximum": 1.0 },
            "contrast": { "type": "number", "minimum": -1.0, "maximum": 1.0 },
            "saturation": { "type": "number", "minimum": -1.0, "maximum": 1.0 },
            "lutPath": { "type": "string" },
            "lutIntensity": { "type": "number", "minimum": 0.0, "maximum": 1.0 },
            "temperature": { "type": "number", "minimum": -1.0, "maximum": 1.0 },
            "highlights": { "type": "number", "minimum": -1.0, "maximum": 1.0 },
            "shadows": { "type": "number", "minimum": -1.0, "maximum": 1.0 },
            "sharpen": { "type": "number", "minimum": 0.0, "maximum": 1.0 },
            "skinSmooth": { "type": "number", "minimum": 0.0, "maximum": 1.0 },
            "skinWhiten": { "type": "number", "minimum": 0.0, "maximum": 1.0 },
            "skinRosy": { "type": "number", "minimum": 0.0, "maximum": 1.0 }
        }
    });
    let effects = json!({
        "type": "array",
        "items": {
            "type": "object",
            "required": ["kind"],
            "properties": {
                "kind": { "type": "string", "enum": ["zoom_punch", "shake", "heartbeat", "micro_shake", "vignette", "blur_bg", "glitch", "chromatic", "film_grain", "bloom", "vhs", "radial_blur", "flash_black", "pixelate", "neon_edge", "retro_warm"] },
                "intensity": { "type": "number", "minimum": 0.0, "maximum": 1.0 },
                "durationMs": { "type": "integer", "minimum": 0 }
            }
        }
    });
    let mut item_props = match json!({
        "op": { "type": "string", "enum": ["append_clip", "insert_broll", "set_clip_speed", "set_speed_range", "set_speed_curve", "set_clip_audio", "set_clip_color", "set_clip_transform", "set_clip_transition", "split_segment", "delete_segment", "reorder_segments", "set_clip_crop", "set_clip_mask", "set_clip_effects", "set_clip_keyframes", "assemble_timeline"] },
        "segmentIndex": { "type": "integer", "minimum": 0 },
        "assetId": { "type": "string" },
        "srcStartMs": { "type": "integer", "minimum": 0 },
        "srcEndMs": { "type": "integer", "minimum": 0 },
        "outStartMs": { "type": "integer", "minimum": 0 },
        "outEndMs": { "type": "integer", "minimum": 0 },
        "keepPrimaryAudio": { "type": "boolean" },
        "speed": { "type": "number", "minimum": 0.25, "maximum": 4.0 },
        "startMs": { "type": "integer", "minimum": 0 },
        "endMs": { "type": "integer", "minimum": 0 },
        "preset": { "type": "string", "enum": ["montage", "hero_time", "bullet", "jump_cut", "flash_in", "flash_out"] },
        "focusMs": { "type": "integer", "minimum": 0 },
        "intensity": { "type": "number", "minimum": 0.0, "maximum": 1.0 },
        "nodes": { "type": "array", "items": { "type": "object", "required": ["offsetMs", "speed"], "properties": { "offsetMs": { "type": "integer", "minimum": 0 }, "speed": { "type": "number", "minimum": 0.25, "maximum": 4.0 } } } },
        "volume": { "type": "number", "minimum": 0.0, "maximum": 2.0 },
        "muted": { "type": "boolean" },
        "colorGrade": color_grade,
        "transitionIn": transition,
        "transitionOut": transition,
        "effects": effects
    }) {
        Value::Object(m) => m,
        _ => unreachable!(),
    };
    if let Value::Object(more) = json!({
        "scale": { "type": "number" },
        "focusX": { "type": "number" },
        "focusY": { "type": "number" },
        "rotationDegrees": { "type": "integer" },
        "flipHorizontal": { "type": "boolean" },
        "flipVertical": { "type": "boolean" },
        "offsetMs": { "type": "integer", "minimum": 0 },
        "order": { "type": "array", "items": { "type": "integer", "minimum": 0 } },
        "cropRect": { "type": "object", "properties": { "left": { "type": "number" }, "top": { "type": "number" }, "right": { "type": "number" }, "bottom": { "type": "number" } } },
        "cropFitMode": { "type": "string", "enum": ["fill", "blur_bg", "pad_black"] },
        "mask": { "type": "object" },
        "keyframes": { "type": "array", "items": { "type": "object" } },
        "clips": { "type": "array", "items": { "type": "object" } },
        "muteVideoAudio": { "type": "boolean" }
    }) {
        item_props.extend(more);
    }
    json!({
        "type": "array",
        "description": "Ordered multi-clip/B-roll/speed/audio/color/beauty/transform/crop/mask/effects/keyframes/transition/split/delete/reorder operations. Omit segmentIndex on per-clip ops to apply to all segments.",
        "items": {
            "type": "object",
            "required": ["op"],
            "properties": Value::Object(item_props)
        }
    })
}

fn audio_tracks_schema() -> Value {
    json!({
        "type": "array",
        "description": "Upsert independent audio tracks (BGM/voiceover/dubbing/SFX) with looping, volume, fades, duckUnderSpeech, and optional wordAnchor. Built-in CC0 SFX assetIds (sfx_whoosh_soft, sfx_whoosh_cinematic, sfx_swoosh_sharp, sfx_swipe_ui, sfx_pop_bubble, sfx_pop_tiny, sfx_click_wood, sfx_shutter_dslr, sfx_chime_notify, sfx_chime_success, sfx_riser_synth, sfx_braam_hit, sfx_impact_punch, sfx_scratch_stop, sfx_sting_dramatic, sfx_keyboard_type, sfx_logo_glass, sfx_logo_shimmer) and saved personal BGM assetIds (bgm_* from list_bgm) work directly without add_asset.",
        "items": {
            "type": "object",
            "required": ["clipId", "assetId"],
            "properties": {
                "clipId": { "type": "string" },
                "assetId": { "type": "string" },
                "role": { "type": "string", "enum": ["bgm", "voiceover", "dubbing", "sfx", "detached_voice"] },
                "srcStartMs": { "type": "integer", "minimum": 0 },
                "srcEndMs": { "type": "integer", "minimum": 0 },
                "outStartMs": { "type": "integer", "minimum": 0 },
                "outEndMs": { "type": "integer", "minimum": 0 },
                "volume": { "type": "number", "minimum": 0.0, "maximum": 2.0 },
                "looping": { "type": "boolean" },
                "fadeInMs": { "type": "integer", "minimum": 0 },
                "fadeOutMs": { "type": "integer", "minimum": 0 },
                "duckUnderSpeech": { "type": "boolean" },
                "wordAnchor": { "type": "object" }
            }
        }
    })
}

fn overlays_schema() -> Value {
    json!({
        "type": "array",
        "description": "Upsert timed title/callout/lower_third/watermark/sticker/image overlays with entranceAnim, mask, keyframes, and optional wordAnchor.",
        "items": {
            "type": "object",
            "required": ["overlayId"],
            "properties": {
                "overlayId": { "type": "string" },
                "kind": { "type": "string", "enum": ["title", "callout", "lower_third", "watermark", "sticker", "image"] },
                "text": { "type": "string" },
                "subtitle": { "type": "string" },
                "outStartMs": { "type": "integer", "minimum": 0 },
                "outEndMs": { "type": "integer", "minimum": 0 },
                "position": { "type": "string", "enum": ["top", "center", "bottom", "top_left", "top_right", "bottom_left", "bottom_right"] },
                "stylePreset": { "type": "string" },
                "assetId": { "type": "string" },
                "x": { "type": "number", "minimum": 0.0, "maximum": 1.0 },
                "y": { "type": "number", "minimum": 0.0, "maximum": 1.0 },
                "scale": { "type": "number" },
                "rotationDegrees": { "type": "number" },
                "opacity": { "type": "number", "minimum": 0.0, "maximum": 1.0 },
                "entranceAnim": { "type": "string", "enum": ["none", "pop", "slide_up", "fade"] },
                "mask": { "type": "object" },
                "keyframes": { "type": "array", "items": { "type": "object" } },
                "wordAnchor": { "type": "object" }
            }
        }
    })
}
