# 聊天与 Agent 专用标准

[UI 标准索引](../ui-design-system-v1.md) · [公共控件](components.md) · [动效编号](motion.md) · [反馈与状态](feedback.md)

## 快捷面板与输入区

- 用 `DsButtonAnchoredPopup` 锚定输入框胶囊。选中不关闭，不抢输入焦点；按可用空间协同 IME，超高内容在卡片内滚动。
- 工作区、模型、加号锚定卡片首次有效定位后再启动 M05/M06；键盘收放时持续跟随胶囊，不重复入场、不等待固定时长，不改原有焦点策略。
- 快捷面板放可直接选择的模式和一键切换的功能，同时显示额度与当前模型。输入框加号保留需要选择附件、目标或配置的入口，例如 ACP 会话设置、目标、技能和 MCP。权限不猜当前值、不预选高权限；明确单轮范围并按能力提供撤销。AGY 的完整权限须提示自动命令和工作区外访问。
- 顶栏默认放历史导航、中央 Agent 胶囊（`ChatTopBarGestureSwipeCapsule`）和新建会话；切至「右上工作区 + 悬浮状态卡」布局时，右上角替换为 `ChatTopBarWorkspaceButton`（含本地运行态角标及 `Projects / Git / Runtime` 弹窗），新建对话仍可从历史抽屉或上拉手势进入。
- 顶栏中央胶囊支持左右横滑切换 Agent 与下拉展开 `TopBarMorphingContextHudOverlay`（上下文进度、会话用量、可折叠会话级 MCP 状态 `HudMcpSection` 及 Diff/终端/服务日志入口）；会话遥测详情共用 `ChatTelemetryContent`，切换会话时关闭；原生 CLI 入口留在输入框加号菜单。
- 单条回复底栏（`AssistantMessageFooter`）统一使用 `onSurface` 72% 不透明度的公共图标（复制、全文选择、朗读、二次确认重新生成、原始载荷与产物入口），右侧仅通过 `ReplyUsageLink` 露实际耗时，金额、额度和估算放二级详情。
- 「工作区与子任务布局」保留两种装配，共用同一套无边框状态正文 `UnifiedExecutionStatusBody`：
  - 默认底栏：左工作区胶囊（`ChatComposerWorkspaceControl`）、右计划/子任务共享状态胶囊（`ChatComposerExecutionPlanSlot`），点击向上弹出 `DsFloatingPopover`。
  - 「右上工作区 + 悬浮状态卡」：计划/子任务统一置于输入框上方悬浮状态卡（`ChatComposerAttachedStatusCard`）并向上展开。
- **滚动折叠液态玻璃胶囊（`ChatInputCollapsedCapsule`）**：仅在无草稿、无附件、无排队消息、无菜单/听写及无阻塞性审批/离线态时允许随滚动收起，并同步收起上方工作区行、运行状态入口与 `PlanModeStatusBar`。胶囊复用 `DsMaterial` 液态玻璃背板（无背板时回退 `dsSubtleSpecularHighlight`）+ `dsFloatingControlBorder()` + `dsFloatingControlElevation()`；运行态显示带 `agentLabelShimmer` 扫光的「回复」文案、最多 2 项精简元信息（计划进度 / 活跃子任务数 / 计划模式）与独立 `42.dp` 圆形停止按钮；等待审批、等待输入或限流态切为警告描边与提示文案并隐藏停止按钮。
- 快捷面板按运行方式、模式、推理和权限的统一顺序按整行呈现，按当前会话能力显示。Claude 的执行和计划独立展示，计划期间调整的执行权限在退出计划时应用。可用的速度放在权限之后。Paseo 的 Codex 计划设置归入模式，独立的审批预设归入权限。
- Codex「持续执行」只在原生模型支持时从快捷面板开关，不列为推理档；开启时不显示普通推理档。
- Claude 会话提供原生 Ultracode 开关时显示在快捷面板。DSH 在原生会话支持 `/plan` 时显示「执行 / 计划」，Agent 预设单独呈现。Paseo 工具步骤的折叠状态也在面板内直接切换。
- 「后台继续」只在快捷面板中提供给已核实的原回合。普通发送不插入邀请卡；启用后才显示本轮保留状态和停止操作，历史结果可关闭。
- 输入框随内容增长，只在底部上下文进度线开启时预留其高度。引用进入可编辑草稿，不自动发送。排队消息统一使用 `QueuedMessagesCard`。历史菜单锚定对应条目，退出动画后执行操作；余额、充值和明细只按实际状态与链接展示。

### 输入框上方子任务与计划运行态（强制规范）

