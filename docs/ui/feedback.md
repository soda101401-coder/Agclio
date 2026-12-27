# 反馈、加载与状态

[UI 标准索引](../ui-design-system-v1.md) · 动画与减少动效见[交互与动效](motion.md)。

## 反馈、加载、折叠与状态

| 用途 | 公共入口 |
| --- | --- |
| 瞬态顶部通知 | `DsToastCollector`（`collectAppToasts`）+ `DsWindowNotificationOverlay` / `DsNotificationSnackbarRenderer` + `DsNotificationCard`（`DsNoticeVisuals` / `showAppToast`） |
| 需保留当前上下文、值得注意的事件提示 | `DsBottomNoticeCard`（短底部提示卡） |
| 可恢复持续错误 / 断连 | `DsHintBanner`（`DsStatusTone`）/ `DsConnectionNotice` |
| 确定进度 / 未知加载 / 首次骨架屏 | `DsProgress`、`DsProgressRing` / `DsActivityIndicator`、`DsLoadingRow`、`DsIndeterminateProgress` / `dsSkeletonBrush` + `Modifier.dsSkeletonFill` + `DsSkeletonLine` |
| 空状态、稳态标签与折叠 | `DsEmptyState`（`PAGE` / `SEARCH` / `INLINE`）、`DsStatusPill`、`DsDisclosureHeader` + `DsExpandableContent` |

### 交互与展示边界

- 「组件与工具」的仓库安装任务进行中只展示传输进度和处理阶段，成功后显示版本、大小及必要的环境导入提示。原始下载日志不铺在列表中，失败详情保留诊断信息。 同一环境重新读取清单时保留最近真实结果，直至新结果返回；切换环境不沿用其他环境的组件状态。条件行使用稳定的功能身份，避免列表重组触发无关项变化。
- 只说明某组操作的风险或前提时，在操作前使用无底色、无箭头的 `DsInlineHint`，完整换行，图标表达风险等级。危险授权仍由原确认框说明权限范围和关闭方式。
- 简单页在画布上用 `DsSectionFooter` 说明；复杂列表的说明和校验用原地无框文字。只有需要隔离并可恢复的持续错误、警告或带动作引导用 `DsHintBanner`，服务断连（含可折叠长原因）用 `DsConnectionNotice`，卡片内不再套横幅；聊天运行失败与离线 Outbox 恢复统一提供一键恢复动作，并将活动状态与执行轨迹计数全量本地化。
- **顶部通知位置**：所有窗口共用 `DsWindowNotificationOverlay` 的 64dp 公共顶部偏移与原阴影补偿。Activity、半屏与全屏确认弹窗从状态栏/屏幕挖孔安全顶部计入一次；已由平台适配系统栏的窗口不重复计入 inset。禁止业务页面独立设置通知位置。
- **顶部通知去重与优先级防抢占（`DsNotificationHost.collectAppToasts`）**：短时结果及浮层反馈走顶部通知（`DsNotificationCard` 支持展开短详情并暂停自动消失（完整日志走三级阅读），上滑关闭）。相同 `dedupeKey + message + detail` 自动去重不重复顶掉；正在展示 `ERROR` 或带可交互恢复按钮（`actionLabel != null && onAction != null`）的高优先级通知时，低优先级的 `INFO` / `SUCCESS` 通知**禁止抢占**当前通知。
- 语义色（`DsStatusTone`：`NEUTRAL` / `SUCCESS` / `WARNING` / `DANGER`）只给状态图标或圆点，不加彩色描边；窄屏及大字体操作可纵排。刷新依据真实请求，折叠保留用户选择与滚动位置。

### 通知三级阅读（已确认）

- **顶部短横幅**（默认）：事件对象/状态、关键一句原因，必要时单一真实「查看详情」；普通成功、低价值状态和后台日志只走横幅或行内，不自动升级弹卡。
- **底部提示卡**：仅对值得用户注意且需保留当前页面上下文的事件、结果、短故障；优先短标题与关键信息。可选最多 3 行真实日志预览（明确截断、脱敏；计数仅用可证来源）、真实详情入口及最多 3 个可选后续动作/必要的「忽略/稍后」。它不是操作菜单、输入表单或强制确认。无把手、单自然高度停驻，复用已有 SnapSheet 的浮动材质与物理动效；大字体或实际内容溢出原地升级同一普通半屏，不能截断决定要素。业务以事件身份保持单一入口、预览快照，不逐条日志顶动高度或重复弹出。
- **完整详情与日志**：进入同一任务已有详情半屏/全屏，使用 `DsLogPanel` / `DsTextLogPanel` 或原任务日志页面，保留日志身份、真实原文、跟尾/暂停与复制；报告不冒充完整原始日志。按同卡已有翻页，或在短底卡退场完成后打开原详情，不叠两张卡、不重复触发动作。

