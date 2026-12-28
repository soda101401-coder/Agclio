---
name: video-edit
description: Edit talking-head and multi-track mobile videos through Agclio's local video studio MCP (discover sessions, register multi-asset media, inspect probe and timeline, read packed transcript, apply incremental multi-clip/B-roll/speed/color/BGM/overlay edit plans with before/after diff, undo versions, and trigger verified hardware export).
---
<!-- agclio-builtin-skill: video-edit -->

# Agclio 手机视频剪辑工作流

当用户要剪辑手机视频、多素材拼接、插入 B-roll 空镜、调速/调色/转场、配 BGM 自动闪避或花字标题、去除口癖/卡壳/重录/停顿、修改字幕断句与错字、调整画幅、撤回上一轮改动或导出成片时，严格遵守以下工作流。

## 核心原则

1. **绝不直接拼长串 FFmpeg 命令**：所有剪辑决策都通过内置 `agclio-video` MCP（5 个工具）生成不可变版本化的 `EditPlan v1..vN`，由 Android 端 Media3 单通道硬件编解码导出并执行机械化 QA 核验。
2. **自动发现会话，不逼用户背 `planId`**：如果用户没有提供 `planId`，直接调用 `video_session(action="latest")` 或 `video_session(action="list")` 找到最近激活的视频工程；`video_inspect` / `video_transcript` / `video_plan` / `video_export` 省略 `planId` 时也会自动落到最近活跃会话。
3. **按需读取高密度信息**：口播编辑调用 `video_transcript` 获取带词 ID、源时间的压缩稿；`~` 表示估计或未核实的词时码，VAD 仅为音频能量区间而非文字。视觉编辑优先 `video_inspect` 获取固定版本时间轴与素材池，确需看画面时才传 `frameTimesMs`（输出时间，1–12 个点），一次返回真实源帧联系表和实际 PTS；不把源帧当作渲染滤镜结果。不臆造时码或词编号。
4. **每次修改都是增量 Patch，改完给清晰前后对比**：`video_plan` 会自动在当前激活版本基础上增量合并，并返回结构化 `diff`（版本变化、成片时长变化与改动清单）。回复用户时用 2–3 句讲清「改了什么、省了多少时长、当前版本号」，并提醒用户可随时切回视频剪辑页试播或直接说「撤回这一轮」。
5. **大改前先确认策略**：当用户需求宽泛（例如「帮我剪好看一点」）或会删掉超过 45% 原片时长时，先用自然语言简明列出剪辑策略并等用户确认后再动手；当用户已明确下达具体指令（例如「去口癖、加个 BGM、改成 9:16」）时直接执行。

## 五工具标准流程

1. **`video_session`**：
   - `action="latest"`：获取最近活跃会话摘要（`planId`、文件名、版本、时长）。
   - `action="list"`：列出全部已保存会话供多项目切换或重启恢复。
   - `action="add_asset"`：向工程素材池注册新的视频、图片或音频素材（`asset: { assetId, kind: "video"|"image"|"audio", probe, label }`），供拼接、B-roll 或 BGM/配音引用。
   - `action="undo"`：一键撤回当前轮次改动（回退到上一版本）。
   - `action="select_version"`：切换到指定 `version`（支持任意版本回滚或重做）。