- **单一入口，禁止叠放**：当前会话的计划与子任务运行态在输入框上方只允许存在一个入口——要么走底栏右侧 `ChatComposerExecutionPlanSlot`，要么走悬浮状态卡 `ChatComposerAttachedStatusCard`。严禁在其上方再叠放旧版 `ClaudeSubagentsControl` 胶囊或其他独立子任务条；有真实原生计划或子任务数据时才显示，不把普通工具步骤当任务清单，Codex 原生目标留原入口。
- **语义色与共享状态指示，禁用实心黑点/呼吸点**：禁止使用 `primary` / `onSurface` 实心黑点或任何呼吸点动画；运行中、等待审批/输入、完成、失败与中性态统一取自 `chatContentColors()` 语义色，并复用共享状态图标、`DsActivityIndicator`、`Modifier.agentLabelShimmer` / `Modifier.agentIconShimmer` 扫光，以及尾部实时状态行专属的四角星 `AgentWorkingSpark`。
- **统一液态玻璃容器与镜面描边**：悬浮状态卡（`ChatComposerAttachedStatusCard`）与底栏状态胶囊须对齐 `DsMaterial` 液态玻璃表面（`dsMaterialBackdrop`，无背板回退 `dsSubtleSpecularHighlight`）及统一镜面描边 `dsFloatingControlBorder()`，等待关注态仅在描边与图标使用警告语义色。
- **向上展开时底栏切换汇总标题**：悬浮状态卡向上展开后，底部触发条必须切换为精简汇总标题（如计划/子任务总览与计数），禁止继续复读展开列表第一行的步骤或子任务详情。

## 聊天手势导航

- 顶栏圆形按钮用 `DsCircleIconButton`。侧栏底部按钮独立悬浮并共用材质源；手势条背后延续列表渐隐，只有控件避让系统区域，不加整块底板。聊天只提供跳转底部，不加返回顶部。
- 历史和模型菜单共用长按滑选：长按后松手可继续点选；越过阈值才进入滑选，松手命中才提交，移出或取消不改选项。历史优先展示最近访问，切换保留滚动位置。视觉反馈及减少动效规则见[动效标准](motion.md)。
- 消息定位按用户提问索引，拖动时固定目标，松手跳转并停止跟随最新消息。保留右滑引用、原生文字选择、横向代码和表格滚动及系统返回。

## 历史会话管理（已确认）

- 保留顶部搜索原位及展开动效、Agent 滑动选择器、独立底部按钮。归档置于对话标题；全部展开/收起置于工作区分区标题，单个工作区整行展开/收起。
- 工作区按公共实色分组卡片呈现（`cardGroup` 圆角、`listItemGap` 间距）；无额外边框或阴影。标题显示会话数，同名工作区以路径区分。默认预览最近三个根会话并保留当前选中会话；完整历史进入工作区独立列表，沿用同一筛选、父子树及对象菜单。
- Agent 筛选与归档为独立范围；使用稳定工作区标识及会话 ID，保留项目指令、复制路径、子 Agent、置顶、归档和历史搜索等能力。

## Agent 执行展示（已确认）

