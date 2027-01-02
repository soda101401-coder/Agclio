---
name: video-edit
description: Edit short-form vertical videos (talking-head, feed ads, script-to-montage) through Agclio's local video studio MCP (discover sessions, register multi-asset media, visually inspect any asset in the footage pool, read packed transcript, apply short-form presets, free-region crop, unified keyframes, GPU masks, effects, animated stickers, 2-stream PiP, B-roll/audio decoupling, and trigger verified hardware export).
---
<!-- agclio-builtin-skill: video-edit -->

# Agclio 短视频智能剪辑工作流

聚焦竖屏短视频主战场（**口播**、**信息流广告**、**文案配音混剪**）。当用户要剪辑手机视频、导入全网/抖音素材并看画面配文案、自由裁切局部画面、加画中画/蒙版/特效/贴纸/关键帧、音画分离混音、配 BGM 自动闪避或花字字幕、撤回版本或导出成片时，严格遵守以下工作流。

## 核心原则

1. **绝不直接拼长串 FFmpeg 命令**：所有剪辑决策都通过内置 `agclio-video` MCP（8 个工具）生成不可变版本化的 `EditPlan v1..vN`，由 Android 端 Media3 `1.11.2` 单通道硬件编解码导出并执行机械化 QA 核验。
2. **先按任务范围分流（局部直改 vs 粗剪重排）**：
   - **快路径（局部直改，跳过抽帧审片）**：美颜/专业调色滑块、字幕文案/颜色/样式/字体、BGM/音效/音量/闪避、单段变速/转场/特效、或直接导出成片时，**不要调用 `surveyMissing=true`**；直接 1 轮调用 `video_plan`（改字幕文案/编号先读 `video_transcript(captionSheet=true)`），导出直接调 `video_export(..., waitSeconds=45)`。预览端对美颜/专业调色与字幕支持零重建热更新。
   - **完整路径（多素材粗剪 / B-roll 混剪 / 分镜重排）**：先确定叙事来源与素材用途。用户文案直接拆语义和画面需求，原片口播或独立配音先读时码稿，参考片先拆结构和节奏，纯视觉创作先看动作再组织叙事。语气、疑词、环境声按需局部试听。
   - 用 `video_storyboard(action="get_edit_brief", surveyMissing=true)` 批量审片。通过 `scriptSource` 指定 auto、user_text、original、voiceover、reference 或 visual。按 ID 传 `assetRoles`，例如 `{"primary":"reference","A":"visual","B":"visual"}`。用户文案配静音画面时把所有画面源含主片标为 visual。
   - 简报自动注入跨工程素材记忆（`assetMemory`）并启用**选择性发图**（`skipReviewedAssets` 默认开启）：当前工程 `shotCards` 或跨工程 `assetMemory` 已有语义理解的素材会自动省略图片，直接返回 `source="session_shots"|"asset_memory"`、`imageOmitted=true` 与结构化摘要/时码；仅在显式指定 `surveyAssetIds` 或 `skipReviewedAssets=false` 时强制重发原图。新审拼图会自动落盘缓存，按 `survey[].imageIndex` 对应图片（从 0 开始），按 `remainingAssetIds` 续审下一批。
   - 显式标为 speech、reference、voiceover 的有声素材需要补稿时传 `transcribeMissing=true`。简报仅临时识别，检查 `transcriptionAttempts`。需写入工程字幕或基于词 ID 剪辑时直接用 `video_session(action="transcribe_media", updateSession=true)`。已有工程稿优先复用。
   - 简报中的角色只用于本次读取。在 `compile=true` 或 `video_plan` 一并提交 scriptSource 和 assetRoles 保存到版本。visual 静音对应主轨画面、画中画及派生原声，独立声轨单独混音，auto 清除指定角色。
   - **操作合批提交**：看完拼图直接一次调用 `video_storyboard(action="upsert_shots", shots=[...], sheet={...}, compile=true)` 完成打标、编排分镜并编译新版本；或用 `set_sheet(sheet={...}, compile=true)` / `video_plan(patches=[...])` 单轮事务落盘。
   - **导出 1 轮直出成片**：调用 `video_export(..., waitSeconds=45)`，由 Rust 零轮询直等 Android GPU 导出完成后一次返回 `artifact` 与 `qa`，不要反复轮询查状态。
