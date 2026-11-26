# AntiGem CN · 原生协议能力映射与版本审计基线

> 最后审计日期：2026-11-25
> 目标分支：`origin/zh-cn` (`1e8b9ecc`)

本文档记录 AGY、Codex、OpenCode 三大 Provider 的实测 CLI 版本、官方协议来源、字段与前端模型映射、实测验证结论、剩余协议限制以及后续 CLI 升级时的轻量审计流程。

---

## 一、实测版本与权威来源

| Provider | 实测安装版本 | 传输协议 | 权威参考与导出方式 |
|---|---|---|---|
| **AGY** | `agy 1.5.16` | Hub Wire Protobuf (`LanguageServerService.proto`) + 本地 SQLite 轨迹库 | `agy --help`、`agy changelog`、`agy acp --help`、`https://antigravity.google/docs/cli/statusline/`、`protocol-agy-proto` |
| **Codex** | `codex-cli 0.171.0` | `codex app-server` JSON-RPC 2.0 / WebSocket | `codex app-server generate-ts` (98 TS files)、`codex app-server generate-json-schema` (39 JSON schemas)、`openai/codex` `app-server-protocol` |
| **OpenCode** | `opencode serve` v2 HTTP/SSE (Bridge 托管) | `/api/opencode/x/...` HTTP + `/event` / `/global/event` SSE | `https://opencode.ai/docs/compaction/`、`https://opencode.ai/docs/warming/`、`https://opencode.ai/docs/cli/commands`、`opencode-mobile-reference/api/*.openapi.yaml` |

---

## 二、统一模型与 Provider 原生字段映射

### 1. 结构化消息块 (`StructuredBlock`)

| 语义块 | AGY (`TrajectoryEngine`) | Codex (`CodexTranscript`) | OpenCode (`OpenCodeTranscript`) |
|---|---|---|---|
| `Thinking` | `PLANNER_RESPONSE.thinking` | `item.type == "reasoning"` (`summary` / `content`) | `Part.Kind.REASONING` |
| `Text` (`isIntermediate` / `isFinal`) | `PLANNER_RESPONSE.response`（同轮后接工具时 `isIntermediate = true`） | **原生 `AgentMessage.phase`**: `commentary` → `isIntermediate=true`；`final_answer` → `isFinal=true`；`partial_answer`/`null` → 保留正文 | `Part.Kind.TEXT`（同轮后接工具时 `isIntermediate = true`） |
| `ToolExecution` | `run_command` / `view_file` / `edit` / `grep` / `find` / `mcp` 等 | `commandExecution` / `mcpToolCall`（含 `argumentsRaw` & `progress`） / `dynamicToolCall`（含 `contentItems`） / `webSearch` / `imageView` / `imageGeneration` | `Part.Kind.TOOL`（含 `toolInput` / `toolOutput` / `exitCode`） |
| `PlanProgress` | 计划工具/Artifact | `turn/plan/updated` (`PlanStepItem`) | `todowrite` 工具 |
| `SubagentActivity` | `INVOKE_SUBAGENT` / `BROWSER_SUBAGENT` | `subAgentActivity` (`agentThreadId`, `agentPath`, `kind`, `model`, `reasoningEffort`) & `collabAgentToolCall` (`receiverThreadIds`, `tool`, `agentsStates`) | `task` / `agent` / `subagent` 工具 |
| `FileDiff` | 文件编辑工具差异 | `fileChange` (`changes[]`) + `turn/diff/updated` | `edit` / `write` / `patch` 工具输出 |
| `InteractionRequest` | `requested_interaction` / `ask_question` | `item/tool/requestUserInput` + 审批队列 | `permission.asked` / `form.created` / `question` |
| `CompactionEvent` | `compaction_info.compacted_at_step_indices` / `CHECKPOINT` | `contextCompaction` item / `thread/compacted` | `compaction` / `summary` 消息 & `session.compaction.*` |
| `ModelSwitchEvent` | 轮次模型变化分割线 | `model/rerouted` (`fromModel`, `toModel`, `reason`) | 轮次模型变化分割线 |
| `RawEventFallback` | 未归类步骤保底 | 未知 `ThreadItem` 类型保底 | 未归类事件保底 |

### 2. 三层上下文与 Token 统计 (`ContextWindowState` / `TurnUsageStats` / `SessionUsageSummary`)

| 统计范围 | AGY | Codex (`0.171.0`) | OpenCode (v2) |
|---|---|---|---|
| **当前上下文** | `AgentStateUpdate.context_window_usage`（含 `estimated_tokens_used`、`max_context_tokens`、`token_groups`、`estimated_after_compaction`）；缺帧回退最近请求 `LAST_KNOWN` | `thread/tokenUsage/updated` 的 `last.inputTokens` + `modelContextWindow` | 最近步骤 `input + cacheRead + cacheWrite`；有效容量 = `limit.input ?: limit.context`；自动压缩阈值 = `usable - buffer`（默认 `max(16k, 15%)`，支持配置覆盖） |
| **当前轮次** | 按每个完成 `PLANNER_RESPONSE` 汇总 `ModelRequestUsage`（彻底消除最后输入与累计输出/缓存混算 Bug），分离 `thinking_output_tokens` 与可见输出；接入 `cost_summary.turn_costs` | `total - usageBase` 实时更新（流式期间不再置空），分离 `reasoningOutputTokens` 且不重复计入 `outputTokens` | 随 `session.step.ended` 实时累计（流式期间不再置空），独立保留 `reasoningTokens` 与 `outputTokens` |
| **会话累计** | 全轮次累加 + `cost_summary.total.cumulative_total.estimated_cost_usd` + `modelRecords` + `compactionRecords` | `thread/tokenUsage/updated` 的 `total`（历史恢复由 `applyMeta` 补全） | 全助手步骤累加 + `cost` + `modelRecords` + `compactionRecords` |

