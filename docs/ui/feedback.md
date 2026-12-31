# 反馈、加载与状态

[UI 标准索引](../ui-design-system-v1.md) · 动画与减少动效见 [交互与动效](motion.md)。

## 反馈、加载、折叠与状态

| 用途 | 公共入口 |
| --- | --- |
| 瞬态顶部通知 | `DsToastCollector`（`SnackbarHostState.collectAppToasts`）+ `DsWindowNotificationOverlay` / `DsNotificationSnackbarRenderer` + `DsNotificationCard`（`DsNoticeVisuals` / `showAppToast`） |
| 需保留上下文、值得注意的事件提示 | `DsBottomNoticeCard`（短底部提示卡） |
| 可恢复持续错误 / 断连 / 刷新提示 | `DsHintBanner`（`DsStatusTone`）/ `DsConnectionNotice` / `DsRefreshStatusBanner` |
| 确定进度 / 传输进度 | `DsProgress`、`DsProgressRing`、`DsTransferProgress`、`DsMetricBar` |
| 未知加载 / 块扫描 / 输入态 / 骨架屏 | `DsActivityIndicator`、`DsLoadingRow`、`DsBlockScanIndicator`、`DsLoadingState`、`DsTypingDotsIndicator` / `dsSkeletonBrush` + `Modifier.dsSkeletonFill` + `DsSkeletonLine` |
| 空状态、稳态标签与折叠 | `DsEmptyState`（`PAGE` / `SEARCH` / `INLINE`）、`DsStatusPill`、`DsDisclosureHeader` + `DsExpandableContent` |

### 交互与展示边界

- **Agent 可完成的创建任务不另做手工配置入口**：设置页负责引导、权限、已保存状态及管理；定时任务的新增直接进入 DOT 对话，描述执行内容及时间。模型通过现有结构化提案，用户确认后仅由 Android 宿主的本地账本/调度器保存并返回真实回执；Android Alarm/Worker 唤醒，再交给 Rust 执行，Rust 不自建定时器。未成功保存不得显示已创建。已有任务的编辑、停止、延期和执行历史继续在管理页可用。

- **卡片外 Footer 与 `DsHintBanner` 严格分界**：
  - 静态说明、生效范围、默认策略及无操作按钮的中性提示，统一放在分组卡片下方画布上（设置页用 `SettingsSection(footer = ...)` / `SettingsSectionFooter`，其他模块用 `DsSectionFooter`）；复杂列表说明与校验用原地无框文字。
  - 操作前必读风险或前提，在操作前使用无底色、无箭头的 `DsInlineHint`（完整换行，图标表达风险等级）。
  - 禁止用无操作按钮的中性 `DsHintBanner`（`DsStatusTone.NEUTRAL` 且无 `actionLabel`）承载静态解释，禁止把长段说明塞进卡片内或 `DsSectionHeader(subtitle = ...)`。
  - `DsHintBanner` 仅用于动态反馈或强提醒（`DANGER` / `WARNING` / `SUCCESS`，或带 `actionLabel`/`onAction` 动作的引导横幅）；服务断连（含可折叠长原因）用 `DsConnectionNotice`；聊天运行失败与离线 Outbox 恢复统一提供一键恢复动作。
- **顶部通知位置**：所有窗口共用 `DsWindowNotificationOverlay` 的 `64dp` 公共顶部偏移与原阴影补偿。Activity、半屏与全屏确认弹窗从状态栏/屏幕挖孔安全顶部计入一次；已由平台适配系统栏的窗口不重复计入 inset，禁止业务页面独立设置通知位置。
- **顶部通知去重与优先级防抢占（`DsToastCollector` / `collectAppToasts`）**：短时结果及浮层反馈走 `DsNotificationCard`（支持展开短详情并暂停自动消失，上滑关闭；完整日志走三级阅读）。相同 `dedupeKey + message + detail` 自动去重；正在展示 `ERROR` 或带可交互恢复按钮（`actionLabel != null && onAction != null`）的高优先级通知时，低优先级 `INFO` / `SUCCESS` **禁止抢占**当前通知。
- **语义色与仓库安装任务**：`DsStatusTone`（`NEUTRAL` / `SUCCESS` / `WARNING` / `DANGER`）只给状态图标或圆点，不加彩色描边；窄屏及大字体操作可纵排。组件与工具仓库安装中仅展示传输进度与阶段，成功后显示版本、大小及必要环境导入提示，原始下载日志不铺在列表中，失败保留诊断信息；同一环境重读保留最近真实结果，切换环境不沿用旧状态。安装任务正式受理后立即投射真实状态，后台 daemon 探测不得覆盖仍在执行的安装进度，失败显示安装原始结果。

### 通知三级阅读