3. **按需精读台词和画面**：
   - 口播/配音稿调用 `video_transcript` 读取压缩词时码（`~` 表示估计时码，VAD 仅为音频能量区间）。
   - 对任意已注册的视频素材（含抖音/相册导入的 B-roll、产品镜头），传 `video_inspect(assetId="<id>", frameTimesMs=[...])` 或 `video_inspect(assetId="<id>", sceneOverview=true)` 直接拉取该素材的真实源帧联系表，看懂画面后再决定裁切、蒙版、特效与落点，绝不盲剪或臆造时码。
4. **先锁内容，再定版式，最后加字幕**。按语音句点选择能保住完整动作的镜头，默认原色、硬切。参考片换画面时用 `referenceAudio=true`，关闭自动删词、删停顿和推近，保持时间线与参考片等长。先保存干净粗剪版本，复核构图后再加字幕和用户指定的包装。
5. **每次修改都是增量 Patch，按增量范围精准复核**：`video_plan` 增量合并并返回 `diff`（含 `observationVersion`、`visualReviewNeeded`、`audioReviewNeeded`、`recommendedInspectScope`、`changedSegmentIndices`、`recommendedTimesMs`）。当 `visualReviewNeeded=false`（如仅改音量/BGM/闪避）时**无需重新看画面**；当 `recommendedInspectScope="changed_segments"` 或 `"captions_only"` 时，直接把 `recommendedTimesMs` 传给 `video_inspect(compositePreview=true, frameTimesMs=...)` 只复核改动镜与相邻切点，成片级视觉复核严控 1 轮直达导出。用 2–3 句讲清改动与当前版本号，并提醒可随时试播或撤回。

## 字幕与标题排版

先从 `video_inspect` 读取 `request.captionStyle.layout`。已锁定时沿用画幅、字体、字号、字形和位置，使用 `kind="title"` 更新标题内容和时段，按 `showTitle` 决定是否展示。口播单行，POV 和说明文案可分行，画面保持一个视觉重点。未锁定时按用户构图通过 `video_plan(layoutPreset="portrait" | "split" | "landscape")` 选排版。split 将字幕置于中线，双画面由视频轨道单独编排。用 `video_transcript(captionSheet=true, version=...)` 复核当前成片字幕，行格式为 [编号, 开始毫秒, 结束毫秒, 文字]。

识别后从 `captionSheet` 读取完整编号原稿，工程剪辑使用 `outputCaptionSheet` 或固定版本的 `video_transcript(captionSheet=true)`。从 `details[].words[].tokenId` 取词 ID，批量提交 `video_plan(expectedVersion=3, mergeTokenCorrections={"12":"真的？","15":"当然。"}, captionBreakBefore=[15])`。断句列表整体替换，保留仍有效的断点。口播固定字号，超宽按词时码分时显示，竖屏最宽 80%，横屏 70%。剪切、断句后复读字幕稿，按新编号补全失配译文。

逐句配音前先补全 `captionTranslations`，再用 `video_session(action="synthesize_voiceover", alignToCaptions=true)`。按返回的句号和目标时长缩短过长译文，重读版本后再合成。后续改变节奏或译文时重新核对配音。

## 动作构图与合成快验

- 看起、峰、止三帧，用原片显示方向的左上角归一化坐标标记 `subjectBox` 和 `avoidRects`。顶部 16% 硬字幕可写为 `[{"left":0,"top":0,"right":1,"bottom":0.16}]`。动态动作补充 `subjectSamples=[{timeMs,subject}]`，时间为素材绝对毫秒。重新指定主体框时旧采样自动清除，需保留运动轨迹时同时提供采样。用空数组清除禁区。用 `shotId` 编排并编译，手动指定的裁切优先。
- 人脸可见时单独标记 `faceBox`。检查 `framingQa.rows` 中每个镜头的输出时码、源窗口、主体和人脸可见比例、禁区残留比例。坐标以画布左上为原点，重复画面按上到下或左到右排列。计划回执抽查动作峰值或中点，后续镜头按 `nextStartMs` 续读。
- 合成预览返回字幕位图边界，以及它占各格可见主体框、人脸框的面积比例。位图含透明边距，交叠时看图复核。`suggestedCaptionCenterY` 仅适用于当前样本的字幕中心，保持锁定模板和默认字幕规范，调整后复查其他镜头。缺少标注、复杂变换或叠层时以合成图为准。
- 单镜修正可用 `video_plan(mergeFraming=[...])`，按素材 ID 和原片起止毫秒替换该镜的完整标注。已更新镜头卡时用 `video_plan(framingShotIds=["..."])` 读取指定卡片的最新标注，保留已完成的剪辑。`framing` 用于全量替换。
- 用 `video_plan(canvasLayout="repeat_vertical")` 上下同屏。左右同屏用 `repeat_horizontal`，中间半高留白用 `center_band`，恢复单画面用 `single`。排版未锁定时上下同屏搭配 `layoutPreset="split"`。检查 `stats.warnings` 的构图冲突，换镜或调整必保区。
- 用 `video_inspect(version=..., compositePreview=true, samplePreset="smart_qa")` 查真实合成画面。按 `nextSamplePage` 续读，切点用 `cut_edges`，逐镜中点用 `segment_midpoints`，动作峰值用 `action_peaks`。也可传 1–12 个输出毫秒点。需要边界线时传 `qaGuides=true`。四边近黑像素比例仅作提示，预览定位时间不代表实测源帧时间。

