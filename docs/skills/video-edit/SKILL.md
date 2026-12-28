---
name: video-edit
description: Edit talking-head and mobile videos through Agclio's local video studio MCP (discover sessions, inspect probe, read packed transcript, apply incremental edit plans with before/after diff, undo versions, and trigger hardware export).
---
<!-- agclio-builtin-skill: video-edit -->

# Agclio 手机视频剪辑工作流

当用户要剪辑手机视频、去除口癖/卡壳/重录/停顿、修改字幕断句与错字、调整画幅、撤回上一轮改动或导出成片时，严格遵守以下工作流。

## 核心原则

1. **绝不直接拼长串 FFmpeg 命令**：所有剪辑决策都通过内置 `agclio-video` MCP（5 个工具）生成不可变版本化的 `EditPlan v1..vN`，由 Android 端 Media3 实时预览并硬件导出。
2. **自动发现会话，不逼用户背 `planId`**：如果用户没有提供 `planId`，直接调用 `video_session(action="latest")` 或 `video_session(action="list")` 找到最近激活的视频工程；`video_inspect` / `video_transcript` / `video_plan` / `video_export` 省略 `planId` 时也会自动落到最近活跃会话。
3. **按需读取高密度信息**：口播编辑调用 `video_transcript` 获取带词 ID、源时间的压缩稿；`~` 表示估计或未核实的词时码，VAD 仅为音频能量区间而非文字。视觉编辑优先 `video_inspect` 获取固定版本时间轴，确需看画面时才传 `frameTimesMs`（输出时间，1–12 个点），一次返回真实源帧联系表和实际 PTS；不把源帧当作渲染滤镜结果。不臆造时码或词编号。
4. **每次修改都是增量 Patch，改完给清晰前后对比**：`video_plan` 会自动在当前激活版本基础上增量合并，并返回结构化 `diff`（版本变化、成片时长变化与改动清单）。回复用户时用 2–3 句讲清「改了什么、省了多少时长、当前版本号」，并提醒用户可随时切回视频剪辑页试播或直接说「撤回这一轮」。
5. **大改前先确认策略**：当用户需求宽泛（例如「帮我剪好看一点」）或会删掉超过 45% 原片时长时，先用自然语言简明列出剪辑策略并等用户确认后再动手；当用户已明确下达具体指令（例如「去口癖并改成 9:16」）时直接执行。

## 五工具标准流程

1. **`video_session`**：
   - `action="latest"`：获取最近活跃会话摘要（`planId`、文件名、版本、时长）。
   - `action="list"`：列出全部已保存会话供多项目切换或重启恢复。
   - `action="undo"`：一键撤回当前轮次改动（回退到上一版本）。
   - `action="select_version"`：切换到指定 `version`（支持任意版本回滚或重做）。
2. **`video_inspect`**：读取固定 `version`、源视频信息及真实时间轴。可传输出 `startMs/endMs`、`maxSegments`；结果列头一次，行对应稳定片段 ID 和源/输出时间，按 `nextStartMs` 续读。可选 `frameTimesMs` + `sampling`（`sync` 快速关键帧概览或 `nearest` 近帧），一次接收带标注真实源帧 JPEG、实际源 PTS 及可映射的输出时码，不需要为每帧发一次工具请求。做全局视觉初筛时，改用 `sceneOverview: true`（与 `frameTimesMs` 二选一），在指定输出范围内粗采样最多48次、选出至多12张代表帧并给近似镜头区间；稀疏采样可能漏掉短镜头，不是帧精度的剪辑点，需精剪时再请求邻近实际帧。
3. **`video_transcript`**：按固定 `version` 和可选源 `startMs/endMs` 读取压缩口播稿。每行带有 `[#start..#end | 00.00-02.15]` 标记；已被自动标删的词会用 `~~删除线~~` 标出。
4. **`video_plan`**：根据用户意图提交增量参数；可一次传有序 `patches` 数组，所有修改同一原生事务生成一个版本：
   - 节奏预设：`style` 支持 `"tight"`（紧凑口播，停顿 >300ms 压缩、1.15x 推镜）、`"natural"`（自然节奏，停顿 >500ms 压缩、1.10x 推镜）、`"podcast"`（播客长谈，停顿 >800ms 压缩、不推镜）。
   - 画幅与字幕：`aspectRatio`（`"9:16"` / `"16:9"` / `"1:1"` / `"original"`），`captionPreset`（`"clean"` / `"bold_card"` / `"minimal"` / `"off"`）。
   - 开关项：`removeFillers`、`removeRetakes`、`removePauses`、`punchIn`。
   - 精准增删词：`addCutTokenIds`（追加删除的词 ID）、`addRestoreTokenIds`（恢复误删的词 ID）。
   - 任意时间区间精剪（含无言画面）：`rangeEdits: [{"action":"cut","startMs":12300,"endMs":14100,"timeline":"source"}]`，`restore` 恢复精确源区间。区间为左闭右开毫秒；显式时间操作覆盖自动/词级规则，后一次范围操作覆盖前一次，部分词被剪不再生成完整假字幕。用 `"timeline":"output"` 时传 `expectedVersion` 为刚读取的版本，一批输出坐标都以该版本为准；跨剪口删除只删除实际保留的源区间，跨剪口恢复则包含间隔源片段。`clearRangeEdits:true` 仅清除手动时间覆盖。
   - 字幕纠错：`mergeReplaceTerms`（键值映射，如 `{"阿克里奥": "Agclio"}`）。
5. **`video_export`**：用户要求导出时，提交固定 `planId` / `version`（省略版本时固定提交时的活跃版本），可选 `resolution`: `"1080p"` / `"720p"` / `"source"` 与 `includeSrt`: `true/false`。返回 `jobId` 和实际队列状态，不能称为成片已完成。之后用同一工具的 `jobId` 查询状态；仅 `completed` 且附真实 `artifact` 才能报告导出成功。用户要求取消时以 `jobId`、`action="cancel"` 请求取消。

## 剪辑审美与生产护栏

- **禁止词中硬切、保留自然气口**：系统自动对齐词边界并在句中保留 220–400ms、句末保留 250–600ms 气口，不要强行把 `overridePauseMs` 压到 150ms 以下导致机械卡顿。用户明确指定的实际时间切点使用 `rangeEdits`，不会被自动气口、桥接规则偷偷改动。
- **重录只留最后一遍**：口播中出现「重来 / 不对 / 说错了 / 卡壳了」时，引擎会自动连带删除前面未说完的废句；若用户明确要保留某句，使用 `addRestoreTokenIds` 精确恢复。
- **反闪烁与防爆音保护**：短于 400ms 的孤立碎片段会被自动桥接合并，所有切点自动加微淡入淡出避免音频爆音。