### 3. 实时运行状态与 Android Live Updates

- **统一数据源**：三大 Provider 各自输出 `AgentRunSnapshot`，`ChatViewModel.activeRunStates` 聚合后注入 `ChatCompletionMonitor.liveRunStates`，统一驱动：
  1. 聊天页 `TurnStatusPill(snapshot)`（阶段、计时器、目标对象、步数、子 Agent 数、同类操作语义聚合）
  2. 会话列表运行指示
  3. Android 标准实时通知 `AgentLiveUpdateNotification`（`POST_PROMOTED_NOTIFICATIONS` + `setRequestPromotedOngoing(true)` + Chronometer + 静音低干扰渠道）
- **Codex 新增实时状态**：`model/safetyBuffering/updated`、`item/mcpToolCall/progress`、`hook/started|completed`、`item/autoApprovalReview/started|completed`、`modelProvider/authRecoveryStarted|Completed`、`sleep`。
- **AGY 新增实时状态**：`AgentStateUpdate.background_tasks_update`（非守护后台任务与定时器计数）。
- **OpenCode 新增实时状态**：`session.status` (`idle`/`busy`/`retry`) + `session.compaction.*` + 官方 `warming` 配置状态展示（默认关闭，明确提示保活请求会产生额外费用）。

---

## 三、真实 CLI 验证记录与架构取舍

1. **AGY `--resume` 真实双向验证（2026-11-25 实测通过）**：
   - 执行 `agy --output-format json -p="Reply with exactly one word: PONG42"` 生成 `conversation_id = b571e821-5a2c-4a18-a3d3-5a0c602d1cb9`，落盘 `~/.gemini/antigravity-cli/conversations/b571e821-5a2c-4a18-a3d3-5a0c602d1cb9.db` (`458,752` B)，实测 `usage` 满足 `total_tokens == input_tokens + output_tokens` 且 `output_tokens (28) >= thinking_tokens (23)`。
   - 执行 `agy --resume b571e821-5a2c-4a18-a3d3-5a0c602d1cb9 --output-format json -p="..."` 成功恢复同一会话并召回 `PONG42`，`num_turns = 2`，`cache_read_tokens = 6870`，同一 DB 增长至 `524,288` B。
   - 结论：**AGY 正式启用同会话恢复 (`agy --resume <id>`)**，并保留前台活跃轮次停止确认保护。
2. **AGY Hub vs `agy acp` 取舍**：继续以 Hub Protobuf 作为统一前端主通道，保留完整多会话、`token_groups`、配额、远程项目与语音能力；原生终端模式直接调用 `agy --resume <id>`。
3. **OpenCode TUI 连接现有 Server 分析**：`agy_ide_bridge` 为托管的 `opencode serve` 分配随机环回端口和内部随机 `OPENCODE_SERVER_PASSWORD`（不向客户端暴露），因此 `NativeCliTuiLauncher` 预留可选 `serverUrl`（支持 `--server <url> --session <id>`），在未提供外部 Server URL 时安全降级为共享会话库的 `opencode --session <id>`。
4. **OpenCode 缓存保温 (`warming`)**：完全沿用官方 `opencode.json` 的 `warming` 机制，客户端不伪造保活请求，默认关闭并在界面明确提示额外 Token 成本。

---

## 四、后续 CLI 升级轻量审计清单

每次升级本地 CLI 后，按以下 4 步快速核对新增能力：

1. **AGY**：运行 `agy --version && agy changelog | head -n 80`，对照 `LanguageServerService.proto` 检查 `AgentStateUpdate`、`ModelUsageStats`、`ContextWindowUsage`、`ConversationCostSummary`、`BackgroundTasksUpdate` 是否有新增字段。
2. **Codex**：运行 `codex --version && codex app-server generate-ts --out /tmp/codex-ts`，对比 `ServerNotification.ts`、`v2/ThreadItem.ts`、`MessagePhase.ts`、`v2/ThreadTokenUsage.ts` 与 `CodexTranscript.kt`。
3. **OpenCode**：检查 `opencode --version`、`/doc` OpenAPI schema 与 `opencode.ai/changelog`，核对 `/model` 的 `limit.*`、`/config` 的 `compaction`/`warming` 字段及 `/event` / `/global/event` 新增事件类型。
4. **验证**：在外部构建环境运行 `:app:testTermuxDebugUnitTest`（`CodexTranscriptTest` / `OpenCodeTranscriptTest`）与真机验收。