## 素材与成片复核

- 用 `video_session(action="search_broll")` 返回的真实素材 ID 插入空镜。逐项核对 `source` 与 `license`，保留署名要求。在线素材需设备端配置对应服务。素材入库后使用新版本号。同一时间最多一路视频画中画，重叠时移动或裁剪时间段，图片可另叠。
- 完成导出后先看 `artifact.qa.warnings`，再用 `video_inspect(planId=..., version=..., exportJobId=..., sampling="nearest")` 查看渲染后成片。可用 `frameTimesMs` 指定 1–12 个成片时间点。重点复查字幕边界、画中画、转场与警告时间点。用 `video_session(action="listen_audio", filePath=artifact.fileUri, startMs=..., endMs=...)` 抽听混音。抽样无法覆盖全部画面，发现问题后修订对应版本并重新导出复核。

## 八工具标准流程

1. **`video_session`**：
   - `action="latest"` / `action="list"`：发现或切换已保存会话。
   - `action="list_bgm"`：查看用户保存在「我的 BGM 曲库」里的个人配乐（含 `assetId`、`bpm`、高潮点 `peakTimesMs` 与标签），返回的 `bgm_*` 可直接传入 `video_plan(addAudioTracks=[...])` 挂轨，无需先 `add_asset`。
   - `action="list_stickers"`：查看 MIT 高频 3D 在线贴纸库（支持 `category`：`face_cover`/`nature`/`people`/`accent` 与 `query` 关键词），返回的 `sticker_*` 可直接传入 `video_plan(addOverlays=[{overlayId, kind:"sticker", assetId:"sticker_...", outStartMs, outEndMs, x, y, scale, entranceAnim:"pop"}])`，Android 端会自动按需下载缓存 PNG 后预览与导出，无需 `add_asset`。
   - `action="add_asset"`：向素材池注册新的视频、图片/贴纸或音频素材（含配音 WAV、`asset: { assetId, kind: "video"|"image"|"audio", probe, label, audioProfile }`）。
   - `action="listen_audio"`：判断语气、笑声、环境音或卡点时，按素材时间抽听，例如 `video_session(action="listen_audio", assetId="primary", startMs=12000, endMs=18000)`。单次最长 15 秒。复核混音时将导出结果中的 `fileUri` 传给 `filePath`，按成片时间取样。默认返回 WAV 音频块和文字分析。仅支持文字的客户端传 `includeAudio=false`。节拍和声音标签时码从片段起点算，情绪和事件是本地模型估计。按实际收到的音频或分析结果说明判断依据。
   - `action="transcribe_media"`：离线一键从视频/音频提取完整 16kHz 音频并转写成完整文案、逐词时码与标准 `.srt` 字幕（优先本地离线 SenseVoice，零联网不花钱；传 `filePath` 可直接处理聊天丢过来的任意本地视频/音频并直接产出 `srt` 文本与落盘 `srtFilePath`，无需先建剪辑工程；传 `planId`/`assetId` 还可自动回写字幕并生成新版本；支持 `includeSrt`/`saveSrt`/`srtOutputPath` 控制字幕返回与导出路径，默认 `saveAudio=true` 保留 `audioFilePath`）。
   - `action="synthesize_voiceover"`：直接根据文案（`script`、可选 `speaker` 如微软 `zh-CN-XiaoxiaoNeural`/`zh-CN-YunxiNeural`、`speed`）优先调用已配置的微软 Azure 官方在线配音（未配置时自动回退本地离线 Kokoro）合成配音并自动挂为主配音轨，产出精确句级时码、`narrationBeats` 与精简镜头卡摘要（`usableShots`），零手动下载导入，拿到结果后可直接进入 `set_sheet(compile=true)`。
   - 用 `video_session(planId=..., action="undo", expectedVersion=...)` 撤回一步，`action="redo"` 前进一步。传入刚核对的活动版本，检查回执的 `activeVersion`、`parentVersion` 和 `redoVersion`。版本变化时重新检查工程。撤回后产生新版本会结束原前进路径，仍可用 `select_version` 按编号找回旧版本。