| 层级 | 容器 | 承载内容与动作上限 | 升级与关闭规则 |
| --- | --- | --- | --- |
| **1 · 顶部短横幅**（默认） | `DsNotificationCard` | 事件对象/状态、关键一句原因，必要时单一真实「查看详情」 | 普通成功、低价值状态与后台日志仅走横幅或行内，不自动升级弹卡 |
| **2 · 底部提示卡** | `DsBottomNoticeCard` | 值得注意且需保留当前上下文的短事件/故障；可选最多 3 行截断脱敏日志预览、真实详情入口及最多 3 个可选后续动作/「忽略/稍后」 | 无把手单自然高度停驻，非操作菜单/表单/强制确认；溢出原地升级正常半屏；按事件身份单入口快照，不逐条顶动高度 |
| **3 · 完整详情与日志** | 原任务详情半屏/全屏（`DsLogPanel` / `DsTextLogPanel`） | 真实原文、跟尾/暂停与复制（报告不冒充完整原始日志） | 同卡翻页或短底卡退场后打开原详情，不叠两张卡、不重复触发动作 |

- 发送明确未接单并恢复原草稿时，只发一条通知；本地化失败原因提示与实际脱敏错误详情同卡保留，不用第二条通用恢复通知覆盖实际拒绝原因。

### 圆形加载与未知时长任务

未知进度统一用 `DsActivityIndicator`、`DsLoadingRow`、`DsBlockScanIndicator` 或 `DsLoadingState`（不画左右往复滑动条，避免与百分比进度条产生两套进度语言）；按按钮、行内、面板或页面选尺寸，不显示百分比。短任务通过 `ACTIVITY_DELAY` 避免闪现，结束或不可见停止，减少动效用静态指示。

### 横向进度与确定进度圆环

已知进度用 `DsProgress`、`DsProgressRing` 或 `DsTransferProgress`（指标行配进度用 `DsMetricBar`，`fraction` 为空时不画条）。不假造百分比，不用动画判断完成；额度、媒体、滑杆与输入区保留自身数据及交互。

组件下载拿到有效总量后从 0% 显示行内进度条：多文件按文件数等权，标明当前序号和总数，当前文件按已下载字节推进（长度未知只计已完成文件）；校验、解压与环境导入显示实际阶段，原生包管理器输出不作状态文案。

### 骨架屏

首次加载且布局可预测时才用；区域共享一次 `dsSkeletonBrush()` 画刷与时钟，仅在绘制期读取（`Modifier.dsSkeletonFill` / `DsSkeletonLine`），尺寸匹配真实内容。刷新优先保留已有内容；减少动效为静态占位。

- **前端先行（硬性）**：页面壳、导航、选择和本地意图立即显示；进入或选择工作区即异步读取实际 Git 等数据，不等子页、不为动效延迟读取。已核实的同作用域快照先展示，刷新仅更新真实差量，不清空列表、重置滚动或用加载页替换已展示内容；首次无数据才用局部未知状态。切换账号、连接、运行环境或工作区独立归属并淘汰过期返回，实际修改以原生回执为准。进入目标路由即并行预取该页必要轻量只读数据（路由与动画不等待 IO，过渡期间保持已显示数据稳定，结束后合并差量）；预取仅限用户选择的目标页，不预扫其他页或唤醒 CLI。
- **聊天信息有限预取**：历史消息按稳定 key 懒加载；富内容仅在可见区挂载重渲染，滚动中不启新 WebView，邻近前后各一项仅备轻量数据；离屏被动缓存有界，遭回收的未保存状态不宣称恢复。
- AGY 原生命令目录仅订阅原生会话归属、桥接世代、运行环境及首次权威回执的变化；消息 Token、额度和正文修订不再逐帧唤醒命令面板组合。
- 聊天主舞台在进入组合前仅提取已选会话的运行状态并去重；其他会话的运行目录更新只影响需要全局状态的历史抽屉及顶部角标。切换会话按原生归属隔离动效期间的状态缓存，保留首次提示晋升。

### 空状态

确认无数据才显示 `DsEmptyState`，按 `PAGE` / `SEARCH` / `INLINE` 选规格。加载、失败、无权限和断开不能冒充空态。

### 状态标签、数字角标与运行态文字流光

- **稳态状态与数字角标**：统一用中性胶囊 `DsStatusPill`（`numeric = true` 启用等宽数字 `tnum`），计数随真实值增长；连接/运行/异常等稳态标签由文字配语义图标或静态圆点（`lifecycleDot = true`）表达，不能只靠颜色。
- **活跃运行态文案与尾栏四角星**：聊天、Agent 执行、侧栏运行胶囊、计划与开发工具中的实时运行态文案统一使用水平文字流光（`agentLabelShimmer`，`AppMotion.Durations.AGENT_LABEL_SHIMMER_CYCLE` + `BlendMode.SrcIn`，减弱动效下静止）；时间线底部单一实时运行行（`AgentWorkingSpinner`）在左侧配四角星（`AgentWorkingSpark`，弹性 90° 轻转与微绽放），展开态当前 `RUNNING` / `isStreaming` 的执行矢量图标叠加同频斜向描边扫光（`agentIconShimmer`，本体不缩放不晃动）。Agent 专项见 [聊天](chat.md#聊天内容语义色)。