- 用 `AgentExecutionGroup`、`AgentToolCallCard`、`AgentThinkingDisclosure`、`ThinkingAccordion`。常规记录默认收起；普通记录不套叠卡，审批、计划、产物、失败等可独立成卡。
- **轮次顶部锚定与扁平执行记录**：标准与简洁模式下，同一助手轮次的执行步骤统一由 `TurnExecutionSummaryCard` 扁平聚合并**锚定在轮次顶部**（紧随非补充用户消息边界），正文、审批、提问、媒体与错误保持原序紧随其后，避免流式中途胶囊跳动或分裂。`TurnExecutionSummaryCard` 使用无边框低对比度全宽嵌入条，点击原位展开明细；标题只概括步骤与未通过数量，不加玻璃高光、不重复播报实时运行文案。补充指令不另起一轮；单项失败不等于整轮失败，命令、路径和日志保留原文。
- **单一尾部实时运行行与上静下动分工**：收起态历史胶囊（`TurnExecutionSummaryCard`）保持静稳记录累计步数，展开后仅当前 `RUNNING` / `isStreaming` 行矢量图标叠加 `Modifier.agentIconShimmer` 斜向描边扫光；时间线尾部由 `AgentWorkingSpinner` 单行承载当前动作，使用 `chatContentColors()` 语义色、`AgentWorkingSpark` 四角星与 `Modifier.agentLabelShimmer` 扫光（等待审批/输入或开启减少动效时静止），且上方历史胶囊仅统计已完成步骤（进行中的思考与工具不提前计入次数），确保上层报历史完成数、下层报当前实时动作，不隐藏正在思考的状态。
- **纯思考过程**：标准模式下，只有思考的过程从流式到完成沿用同一个原位折叠胶囊（`AgentThinkingDisclosure` 实色、细描边、标准圆角，不叠加玻璃高光）。实时入场只播一次，完成后停止活跃着色，回看不重播；默认收起，手动选择优先。混合工具记录仍由轮次顶部 `TurnExecutionSummaryCard` 统一展示，不嵌套胶囊。
- **执行与思考前导图标（动作语义）**：`AgentThinkingDisclosure` 统一使用 `16.dp` `DsRoundedIcons.Reasoning`（流式态取 `chatContentColors().activity`，完成后回落 `onSurfaceVariant`，不得回退到 `AgentExecutionGroup` 默认 `Terminal` 图标）。`AgentToolCallCard` 在运行中与成功态保留工具动作语义图标（`16.dp`：写/改代码 `Edit`、命令 `Terminal`、读文件 `File`、列目录 `FolderOpen`、代码搜索 `Search`、联网搜索 `Globe`、读取网页 `Link`、生图 `Image`、MCP `Mcp`、计算 `Code`、系统通知 `Notifications`、其他工具 `Wrench`），着色沿用 `executionResultColor`（运行中取行为语义色，成功转为 `success` 语义色）；仅在失败（`ExecutionFailed`）、终止（`Stop`）、拒绝/取消（`Close`）及排队/等待审批/等待输入（`Clock`）时切换为状态图标。
- **文件改动 Diff 展示**：非详细模式下，同轮 `FileDiff` 合并为轮次底部默认收起的 `TurnFileDiffSummaryBar`（`14.dp` 圆角、`0.5.dp` 描边，展示文件数及 `+added / -removed` 语义色统计，缺失行统计时从 `diffPreview` 兜底解析）；展开为无嵌套卡的扁平列表 `CompactFileDiffList`（默认展示前 6 项），点击打开 `FileDiffPreviewSheet` 查看完整差异、切换文件、按行号跳转或打开原文件/Diff。详细模式与独立块使用 `FileDiffCard`。
- 普通本机 Codex 聊天的派工能力随会话接入，可切换的草稿统一显示「原生 / Paseo」。AGY 的 Hub / ACP 放在「连接方式」，Paseo 不自动替换当前 Agent。团队状态沿用聊天内现有展示。
- 首发需要创建原生会话时，Codex、DSH 和 Paseo 按确认的新会话 ID 和该次发送的客户端消息 ID 交接气泡。交接与完整时间线使用同一套提示词折叠，保留消息键、滚动状态和进行中的入场动效。Codex 模型目录切换作用域时，已选模型的显示名称在刷新期间连续显示。切换到其他会话不沿用，历史回看不重播；发送失败继续按真实失败处理。
- Codex 聊天不展示会话骨架。打开历史只呈现实际读取的消息，同会话刷新保留已展示的记录，直到同一会话的历史快照读取成功；重连或分页失败不清空已展示的记录；只有新空草稿显示欢迎页。真实加载失败和审批仍走原有反馈。
- Codex 子 Agent 按已确认的原生子会话计数。等待、查询和发消息显示在执行记录中，返回的子会话状态用来更新对应子 Agent。
- 连接状态复用 `DsConnectionNotice`，无原因用胶囊，有说明或辅助操作用卡片；只显示真能执行的重连或安装。

### 正式聊天接入与可选编辑器

- 简洁可隐藏明确的中间叙述，标准保留可展开的过程记录，详细不聚合。未知用途的文本不按语言或关键词猜成过程；思考、工具结果及中间叙述开关对实时、历史一致。交付物、失败、审批、提问仍可达。
- 阅读样式只影响正文。复制和全文选择取最终及非过程正文，排除思考和工具事件，不修改原始转录。问答回执默认收起，展开可查看已提交内容。工具和文件引用只进草稿；应用自有操作标签用公共图标，不改写模型原文。
- 路径、Diff 和产物走当前会话的文件路由和权限。事件 Diff 不冒充工作树或历史提交；打开、分享、下载和失败回退按文件能力处理。

## Agent 专用交互与内容

- **审批与问答**：复用 `AgentRequestFrame` 和现有公共问答组件，固定在输入区上方，长内容内部滚动。仅呈现协议实际支持的选项；长期授权独立、明确范围。防重复提交，切换页面不丢未答请求；保留原生校验、失败与拒绝原因。
- **正文**：复用 `MarkdownContent`、`CodeBlock`、`AssistantMessageFooter` 和 `SelectTextSheet`。保留聊天字号、公式、表格、Mermaid 和 HTML 预览，专业渲染不重写，代码执行沿用既有权限。表格宽时横滑，结构化单元格保留原文。
- **Mermaid**：图表卡片、工具图标和图表/代码切换均无外框，复制与全屏沿用代码块图标。图表在可用宽度内等比适配，卡片随内容和窗口宽度调整高度，不截断长图。全屏保留缩放，加载或解析失败时显示原文。
- **统计与额度**：复用 `DsMetricTile`、`DsMetricBar`、`MetricSourceBadge` 和现有额度组件。标明来源、单位、窗口、剩余或消耗，以及实测、估算、最近已知或未知；无数据不画进度。快速面板只放窗口、剩余和重置，窄屏与大字体允许改为纵向，不缩小正文。上下文摘要使用 `ActiveContextSummaryCard`、`LiveSummarizingCard` 与 `ContextSummaryCheckpointBanner`。