2. **`video_inspect`**：读取固定 `version`、源视频信息、素材池（`assets`）、独立音轨（`audioTracks`）、画中画（`pipTracks`）、贴片贴纸（`overlays`）、当前短视频预设（`shortFormPreset`）及时间轴。传 `assetId` 可直接抽取素材池中任意视频的源帧（`frameTimesMs` 1–12 点或 `sceneOverview: true`）。
3. **`video_transcript`**：按固定 `version` 读取压缩口播/配音稿（`[#start..#end | 00.00-02.15]`，`~~删除线~~` 表示已标删词）。
4. **`video_plan`**：提交增量 `EditPatch` 或有序 `patches` 数组，单次原生事务生成一个新版本：
   - **短视频风格预设**：`shortFormPreset` 支持 `"feed_ad"`（信息流广告：紧凑节奏、9:16、醒目卡片字幕、`-14dB` 快速闪避）、`"talking_head"`（口播：自然节奏、9:16、干净字幕、自动推镜）、`"commentary_montage"`（文案混剪：紧凑节奏、9:16、卡片字幕、关闭口播跳剪推镜）。
   - **节奏/画幅/字幕/口播精剪**：`style`（`tight`/`natural`/`podcast`）、`aspectRatio`（`9:16`/`16:9`/`1:1`/`original`）、`captionPreset`（`clean`/`bold_card`/`minimal`/`off`）、`removeFillers`、`removeRetakes`、`removePauses`、`punchIn`、`addCutTokenIds`、`addRestoreTokenIds`、`rangeEdits`、`mergeReplaceTerms`。
   - **多素材与镜头级操作（`addClipOps`）**：
     - `append_clip` / `insert_broll`（自动将原人声分离到 `DetachedVoice` 音轨，音画自由拆配）/ `split_segment` / `delete_segment` / `reorder_segments`
     - `set_clip_crop`：自由区域裁切（`cropRect: {left, top, right, bottom}` 归一化 `0..1`，如只要画面中间 `top: 0.25, bottom: 0.75`；`cropFitMode: "fill" | "blur_bg" | "pad_black"`）。
     - `set_clip_keyframes`：统一变换关键帧（`keyframes: [{timeMs, scale, translateX, translateY, rotationDegrees, opacity, easing: "linear"|"ease_in"|"ease_out"|"ease_in_out"}]`）。
     - `set_clip_mask`：GPU 蒙版（`mask: {kind: "circle"|"rounded_rect"|"linear_gradient"|"split_screen", centerX, centerY, width, height, cornerRadius, feather, angleDegrees, splitRatio, invert}`）。
     - `set_clip_effects`：16 种短视频动效与 GPU 滤镜（`effects: [{kind, intensity(0..1), durationMs}]`，`kind` 支持 `zoom_punch`/`shake`/`heartbeat`/`micro_shake`/`vignette`/`blur_bg`/`glitch`/`chromatic`/`film_grain`/`bloom`/`vhs`/`radial_blur`/`flash_black`/`pixelate`/`neon_edge`/`retro_warm`）。
     - `set_clip_transition`：13 种转场（`transitionIn`/`transitionOut: {kind, durationMs}`，`kind` 支持 `none`/`fade_black`/`flash_white`/`zoom_in`/`zoom_out`/`slide_left`/`slide_right`/`slide_up`/`wipe_left`/`circle_iris`/`blur_dissolve`/`glitch_cut`/`spin_blur`）。
     - 局部变速先读取 `video_inspect` 的版本和片段，带上 `expectedVersion`。在 `addClipOps` 里用 `{"op":"set_speed_range","startMs":2000,"endMs":6000,"speed":2}` 将当前成片第 2 至 6 秒加速到 2 倍。加上 `segmentIndex` 时起止时间从该片段开头算。操作按顺序执行，后续坐标使用变速后的时间轴。
     - 曲线示例 `{"op":"set_speed_curve","segmentIndex":3,"preset":"hero_time","focusMs":1800,"intensity":0.8}`。可选片段内 `startMs/endMs`，默认整段。预设有蒙太奇 montage、英雄时刻 hero_time、子弹时间 bullet、跳切 jump_cut、闪进 flash_in、闪出 flash_out。动作点 `focusMs` 从选区开头算，强度 0–1，默认 1。
     - 自定义曲线用 `nodes` 替换预设和动作点。例 4 秒选区用 `[{"offsetMs":0,"speed":1},{"offsetMs":1800,"speed":0.5},{"offsetMs":4000,"speed":2}]`。节点从 0 递增到选区时长，速度为绝对倍率 0.25–4。检查警告和新时长，按新时间抽帧复核。整段重新设恒速会清除该段曲线。
     - `set_clip_speed`（`0.25x–4.0x`）/ `set_clip_audio`（任意片段静音或调音量，配合 `addAudioTracks` 实现 A 的音频配 B 的画面）/ `set_clip_color`（支持 10 种预设 `warm`/`cool`/`cinematic`/`vivid`/`bw`/`film_kodak`/`fuji_clean`/`cyber_neon`/`matte_fade`/`golden_hour`、基础 `brightness`/`contrast`/`saturation`、3D LUT `lutPath`/`lutIntensity`，以及 7 项实时热更新专业调色与人像美颜 `temperature`(-1..1)/`highlights`(-1..1)/`shadows`(-1..1)/`sharpen`(0..1)/`skinSmooth`(0..1)/`skinWhiten`(0..1)/`skinRosy`(0..1)）/ `set_clip_transform`。
   - **2 路画中画（`addPipTracks` / `removePipTrackIds`）**：`{pipId, assetId, srcStartMs, srcEndMs, outStartMs, outEndMs, x, y, scale, rotationDegrees, opacity, muted, cropRect, mask, keyframes}`。静态图片画中画自动走零硬解叠加层；视频画中画在移动端限制最多 1 路并发以防解码器 OOM。
   - **独立音轨、内置 CC0 音效与自动闪避（`addAudioTracks` / `ducking`）**：任意素材音频、AI 配音（`voiceover`）、循环 BGM（`bgm`）、音效（`sfx`），人声说话时 BGM 自动闪避。内置 18 个免版权 CC0 短视频高频音效（可调 `video_session(action="list_sfx")` 查看，直接用 `assetId` 如 `sfx_whoosh_soft`、`sfx_swipe_ui`、`sfx_pop_bubble`、`sfx_pop_tiny`、`sfx_click_wood`、`sfx_shutter_dslr`、`sfx_chime_notify`、`sfx_chime_success`、`sfx_riser_synth`、`sfx_braam_hit`、`sfx_impact_punch`、`sfx_scratch_stop`、`sfx_sting_dramatic`、`sfx_keyboard_type` 配合 `role="sfx"` 与 `wordAnchor` 直接挂轨，无需先 `add_asset`）。
   - **花字与动态贴纸/贴图（`addOverlays` / `removeOverlayIds`）**：支持 `title` / `callout` / `lower_third` / `watermark` 以及本地 PNG 贴纸/图片（`kind: "sticker" | "image"`, `assetId`, `x`, `y`, `scale`, `rotationDegrees`, `opacity`, `entranceAnim: "none"|"pop"|"slide_up"|"fade"`, `mask`, `keyframes`）。
