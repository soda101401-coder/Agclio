---
name: video-edit
description: Edit talking-head and mobile videos through Agclio's local video studio MCP (inspect probe, read packed transcript, apply incremental edit plans, and trigger hardware export).
---
<!-- agclio-builtin-skill: video-edit -->

# Agclio 手机视频剪辑工作流

当用户要剪辑手机视频、去除口癖/卡壳/重录/停顿、修改字幕断句与错字、调整画幅或导出成片时，严格遵守以下工作流。

## 核心原则

1. **绝不直接拼长串 FFmpeg 命令**：所有剪辑决策都通过内置 `agclio-video` MCP（4 个精简工具）生成不可变版本化的 `EditPlan v1..vN`，由 Android 端 Media3 实时预览并硬件导出。
2. **先读高密度转写稿，再做增量修改**：永远先调用 `video_transcript` 获取压缩后的口播稿（带 `[#id..#id | 起止时间]`），不要臆造时间戳或词编号。
3. **每次修改都是增量 Patch**：`video_plan` 会自动在当前激活版本的基础上增量合并，只传本次要改的字段（例如只改 `captionPreset` 或只传 `addCutTokenIds`），不会丢失之前的删减与设置。

## 四步标准流程

1. **`video_inspect`**：读取当前会话的源视频信息（分辨率、时长、帧率）、当前激活版本、已节省时长和当前剪辑参数。
2. **`video_transcript`**：读取压缩口播稿。每行带有 `[#start..#end | 00.00-02.15]` 标记；已被自动标删的词会用 `~~删除线~~` 标出。
3. **`video_plan`**：根据用户意图提交增量参数：
   - 节奏预设：`style` 支持 `"tight"`（紧凑口播，停顿 >300ms 压缩、1.15x 推镜）、`"natural"`（自然节奏，停顿 >500ms 压缩、1.10x 推镜）、`"podcast"`（播客长谈，停顿 >800ms 压缩、不推镜）。
   - 画幅与字幕：`aspectRatio`（`"9:16"` / `"16:9"` / `"1:1"` / `"original"`），`captionPreset`（`"clean"` / `"bold_card"` / `"minimal"` / `"off"`）。
   - 开关项：`removeFillers`、`removeRetakes`（自动连带删除重录提示词前的废句）、`removePauses`、`punchIn`。
   - 精准增删词：`addCutTokenIds`（追加删除的词 ID）、`addRestoreTokenIds`（恢复误删的词 ID）。
   - 字幕纠错：`mergeReplaceTerms`（键值映射，如 `{"阿克里奥": "Agclio"}`）。
4. **`video_export`**：用户确认预览效果后，调用 `video_export` 触发 Android 端硬件导出（支持 `resolution`: `"1080p"` / `"720p"` / `"source"` 与 `includeSrt`: `true/false`）。

## 剪辑审美护栏

- **保留自然气口**：系统会自动在句中保留 220–400ms、句末保留 250–600ms 气口，不要强行把 `overridePauseMs` 压到 150ms 以下导致机械卡顿。
- **重录只留最后一遍**：口播中出现「重来 / 不对 / 说错了 / 卡壳了」时，引擎会自动连带删除前面未说完的废句；如果用户明确要保留某句，使用 `addRestoreTokenIds` 精确恢复。
- **反闪烁保护**：短于 400ms 的孤立碎片段会被自动桥接合并，避免画面闪跳。