### 圆形加载与未知时长任务（已确认）

未知进度统一用 `DsActivityIndicator` 或 `DsLoadingRow` / `DsIndeterminateProgress`（`DsIndeterminateProgress` 内部委托给 `DsLoadingRow`，不画左右往复滑动条，避免与百分比进度条并存产生两套进度语言）；按按钮、行内、面板或页面选尺寸，不显示百分比。短任务通过 `ACTIVITY_DELAY` 避免闪现，结束或不可见停止，减少动效用静态指示。

### 横向进度与确定进度圆环（已确认）

已知进度用 `DsProgress` 或 `DsProgressRing`（指标行配进度用 `DsMetricBar`，`fraction` 为空时不画条）。不假造百分比，不用动画判断完成。额度、媒体、滑杆和输入区保留自身数据及交互，不替换为普通进度条。
组件下载拿到有效总量后从 0% 显示行内进度条。多文件按文件数等权，标明当前序号和总数，当前文件按已下载字节占比推进，长度未知时只计算已完成的文件。下载进度不代表安装成功，校验、解压和环境导入显示实际阶段。原生包管理器输出不作为状态文案。

### 骨架屏（已确认）

首次加载且布局可预测时才用；区域共享一次 `dsSkeletonBrush()` 画刷与时钟，仅在绘制期读取（`Modifier.dsSkeletonFill` / `DsSkeletonLine`），尺寸匹配真实内容。刷新优先保留已有内容；减少动效为静态占位。

**前端先行（硬性）**：页面壳、导航、选择和本地意图立即显示；进入或选择工作区即异步读取实际 Git 等数据，不等打开子页、不为动效延迟读取。已核实的同作用域快照先展示，刷新仅更新真实差量，不清空列表、重置滚动或用加载页替换已展示内容；第一次无数据才用局部未知状态。切换账号、连接、运行环境或工作区时独立归属，淘汰过期返回，不按缓存宣称操作成功或授予权限；实际修改以原生回执为准。进入目标路由即并行预取该页原本必要的轻量只读数据；路由和动画不等待 IO，过渡期间同一所有者的已显示数据保持稳定，仅在结束后合并最新只读投影。动态运行、必要权限及真实错误继续按实际状态。预取仅限用户选择的目标页，不扫描其他页或唤醒 CLI。

**聊天信息的有限预取**：历史消息继续按真实稳定 key 懒加载，不截断、不改发送和滚动定位；富内容只在实际可见区域挂载重渲染，滚动中不启动新的 WebView，邻近前后各一项仅准备必要轻量数据。已见内容优先维持真实尺寸，用户实际交互的页面优先保留原实例；离屏被动缓存有界，遭回收的未保存状态不得宣称恢复。

### 空状态（已确认）

确认无数据才显示 `DsEmptyState`，按 `PAGE` / `SEARCH` / `INLINE` 选规格。加载、失败、无权限和断开不能冒充空态。

### 状态标签、数字角标与运行态文字流光（已确认）

- **稳态状态与数字角标**：统一用中性胶囊 `DsStatusPill`（`numeric = true` 启用等宽数字 `tnum`），计数随真实值增长；连接/运行/异常等稳态标签由文字配语义图标或静态圆点（`lifecycleDot = true`）表达，不能只靠颜色。
- **活跃运行态文案与尾栏四角星**：聊天、Agent 执行、侧栏运行胶囊、计划与开发工具中的实时运行态文案统一使用共享水平文字流光（`agentLabelShimmer`，`AppMotion.Durations.AGENT_LABEL_SHIMMER_CYCLE` + `BlendMode.SrcIn`，减弱动效下静止）；时间线底部单一实时运行行（`AgentWorkingSpinner`）在左侧配 Gemini 风格四角星（`AgentWorkingSpark`，`AppMotion.Durations.AGENT_SPARK_CYCLE` 弹性 90° 轻转与微绽放），展开态当前 `RUNNING` / `isStreaming` 的执行矢量图标叠加同频斜向描边扫光（`agentIconShimmer`，本体不缩放不晃动）。行为与结果不混淆，Agent 专项见[聊天](chat.md#聊天内容语义色已确认)。