5. **`video_storyboard`**（分镜卡片、可审分镜表与 16:9→9:16 自动追踪裁切）：
   - **3×3 编号拼图优先→沉淀文本镜头卡（低 Token 复盘）**：
     - 优先调用 `video_storyboard(action="get_contact_sheets")` 拉取 Android 端融合运动波谷、pHash 静态折叠与废片/NG 去重后生成的自适应 3×3 编号拼图（**动作段**占满一行 3 格 `A01-起 / A01-峰 / A01-止`，**静态段**折叠为 1 格 `S02 · 00:12.4 (静14.5s)`，黑帧/糊片与重复拍摄已自动过滤）；若尚未生成，再回退调用 `video_inspect(assetId=..., sceneOverview=true)`。
     - 看懂拼图后立即调用 `action="upsert_shots"` 批量回写语义字段（`summary`、`tags`、`shotScale`、`mood`、`clipName` 如 `01_咖啡倒液特写`、`keepForExport: true|false`，本地动作峰值与物理遥测会被自动保留）；用户只需“切素材”时直接给每个有效切片定名与留/删决策，即可在客户端一键无损批量导出独立 `.mp4` 切片；后续多轮改文案只需查 `action="list_shots"`（默认自动隐藏废片）。
   - **音画联合简报（`action="get_edit_brief"`）**：一次拉取当前主配音/口播的句级 `narrationBeats`（精确起止毫秒与 `wordAnchor`）、BGM/音频的 `audioProfile`（`bpm`、鼓点 `beatTimesMs`、高潮 `peakTimesMs`），以及自动回填了原声台词（`transcriptSnippet`、`hasSpeech`）的有效 `ShotCard` 列表，先综合音画信息再规划剪辑。
   - **音频驱动拆画面（连招一步编译）**：用 `action="set_sheet"` 传入 `compile: true` 一步产出分镜表并原子编译为新 `EditPlan` 版本（看完 3×3 拼图时更可直接在 `upsert_shots` 中同时传入 `shots`、`sheet` 和 `compile: true`，3 轮压成 1 轮）；仅在需要用户逐条人工审批分镜表时才省略 `compile`，之后再用 `action="update_entry"(compile=true)` 或 `action="compile_sheet"` 编译。
   - **16:9→9:16 主体/人脸平滑追踪裁切**：调用 `action="compute_reframe"` 传入主体采样框（`samples`），自动经死区+指数平滑生成防抖 `CropRect` 与 `TransformKeyframe`，可设 `applyToSegmentIndex` 或 `applyToAllSegments: true` 直接应用。
   - **词锚定（`wordAnchor`）**：给贴纸/花字（`addOverlays`）、画中画（`addPipTracks`）、音效（`addAudioTracks`）或分镜表条目附加 `wordAnchor: {startTokenId, endTokenId, phrase, startOffsetMs, endOffsetMs}`，即便后续删气口、改语速或换配音，系统也会自动重新对齐输出时码（关闭硬字幕时同样生效）。