2. **`video_inspect`**：读取固定 `version`、源视频信息、素材池（`assets`）、独立音轨（`audioTracks`）、花字贴片（`overlays`）及真实时间轴。可传输出 `startMs/endMs`、`maxSegments`；结果列头一次，行对应稳定片段 ID、素材 ID、倍速和源/输出时间，按 `nextStartMs` 续读。可选 `frameTimesMs` + `sampling`（`sync` 快速关键帧概览或 `nearest` 近帧），或 `sceneOverview: true` 做粗采样镜头概览。
3. **`video_transcript`**：按固定 `version` 和可选源 `startMs/endMs` 读取压缩口播稿。每行带有 `[#start..#end | 00.00-02.15]` 标记；已被自动标删的词会用 `~~删除线~~` 标出。
4. **`video_plan`**：根据用户意图提交增量参数；可一次传有序 `patches` 数组，所有修改同一原生事务生成一个版本：
   - 节奏预设：`style` 支持 `"tight"`（紧凑口播，停顿 >300ms 压缩、1.15x 推镜）、`"natural"`（自然节奏，停顿 >500ms 压缩、1.10x 推镜）、`"podcast"`（播客长谈，停顿 >800ms 压缩、不推镜）。
   - 画幅与字幕：`aspectRatio`（`"9:16"` / `"16:9"` / `"1:1"` / `"original"`），`captionPreset`（`"clean"` / `"bold_card"` / `"minimal"` / `"off"`）。
   - 开关项：`removeFillers`、`removeRetakes`、`removePauses`、`punchIn`。
   - 精准增删词：`addCutTokenIds`（追加删除的词 ID）、`addRestoreTokenIds`（恢复误删的词 ID）。
   - 任意时间区间精剪（含无言画面）：`rangeEdits: [{"action":"cut","startMs":12300,"endMs":14100,"timeline":"source"}]`，`restore` 恢复精确源区间。用 `"timeline":"output"` 时传 `expectedVersion`。
   - 多素材多轨剪辑操作（`addClipOps`）：
     - `{"op":"append_clip","assetId":"clip_2","srcStartMs":0,"srcEndMs":4000,"speed":1.0,"volume":1.0}`：拼接新视频/图片片段。
     - `{"op":"insert_broll","assetId":"broll_1","outStartMs":2000,"outEndMs":5000,"keepPrimaryAudio":true}`：在主轨画面插入全屏 B-roll 空镜，同时自动将原人声分离到独立音轨保持连贯不断句、字幕不错位（单路视频硬解零 OOM）。
     - `{"op":"set_clip_speed","segmentIndex":0,"speed":1.5}`：片段或全局变速（`0.25x–4.0x`），自动重算成片时长与字幕时码。
     - `{"op":"set_clip_audio","segmentIndex":0,"volume":0.8,"muted":false}`：调节片段音量或静音。
     - `{"op":"set_clip_color","segmentIndex":0,"colorGrade":{"preset":"cinematic","brightness":0.05,"contrast":0.1,"saturation":0.1}}`：应用调色预设（`warm`/`cool`/`cinematic`/`vivid`/`bw`）或手动亮度/对比度/饱和度。
     - `{"op":"set_clip_transform","segmentIndex":0,"scale":1.15,"focusX":0.5,"focusY":0.38,"rotationDegrees":0}`：自定义缩放、构图锚点或旋转。
     - `{"op":"set_clip_transition","segmentIndex":1,"transitionIn":{"kind":"fade_black","durationMs":300}}`：黑场淡入/淡出转场。
     - `{"op":"split_segment","segmentIndex":0,"offsetMs":2500}` / `{"op":"delete_segment","segmentIndex":1}` / `{"op":"reorder_segments","order":[1,0]}`：拆分、删除、重排片段。
   - 独立音轨与自动闪避（`addAudioTracks` / `removeAudioTrackIds` / `ducking`）：添加循环 BGM、旁白或音效（默认人声说话时 BGM 自动闪避 `-12dB`，20ms 起音、250ms 释放）。
   - 花字/标题/角标（`addOverlays` / `removeOverlayIds`）：添加定时标题卡（`title`）、重点提示卡（`callout`）、底部人名条（`lower_third`）或水印（`watermark`），单通道 GPU 渲染不遮挡安全区。
   - 字幕纠错：`mergeReplaceTerms`（键值映射，如 `{"阿克里奥": "Agclio"}`）。
5. **`video_export`**：用户要求导出时，提交固定 `planId` / `version`，可选 `resolution`: `"1080p"` / `"720p"` / `"source"` 与 `includeSrt`: `true/false`。返回 `jobId` 和实际队列状态，不能称为成片已完成。之后用同一工具的 `jobId` 查询状态；仅 `completed` 且附真实 `artifact`（含机械化 QA 核验结果 `qa`）才能报告导出成功。

## 剪辑审美与生产护栏

- **禁止词中硬切、保留自然气口**：系统自动对齐词边界并在句中保留 220–400ms、句末保留 250–600ms 气口，不要强行把 `overridePauseMs` 压到 150ms 以下导致机械卡顿。用户明确指定的实际时间切点使用 `rangeEdits`，不会被自动气口、桥接规则偷偷改动。
- **重录只留最后一遍**：口播中出现「重来 / 不对 / 说错了 / 卡壳了」时，引擎会自动连带删除前面未说完的废句；若用户明确要保留某句，使用 `addRestoreTokenIds` 精确恢复。
- **B-roll 音画分离与防爆音保护**：插入 B-roll 默认保留主讲人声并把 B-roll 画面放入主视频序列，避免手机多路视频硬解 OOM；短于 400ms 的孤立碎片段会被自动桥接合并，所有切点自动加微淡入淡出避免音频爆音。
