# Agclio UI V1 · 专用交互、内容和应用容器

第四、第五批视觉与交互方案已确认。沿用前面三批主题、设置行、列表、浮层、执行记录及动效标准。当前交付公共控件、组合契约和交互预览；各现有业务渲染器的接入属于全量迁移。

## 4. Agent 专用交互与内容

| 场景 | 实现归属与迁移入口 |
| --- | --- |
| 审批、提问 | AgentRequestFrame + DsActionPair / DsButton；接入 AgentApprovalPanel、AgentQuestionPanel、ChoiceQuestionnaireCard |
| 任务计划、子 Agent、Diff、产物 | StructuredBlockViews 中现有 PlanProgressCard、SubagentActivityCard、FileDiffCard、ArtifactDeliveryCard；组合 DsGroupedCard、DsDisclosureHeader、DsExpandableContent、DsProgress、DsCompactRow |
| 正文与回复操作 | 现有 MarkdownContent、CodeBlock、MessageBubble、AssistantMessageFooter、SelectTextSheet |
| 数字与额度 | DsMetricTile、DsMetricBar、DsProgress；数据继续来自 TokenUsageDetailsSheet、ContextUsageStrip、QuotaGroupUi 及 Provider |

审批与提问固定在现有聊天输入区域上方，保留对话上下文与历史记录。标题、请求方、命令/目标、风险、序号、详情、横向拒绝/允许按钮与独立长期授权入口使用统一容器。按钮只对应原协议实际提供的选项；长期授权明确范围，不将单次许可转成持续许可，不预选高权限，不新增自动放行。提问支持原有单选、多选、自定义答案、翻页、跳过与校验；按实际协议提供操作。提交期间阻止重复响应，等待态可恢复，未回答请求不因 UI 切换丢失。保留原有事件顺序、权限边界、回调、失败原因与拒绝理由。

任务计划用真实计划状态和已知进度；子任务使用真实 ID、状态、详情入口；变更保留实际文件路径、增删行数和 Diff；产物保持打开、分享、下载与失败回退。相邻同类块可按实际事件关系聚合，跨正文、审批、不同执行轮次不重排。保留当前执行摘要、压缩、模型切换和原始事件回退能力。

正文直接显示在阅读画布上。使用现有正文、标题、代码等字体令牌，统一标题级差、段落间距、引用线、表格表头、细分隔线、代码标题栏、复制、展开和全屏入口；代码容器目标为主题内的柔和填充，语法高亮保留对比度。保留用户聊天字号、数学公式、Mermaid、Markdown、HTML 预览的解析及渲染能力，代码执行入口继续服从既有权限逻辑。不得因统一外观重写 Markdown/公式引擎。正文样式迁移时集中到现有渲染模块，不另建同类解析器。

统计采用两列自适应数字块、等宽数字特性及轻量进度条；普通状态黑白，风险由真实状态决定。数据来源、单位、时间窗口、实际/估算/最近已知/未知须保留。未知值不绘制假进度、不显示虚构百分比；短摘要保留已有紧凑上下文圆环，详情采用指标块。显示额度是剩余还是消耗必须明确。现有 Provider 计算及格式化逻辑保持。

## 5. 应用级容器

| 场景 | 实现归属与迁移入口 |
| --- | --- |
| 主、次、描边、文字、危险、禁用、执行中按钮 | DsButton / DsButtonKind；DsPrimaryPillButton 委托统一实现 |
| 双操作 | DsActionPair；确认 Dialog 复用同一布局 |
| 全屏内容、安装、连接、诊断 | DsPageFrame + DsTopBar / DsEmptyState / DsButton |
| 侧栏、悬浮切换器、回弹 | ChatDrawers、FloatingSwitcherWidget、BouncyOverscroll、AppFocusCoordinator、AppMotion |
| 原生终端、IDE | core-terminal-view、feature-ide，保留原有渲染、输入与会话 |

按钮使用胶囊形、高对比主操作、柔和次级表面、描边、文字与语义危险色。执行中保持尺寸，调用方提供状态文字，抑制重复点击，减少动效时不旋转。双操作默认横向等宽，长文字/大字号时纵向排列。

全屏容器固定顶栏与可选底栏，中间内容由原渲染器接管。代码/文档继承主题，媒体使用其沉浸式深色主题；标题、返回、分享、下载、更多操作采用统一语义图标。仅有真实能力时显示相应动作。缩放、旋转、拖动、播放进度、文本选择、编辑器光标仍由各原有实现处理。应用边缘与键盘 inset 由唯一宿主负责；嵌套页面不重复增加内边距，现有手势与焦点协调器继续使用。DsPageFrame 为外围布局，不建立新的导航堆栈或媒体播放器。

侧栏沿用现有手势所有权，按真实拖动进度更新侧栏位置、正文位移和遮罩，提交/取消同步，方向和阈值经实机校准；保留工作区切换器及回弹实现，收口参数与减少动效，不另造手势引擎。终端保持原生 CLI 字体、ANSI 色、PTY、输入法和快捷键语义，独立配色可配置；标签、快捷键栏、菜单和外围顶栏迁移公共规范。IDE 保留语法高亮、编辑与 Diff 引擎。快捷键布局依实际键位与横竖屏确定。

特殊状态页面统一标题、说明、主/次操作、真实进度、可展开日志。覆盖首次安装、权限申请、登录、连接失败、环境配置、更新、备份恢复、崩溃恢复；保留原有权限、安装、升级、诊断流程。长任务离开页面后按既有运行生命周期处理，不能因 UI 关闭取消或重复执行。系统权限弹窗、系统分享、文件选择与外部浏览器继续使用平台原生能力。

## 实现与验收边界

ApplicationControlsPreview / AgentRequestPreview 使用模拟数据及本地状态。AgentRequestFrame 不管理权限协议；DsPageFrame 不管理导航或实际媒体手势。已有结构化渲染、Markdown、终端及侧栏尚未迁移，此阶段不宣称功能已统一或通过构建。统一迁移时以真实调用链逐一接入，删除已替代的本地 UI 实现而非添加兼容副本。确认横向按钮、字体放大、RTL、安全区域/IME、选择和复制、授权状态恢复、媒体旋转、原生终端输入、失败重试、后台切换与减少动效。