6. **`video_export`**：提交固定 `planId` / `version`、`resolution`（`1080p`/`720p`/`source`）、`includeSrt` 与推荐参数 **`waitSeconds=45`**（范围 `0..120`，一次调用直接等到 Android Media3 完成并返回真实 `artifact` 与机械 QA 结果，无需多轮轮询；仅在超时仍处于 `running` 时再带 `jobId` + `waitSeconds=45` 继续等待）。用户选择 AI 慢动作补帧时传 `aiInterpolation=true`，首次使用按需下载约 10.6 MB 模型，在设备上处理 SDR 慢动作，完成后按 `artifact.quality.interpolatedFrames` 报告实际生成帧数。必须看到 `status="completed"` 且附真实 `artifact` 与 `qa` 才能报告导出成功。
7. **`video_trends`**：读取或管理热点浏览器抓取的垂类爆款快照（`list` / `get` / `delete`），供选题与结构拆解复用。

## 剪辑审美与生产护栏

- **禁止词中硬切、保留自然气口**：句中保留 220–400ms、句末保留 250–600ms 气口，不要强行把 `overridePauseMs` 压到 150ms 以下。
- **移动端硬件安全上限**：全屏切镜优先用 `insert_broll`（主轨单路切换 + `DetachedVoice` 音轨），仅在确需同屏双画面时用 `addPipTracks`（同时间最多 1 路视频 PiP，避免中低端手机硬件解码器耗尽）。
- **特效克制**：信息流广告仅在黄金 3 秒钩子、核心卖点切换或价格利益点处使用 `flash_white` / `zoom_punch` / `pop` 贴纸，避免全片堆砌导致廉价感。
- **自定义模板闭环（Recipe）**：成片效果好时可用 `video_storyboard(action="save_recipe", fromCurrentPlan=true, recipe={name, tags, workflowSteps, notes})` 一键从当前成片快照固定版式（含画幅、分屏、已校准的 `captionStyle/layout`、字体、闪避与节奏）并绑定选镜流程；后续 `get_edit_brief` 自动注入 `savedRecipes` 索引，新片直接调 `video_storyboard(action="apply_recipe", recipeId=...)` 原子套用硬版式并按返回的 `workflowSteps` / `modelInstructions` 对照执行。
- **防死循环诊断护栏**：若 `video_plan` 返回 `diagnostics.loopWarning`（同一镜头连续修改多次且警告未减少），立即换镜或按 `suggestedUndoVersion` 撤回，禁止继续盲目微调；随时可用 `video_storyboard(action="get_diagnostics")` 查看近期版本轨迹。