#### 附件、媒体与产物交付（已确认）

- 交付块（`StructuredBlock.ArtifactDelivery`）中的图片、视频、音频直接路由至统一媒体卡（`MarkdownImageView` / `MarkdownVideoView` / `MarkdownAudioView`），与正文媒体保持一致的预览、播放与下载体验。
- 普通交付文件使用 `ArtifactDeliveryCard`（`20.dp` 圆角、`0.5.dp` 描边，按扩展名着色类型徽章），同一条消息中相邻的普通交付文件合入 `ArtifactDeliveryGroupFrame`，逐行保留原有打开方式并配备三态圆形下载按钮 `MediaDownloadCircleButton`（空闲 / 下载中 / 已保存直开）；多文件合卡顶部提供「全部下载 / 已全部保存」。
- 上传附件用公共文件条目和上传进度，保留文件名、已知类型和大小、真实缩略图、可用的取消或重试；长名称从详情看全。已发送附件沿用原会话路由和权限。PDF 和单 APK 走原生预览，安装仍需用户选择系统安装；刷新远端文件不复用陈旧副本。

#### 文本链接与搜索高亮（已确认）

应用自有链接用正文色、下划线和原生点击反馈。搜索用中性背景、当前项暖色高亮，计数和前后导航以真实索引为准；不替换编辑器、终端的原生查找。

#### 聊天内容语义色（已确认）

配色由 [`ChatContentColors`](../../core-designsystem/src/main/kotlin/ai/antigem/theme/ChatContentColors.kt) 统一维护，与主题、品牌、正文样式分离；通知共享 [`AppleChatPalette`](../../core-ui-resources/src/main/kotlin/ai/antigem/core/resources/AppleChatPalette.kt)；运行态到 `DsStatusTone` 投影由 `RuntimeStatusPresentation.kt` 统一提供。切换配色须同步更新实时与历史正文；聊天正文的成功、失败、警告图标与对应提示沿用同一语义色，非聊天 Markdown 保留主题状态色；不覆盖代码、Diff 和 ANSI 的专用配色。动作色和结果色分开：成功、失败、等待审批、待回复各有语义，排队、取消和拒绝保持中性。计划进度只代表真实完成。

#### 消息发送反馈

新会话首条用户消息进入当前会话数据后，直接按正常气泡及日期分隔线显示，完整列表准备好后沿用同一消息键。历史还原先等完整列表，不挂载会改变已保存滚动位置的临时短列表。运行状态跟在对应消息之后，直接服从真实阶段，等待审批或任务结束时不再重新显示运行提示。

用户气泡按 Agent 提供的实际交付证据展示，前端不按模型定样式。确认未发出仅在原气泡下方显示红色短提示；有已验证的原消息重试能力才显示「重试」（本机 OpenCode 普通发送）。重试沿用原会话、附件、消息 ID 和已验证的连接，不动当前输入框或重排原生队列。ACP 普通发送遇到明确的协议拒绝时显示「消息未发出」；已保留气泡而断线或结果不明时显示「未确认送达」，不提供重试，也不自动重发。已见到 Agent 回复或开始执行不标成未知；草稿和停止沿用原来的会话控制。

#### 代码与工具输出（已确认）

复用 `CodeSyntax` 与 `CodeBlock`，保留原始命令、长行横滑、复制和全屏。只读记录不提供重新执行或网页预览。普通输出不按内容猜语言；只有明确语言的代码采用语法高亮。

## 运行故障通知

- 前台原会话通过公共顶部通知提示实时故障；可点「查看详情」复制脱敏诊断。提示消失后，输入区上方仍可回看本会话最近一条，直至手动清除、被替换或运行上下文释放。仅在内存中保存，最多 32 个会话。
- 优先使用提供方明确的事件。DSH 区分未发送、收件未确认、执行失败和会话保存失败；只有会话发布硬链接命中 EXDEV 才提示可能未保存。不可自动重发。每次显式发送的失败都可提示；同轮原生重复事件只提示一次。仅有状态的提供方须观察到同会话运行中转失败才提示；快照、旧记录、单个工具报错和取消不触发。
- 诊断只含提供方、时间、阶段、固定事件名、已知错误码及可用的序号；不复制原始载荷、文件路径、令牌和聊天正文。

## 实时任务通知

系统平台限制、比例、图标和生命周期见[实时任务通知布局](../agent-live-update-layout.md)。
