# 聊天与 Agent 专用标准

[UI 标准索引](../ui-design-system-v1.md) · [公共控件](components.md) · [动效编号](motion.md) · [反馈与状态](feedback.md)

## 快捷面板与输入区

- 推理控件完整展示原生可选项，超出宽度时单行横向滚动。单独的思考开关按开、关两档显示；与强度并存时放同一推理区标题旁，各自写回。AGY 同组模型档位沿用模型选择操作，提交原生模型 ID。
- 聊天输入栏外壳用 `AgclioDesign.radii.composer` 与 `DsSquircleShape`，收起的状态胶囊用胶囊轮廓；普通交付卡用 `AgclioDesign.radii.lg`，媒体与编辑器内部裁切保留专用形状（见 [圆角令牌与轮廓](geometry.md#圆角令牌与轮廓)）。
- 用 `DsButtonAnchoredPopup` 锚定输入框胶囊：选中不关闭、不抢输入焦点、协同 IME、超高内容卡内滚动。工作区、模型、加号锚定卡片首次有效定位后再启动 M05/M06，键盘收放持续跟随，不重复入场。
- 聊天 Dock 实测高度与 IME 每帧变化通过共享 `ChatDockPadding` 在测量、布局阶段读取；禁止将该尺寸逐帧读回聊天正文和输入栏的组合阶段。时间线跟尾继续使用原有单一去重锚点，历史阅读暂停跟尾时不得被键盘按回尾部。
- 快捷面板放可直接选择的模式与一键切换功能，同时显示额度与当前模型；加号菜单保留附件、目标、技能、MCP 及原生 CLI 入口。权限不猜当前值、不预选高权限，明确单轮范围并按能力提供撤销；AGY 完整权限须提示自动命令和工作区外访问。
- 顶栏默认放历史导航、中央 Agent 胶囊（`ChatTopBarGestureSwipeCapsule`）和新建会话；切至「右上工作区 + 悬浮状态卡」布局时右上角替换为 `ChatTopBarWorkspaceButton`（含本地运行态角标及 `Projects / Git / Runtime` 弹窗），新建对话仍可从历史抽屉或上拉手势进入。
- 顶栏中央胶囊支持左右横滑切换 Agent 与下拉展开 `TopBarMorphingContextHudOverlay`（上下文进度、一键压缩、会话用量、当前工作区/Git 状态、可折叠会话级 MCP 状态 `HudMcpSection`、活跃后台任务、本轮耗时及 Diff/终端/服务日志入口，展开时左右圆钮淡出让位）；服务日志入口仅在调试版本或当前错误/中断时显示；会话遥测详情共用 `ChatTelemetryContent`，切换会话时关闭。
- 聊天正文内所有可点击行内引用（本地文件/目录、Git Commit、会话链接 `conversation://`、网页链接 `https://`）统一通过 `MarkdownReferencePills.kt` 渲染为「语义彩色图标 + `hairline` 描边 + 圆角胶囊」，与不可点击的普通无边框浅灰底行内代码明确区分；裸网页 URL 自动缩为域名标签，点击打开原地址。
- 聊天内嵌的状态与结果汇总卡片（`TurnFileDiffSummaryBar`、`ActiveContextSummaryCard`、`LiveSummarizingCard`、`ContextSummaryCheckpointBanner`）统一共用 `ChatInlineStatusCard`（`16.dp` 左右外边距、`AgclioDesign.radii.md` 圆角、`38.dp` 最小行高、`16.dp` 前置图标、`onSurface` 轻透叠底 + `hairline` 描边，运行态配 Shimmer 扫光）；思考与工具执行过程（`TurnExecutionSummaryCard`）保持透明行 + 展开左侧竖轨。
- Codex 同一轮过程说明与分段输出保留原顺序，执行中不显示回复底栏；整轮结束后只在最终回复显示一次操作与整轮耗时，自动网页预览沿用菜单操作并在下方显示可用耗时。
- 单条回复底栏（`AssistantMessageFooter`）为单行紧凑布局，使用 `onSurface` 与 `DsRoundedIcons.messageSize`（`20.dp`）公共图标（复制、朗读、二次确认重新生成），右下角通过 `ReplyFooterDurationLink`（波形图标 + 实际耗时 + 箭头；无耗时回退波形图标）打开 `ReplyActionsAndDetailsSheet`（全文选择、产物、原始载荷及单轮 Token/耗时明细）。
- Dot 用户气泡用 `primaryContainer` / `onPrimaryContainer`，模型气泡用中性表面；群聊连续发言仅首条上方显示头像和身份；引用用公共 Reply 图标与单行摘要放对应气泡下方；聊天信息依次展示成员、共享内容、发言规则与管理操作。Dot 单聊与群聊在原生回合完成后显示正文并沿用输入中动效，页面内主要文字及行高增大约 4%（消息行高 `24sp`，设置行最小高 `+2dp`）。
- 两种工作区布局均在输入框上方右侧使用 `ChatComposerExecutionPlanSlot`（点击向上展开实底浮层，正文共用 `UnifiedExecutionStatusBody`）；工作区按钮按偏好留在底栏左侧（`ChatComposerWorkspaceControl`）或右上角，不在中间另放状态胶囊。
- **滚动折叠液态玻璃胶囊（`ChatInputCollapsedCapsule`）**：仅在无草稿、无附件、无排队消息、无菜单/听写及无阻塞性审批/离线态时允许随滚动收起，并同步收起上方工作区行、运行状态入口与 `PlanModeStatusBar`。胶囊复用 `dsFloatingSurfaceChrome`，运行时显示共用阶段图标与带 `agentLabelShimmer` 扫光的文案（缺阶段显示「正在运行…」），最多展示 2 项精简元信息；等待审批/输入/限流/重试/重连时显示警告文案并暂停扫光；空闲显示「回复」。
- **发送前后一致（硬性）**：同一账号、Provider、运行环境和工作区的模型、模式、权限、推理及原生控制项，发消息前后使用同一面板、同一组选项与操作。休眠、唤醒与会话创建不改布局、不清空已选的下一轮设置，发送前选择必须在首轮生效。Rust 缓存仅提供能力目录，草稿仅记录下一轮选择，两者不证明登录或已应用；仅原生回执确认变更或不可用时单独更新并提示。进入聊天即预取同所有者已验证目录；关闭卡片仅读缓存、不唤醒 CLI；额度由原生事件、到期按需读取与显式刷新驱动，不定时请求。
- 快捷卡片顶部为额度与余额，中间依次为模式、推理、权限、独立智能体预设，底部为模型切换；仅显示有原生能力的槽位，选项多时横滑。DSH 与 ACP 独立预设不占模式或权限行；Claude 计划期间调整的执行权限在退出计划时应用。重开或局部刷新时已知槽位保持原位；额度过期保留标签与空轨道、数值显示「—」。
- 模型选择页末尾显示速度等次要快捷项（搜索时收起），底栏提供设置按钮（ACP 优先打开已连接会话设置，否则打开智能体管理）。Codex「持续执行」仅原生目录提供时出现，开启时收起普通推理档，退出时由用户明确重选。
- 加号菜单在当前回合同时支持排队与引导时显示两者；「后台继续」仅提供给已核实原回合。主聊天输入框展开时，磨砂与液态档统一走 `dsReadableFloatingBackground`（高可读无透镜畸变磨砂背板，见 [表面与材质](material.md#材质准入第一原则贴底内嵌禁玻璃悬浮叠层才用玻璃)），附件按钮与模型胶囊用半透明主题底色叠在同一背板上，无背景源回退实色。
- 输入框随内容增长，仅底部上下文进度线开启时预留高度；引用进草稿不自动发送；排队消息只用一张内容优先的 `QueuedMessagesCard`（保留原生提前发送、撤回、删除与异常确认动作），不另叠「排队中」状态条或胶囊；单条不显示常规排队提示；历史菜单锚定对应条目并在退出动画后执行操作。

### 输入框上方子任务与计划运行态（强制规范）

- **单一入口**：有实际计划或子任务时在输入框上方右侧显示一个短胶囊；普通工具步骤不当作任务清单，Codex 原生目标留在原入口。
- **语义色与共享状态指示**：禁用 `primary` / `onSurface` 实心黑点或任何呼吸点动画；运行中、等待审批/输入、完成、失败与中性态统一取 `chatContentColors()`，复用共享状态图标、`DsActivityIndicator`、`Modifier.agentLabelShimmer` / `Modifier.agentIconShimmer` 及尾部实时行专属四角星 `AgentWorkingSpark`。
- **实底与汇总**：计划与子任务短胶囊及展开面板均用不透明主题抬升底色；触发胶囊仅显示汇总，不复读展开列表。

## 聊天手势导航

- 顶栏圆钮用 `DsCircleIconButton`。侧栏底部左侧模型筛选胶囊独立悬浮并沿用材质源，右侧「新建」主操作采用纯主题实色悬浮胶囊（`primary` / `onPrimary` + 悬浮阴影，不走玻璃）；手势条背后延续列表渐隐，不加整块底板。聊天仅提供跳转底部，不加返回顶部。
- 历史、模型与聊天输入区「+」（含 Team/Dot）共用长按滑选约定：长按松手可继续点选，越过阈值进入滑选、松手命中才提交、移出取消；已展开长列表优先纵向滚动；模型快捷卡共享整壳弹性但不接管内部滑块/文本/滚动。
- 消息定位按用户提问索引，拖动固定目标，松手跳转并停止跟随最新消息；保留右滑引用、原生文字选择、横向代码/表格滚动与系统返回。

## 历史会话管理

- 保留顶部搜索原位展开动效、Agent 滑动选择器与独立底部按钮。归档置对话标题；全部展开/收起置工作区分区标题，单个工作区整行展开/收起。「按项目」的工作区标题与展开会话直接铺在列表背景上，会话沿用无卡片行样式，同名工作区以路径区分。
- **会话自动标题**：首次本地种子与原生自动标题统一按用户消息语言生成（中文约 8–12 字、英文 2–4 词/约 24 字符，保留必要技术名），单行省略；完整保留已有原生标题与手动命名，不批量重写旧历史，不额外调用模型或翻译。
- Agent 筛选与归档独立范围，使用稳定工作区标识与会话 ID。历史抽屉常驻父级仅从已加载摘要在后台整理投影，导航与手势先行，不提前读正文、不轮询、不跨所有者复用。

## Agent 执行展示

- 复用 `AgentExecutionGroup`、`AgentToolCallCard`、`AgentThinkingDisclosure`、`ThinkingAccordion`。常规记录默认收起且不套叠卡；审批、计划、产物、失败可独立成卡。
- **轮次顶部锚定与扁平执行记录**：标准与简洁模式下，同一助手轮次的执行步骤由 `TurnExecutionSummaryCard` 扁平聚合并**锚定在轮次顶部**（紧随非补充用户消息边界），正文、审批、提问、媒体与错误保持原序紧随其后。`TurnExecutionSummaryCard` 使用无边框低对比度全宽嵌入条，点击原位展开记录列表，再点单项查看输入、输出或文件变更；历史摘要保留调用次数、分类与未通过数，不加玻璃高光；补充指令不另起一轮，单项失败不等于整轮失败。
- **单一运行状态与最近调用**：同轮执行摘要承载当前阶段、重试倒计时与 S01 扫光；已有实时摘要、流式思考行或正在输出的正文时不重复显示尾部运行行，缺失时由 `AgentWorkingSpinner` 兜底。标准模式默认显示最近 3 条工具或子智能体记录（进行中动作、思考与通知不计入调用次数），相邻图标用细线连接，满 3 条顶部渐隐并按稳定标识上移（M16）+ 滚动变化文字（M04）；最终正文开始输出或回合结束后收起默认预览；用户显式展开的同轮执行列表保持原锚点与展开状态，不随中途正文、后续工具或历史重读切换。简洁模式仅留摘要，详细模式不聚合。
- **纯思考过程与动作语义图标**：标准模式下纯思考沿用同一个原位折叠胶囊 `AgentThinkingDisclosure`（实色、细描边、标准圆角、无玻璃高光，实时入场仅播一次，默认收起）。`AgentThinkingDisclosure` 固定用 `16.dp` `DsRoundedIcons.Reasoning`（流式态取 `chatContentColors().activity`，完成后回落 `onSurfaceVariant`，不得回退为 `Terminal`）；`AgentToolCallCard` 16dp 动作语义图标映射见 [图标规范](icons.md#语义与特殊几何)，运行中取行为语义色、成功转 `success` 语义色，仅失败/终止/取消/等待切状态图标。
- **上下文压缩与文件改动 Diff**：上下文压缩默认显示简短结果与前后 Token，原生摘要点开查看（保留 DSH 推荐操作）。非详细模式下同轮 `FileDiff` 合并为轮次底部默认收起的 `TurnFileDiffSummaryBar`（复用 `ChatInlineStatusCard` `AgclioDesign.radii.md` 圆角与 `hairline` 描边，展示文件数及 `+added / -removed`，缺失时从 `diffPreview` 兜底解析），展开为扁平列表 `CompactFileDiffList`（默认前 6 项），点击进 `FileDiffPreviewSheet`；详细模式与独立块用 `FileDiffCard`。
- **首发交接与无骨架规则**：首发需创建原生会话时，Codex、DSH 按确认新会话 ID 与客户端消息 ID 交接气泡，保留消息键、滚动状态与入场动效。Codex 聊天不展示会话骨架，同会话刷新保留已展示记录直至新快照成功，仅新空草稿显示欢迎页；Codex 子 Agent 按已确认原生子会话计数。连接状态复用 `DsConnectionNotice`。

### 正式聊天接入与可选编辑器

- 简洁模式隐藏明确中间叙述，标准保留可展开过程，详细不聚合；未知文本不猜成过程，开关对实时与历史一致。阅读样式仅影响正文；复制与全文选择取最终及非过程正文，不改写原始转录；问答回执默认收起；路径、Diff 与产物走当前会话文件路由与权限。

## Agent 专用交互与内容

- **审批与问答**：复用 `AgentRequestFrame` 与公共问答组件，固定输入区上方、长内容内部滚动；仅呈现协议支持选项，长期授权独立明确范围，防重复提交且切页不丢未答请求。
- **正文**：复用 `MarkdownContent`、`CodeBlock`、`AssistantMessageFooter`、`SelectTextSheet`，保留公式、表格、Mermaid 与 HTML 预览。
- **Mermaid 与 A2UI 图表**：统一复用静态内容卡 `DsCard`（`AgclioDesign.radii.cardGroup` 连续超椭圆、`dsGroupedCardColor()`、贴底禁玻璃）与 6 色高对比度语义色盘（`sharedVisualPalette`）。Mermaid 同心收敛分组 `16dp` / 节点 `14dp` 圆角，手机内联态将横向流程图（`LR/RL`）自动转竖排（`TD`），不可转竖排保底最小字号并支持单指横滑；短图（`≤400dp`）走 `DsHairlineDivider` 实底紧凑底栏无假渐隐，超长图（`>400dp`）才叠 5 段渐隐与「打开全屏」主胶囊（解析失败显示原文）；A2UI 多系列图例支持点击聚焦。
- **统计与额度**：复用 `DsMetricTile`、`DsMetricBar`、`MetricSourceBadge`，标明来源、单位、窗口、剩余或消耗及实测/估算口径，无数据不画进度；上下文摘要用 `ActiveContextSummaryCard`、`LiveSummarizingCard`、`ContextSummaryCheckpointBanner`。

#### 附件、媒体与产物交付

- **HTML 预览**：内嵌与全屏共用同一原生网页画布与圆角裁切，切全屏保留文档与交互状态；渲染进程退出重建一次，仍失败经顶栏重载；全屏菜单「截图加入对话」截取当前视口进入草稿。
- **交付块路由与归属**：`StructuredBlock.ArtifactDelivery` 中图片/视频/音频路由至 `MarkdownImageView` / `MarkdownVideoView` / `MarkdownAudioView`；普通交付文件用 `ArtifactDeliveryCard`（内容卡圆角、`dsSurfaceInnerRim` 触感内边、扩展名着色徽章），相邻多文件合入 `ArtifactDeliveryGroupFrame`，配三态 `MediaDownloadCircleButton` 及顶部「全部下载 / 已全部保存」。正文路径、代码、命令、普通链接和工作区改动不等于交付：仅助手原生文件资源回执才投影为独立文件卡；本机 DSH 仅接收原生 `deliverables/presented` 并按项目映射确认，不搜同名项、不读远端同路径本地副本；AGY 远端文件无已验证字节读取能力时标为暂无法读取，不回退本机同名文件、原 URI 或通用 Hub ReadFile。
- **上传附件**：用公共文件条目与上传进度，保留文件名、类型、大小、缩略图与取消/重试；PDF 与单 APK 走原生预览，安装由用户经系统完成。

#### 文本链接与搜索高亮

应用自有链接用正文色、下划线与原生点击反馈；搜索用中性背景、当前项暖色高亮，计数与导航以真实索引为准，不替换编辑器与终端原生查找。

#### 聊天内容语义色

配色由 [`ChatContentColors`](../../core-designsystem/src/main/kotlin/com/agclio/theme/ChatContentColors.kt) 统一维护，通知共享 [`AppleChatPalette`](../../core-ui-resources/src/main/kotlin/com/agclio/core/resources/AppleChatPalette.kt)，运行态到 `DsStatusTone` 投影由 `RuntimeStatusPresentation.kt` 提供。切换配色同步更新实时与历史正文；聊天正文状态图标与提示沿用同一语义色，不覆盖代码、Diff 与 ANSI 专用配色；动作色与结果色分离，计划进度仅代表真实完成。

#### 消息发送反馈

新会话首条用户消息直接按正常气泡及日期分隔线显示，完整列表就绪后沿用同一消息键；历史还原先等完整列表不改已保存滚动位置。

**普通用户消息气泡不展示发送技术状态（硬性）**：不附加「发送中 / 等待 / 已提交 / 未确认 / 未发出」等标签或技术重试行；编辑器保存提交后直接展示，原生消息按同会话准确消息 ID 原位接替；离线 Outbox、原生回执与真实队列保持原有语义，不新增自动重发；补充指令保留真实失败、接收未确认与已接收状态；原生队列已按同会话精确标识呈现该条内容时，不再渲染本地重复补充气泡，不以入队冒充已送达。

#### 代码与工具输出

复用 `CodeSyntax` 与 `CodeBlock`，保留原始命令、长行横滑、复制与全屏；只读记录不提供重新执行或网页预览；普通输出不猜语言，仅明确语言采用语法高亮。

## 运行故障通知

- 前台原会话通过公共顶部通知提示实时故障，可点「查看详情」复制脱敏诊断；消失后输入区上方仍可回看本会话最近一条（仅内存保存，最多 32 个会话）。
- 优先使用提供方明确事件：DSH 区分未发送、收件未确认、执行失败与会话保存失败（仅硬链接命中 EXDEV 提示可能未保存），不自动重发；同轮重复事件仅提示一次；仅有状态的提供方须观察到同会话运行中转失败才提示，快照、旧记录、单工具报错与取消不触发。诊断只含提供方、时间、阶段、固定事件名、错误码与序号，不复制载荷、路径、令牌与正文。

## 实时任务通知

系统平台限制、比例、图标和生命周期见 [实时任务通知布局](../agent-live-update-layout.md)。
