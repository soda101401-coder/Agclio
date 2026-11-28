# 反馈、加载、折叠与 Agent 执行 V1

沿用前两批的主题、表面、字体和语义色。通用基础组件归 core-designsystem；Agent 复合展示归 core-ui-components；执行状态仍由既有业务状态和事件提供。

| 场景 | 公共入口 |
| --- | --- |
| 成功、失败、信息通知 | 现有 AppToastHelper + DsToastNotice |
| 持续错误、警告和可恢复状态 | DsHintBanner（tone、actionLabel、onAction） |
| 已知进度 | DsProgress |
| 未知进度 | DsLoadingRow |
| 内容首次加载 | dsSkeletonBrush + DsSkeletonLine，共享一把 brush |
| 下拉刷新 | DsPullToRefresh（原生 Material3） |
| 折叠区域 | DsDisclosureHeader + DsExpandableContent |
| Agent 思考摘要 | AgentThinkingDisclosure |
| 连续工具记录 | AgentExecutionGroup + AgentExecutionStepRow / 原有详细工具卡 |
| Agent 当前状态与耗时 | 保留 TurnStatusPill(AgentRunSnapshot)，原有呼吸弧线及完成勾选变形 |

## 交互与动效

短时反馈不遮挡核心内容，持续错误在相关区域展示并允许恢复；成功、警告、危险只使用语义色。已有 toast 事件、生命周期和展示宿主继续复用；迁移时统一替换宿主视觉，不建立第二个事件总线。已知进度才显示百分比；未知时显示状态文字与轻量活动指示。骨架与最终内容轮廓一致，退出加载时停止动画；减少动效使用静态骨架。下拉刷新由已有请求状态驱动，保留原生跟手阻尼及滚动优先级。

折叠使用 AppMotion 的 expand/collapse 和 FAST 箭头旋转，保持内容顺序、滚动位置和用户手动展开选择。业务保存展开状态；文件树、日志和执行记录使用同一动效，但保留各自内容布局。列表排序和侧栏继续采用原生手势进度及已有位置动画；不得在页面内新增另一套全局手势引擎。主工作区预测返回、侧栏和弹窗遮罩的真实手势进度与视觉效果在统一迁移时验证。

## Agent 执行展示（已确认）

聊天正文承载实际输出；思考、工具调用、子 Agent 是按原事件顺序排列的可折叠执行记录；输入框上方的紧凑状态胶囊展示当前阶段、真实耗时及已有统计，点击沿用现有详情入口。连续工具调用可聚合为一个卡片，展开后显示操作名称、状态和结果摘要，点击进入现有详细工具记录。审批、提问、错误、正文与工具输出的时间顺序不能因聚合而改变；权限操作仍显式可达。思考折叠与聊天正文末尾的运行状态统一使用公共 `DsGroupedCard` 容器，与连续工具记录对齐；折叠头复用 `AgentExecutionGroup`，默认收起，展开内容留在同一卡片内。运行卡保留既有文字及星形动效，输入框上方的实时统计胶囊仍作为独立快捷入口。保留用户手动展开覆盖自动展开的行为；思考正文复用内联 Markdown 格式，应用生成的思考、耗时、工具及设置标签使用普通文本或公共矢量图标，不内嵌 Emoji；模型正文、工具原始输入输出及用户内容保持原样。会话链接使用纯文字链接，应用不得自行添加 Emoji；旧错误消息的 Emoji 解析仅为历史兼容，新错误使用结构化错误块。单个工具记录的标题、预览与展开详情共用 `DsGroupedCard`，详情由 `DsExpandableContent` 控制，保留停止、复制、引用及真实输出。连接恢复统一复用 `DsConnectionNotice`：A 型圆润断链矢量 `DsRoundedIcons.Disconnected`，无具体原因显示胶囊，有原因或安装辅助操作时自动扩展为圆角卡片；图标、状态文字、主操作始终横向居中对齐，普通断开使用中性色。重连沿用实际回调，缺少服务时保留安装方式，连接中使用公共加载行。

执行状态使用现有 AgentRunSnapshot/AgentRunPhase：等待、思考、工具、生成、后台、审批/提问、完成、失败、中断。运行胶囊保留现有呼吸弧线、完成勾选变形和状态色，不替换为通用 spinner，不伪造阶段或进度。保留输入框流光主题及已有原生 CLI 展示；后台不可见的动画应停止绘制。普通成功反馈、执行失败以及需用户操作的状态有明确区分。

FeedbackControlsPreview 与 AgentExecutionPreview 提供浅色、深色和交互样例；示例数据仅用于预览。AgentExecutionPreview 使用已有 TurnStatusPill 的演示 phase 重载，不是生产状态链路。真机验收：折叠快速反复、滚动位置、连续工具与审批分隔、流式更新、完成和失败、后台切换、停止/重试、TalkBack、大字体、减少动效、刷新与列表手势冲突。当前提交只确定公共组件与预览，不改业务调用方，不代表已完成全量迁移或实机验收。

## 正式聊天接入与可选编辑器

结构化事件及历史 Markdown 思考统一进入 ThinkingAccordion → AgentThinkingDisclosure，默认折叠，用户可展开并选择文本。已完成工具组保持原 LazyColumn 顺序及展开后的普通工具卡，组头复用 AgentExecutionGroup；不在预览层虚构执行进度。工具卡默认保留，按需展开显示协议实际报告的输入、输出及明确文件路径；缺失参数不从命令摘要或输出推测。Codex、Claude、OpenCode 转录补充原生参数/路径（其余 Provider 尚需核验）。Codex 已报告的 FileDiff 可从原卡片打开 IDE 的事件快照 Diff 标签，区别于 Git 工作树/提交 Diff；不提供虚假的 HEAD 历史版本，不自动修改文件。点击打开文件复用已有文件处理及编辑链路。跨环境文件访问仍受既有桥接与权限约束，构建及真机待验证。


产物卡片打开实际 URI；Markdown 文件引用及工具文件路径统一交给当前会话的文件路由。文件类型识别决定预览、编辑、系统打开或分享。PDF 与单 APK 支持原生预览，安装需用户主动选择系统安装入口；远端文件使用新下载副本，避免同大小旧版本缓存。Office、音频及其他未内置渲染格式使用系统应用。普通卡片始终保留。
