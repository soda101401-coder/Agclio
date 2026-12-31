# 应用容器、终端与专用场景

[UI 标准索引](../ui-design-system-v1.md) · 公共按钮、表单和弹窗见 [公共控件](components.md)，提示和进度见 [反馈](feedback.md)。

## 应用级容器

应用级弹窗选择公共壳（`DsFullScreenDialog` / `DsModalDialog`），业务只提供内容、关闭条件与真实回调。终端、IDE、媒体和专业渲染保留各自的 PTY、编辑、缩放、选择、输入及语法；统一外围，不重写核心链路。

- **`DsPageFrame` 与顶栏收口**：默认使用 `DsPageFrame(overlayHeader = true)` + `DsTopBar`（设置页用 `SettingsSubPage` / `DsSettingsSubPage` / `SettingsTopBar`），自动挂载 `DsMaterialHost`、`dsTopEdgeMaterial` 顶部渐进模糊（`solidFraction = 0f`、`backdrop = true`）与底部柔和遮罩，并通过 `LocalPageHeaderHeight.current` 预留顶部内边距让内容自然穿透顶栏。禁止新增原生 M3 `TopAppBar` / `CenterAlignedTopAppBar` / `SmallTopAppBar` / `MediumTopAppBar` / `LargeTopAppBar`，禁止手搓 `Row + DsIconButton + DsHairlineDivider` 实色顶栏，禁止不透明遮帘或硬切分界线。WebView/画布/PTY/IDE 等需防遮挡场景允许 `overlayHeader = false`，但须标注 `// ui-native:`（见 [治理规范](governance.md#原生例外标注-ui-native)）。
- **设置首页扁平分组**：按用户任务分组，独立功能使用各自同行级入口，不用「管理」「更多」「扩展」等总入口代替真实名称；分段器只用于同一任务、同一对象的平级视图；低频技术诊断同样遵循 [L0–L5 门槛](../ui-design-system-v1.md#1-一屏决策l0l5-容器路由)。
- **预测返回容器**：全屏预测返回浮层统一使用 `DsPredictiveBackOverlay`（`DsPredictiveBackPreset`：`BOTTOM_TUCK` / `M3_DETACH_CARD` / `IOS_PARALLAX`），配合 `rememberDevicePageShape` 匹配物理屏幕圆角（设备边界例外见 [圆角令牌与轮廓](geometry.md#圆角令牌与轮廓)）。
- **阅读器顶栏与原位悬浮搜索**：聊天全文选择与 Markdown 阅读器共享 `TextReaderHeader`，集成原位悬浮玻璃搜索（`JELLY` 档用 `DsJellySearchBarHost`，常规档用 `DsMorphingContent` + `DsSearchField(floating = true)` + `DsTopBarIconButton` + `DsRollingText` `1 / N` 命中计数）与 `DsTopBarSelector`，保留各自职责与滚动位置。
- **双层底栏滚动折叠与文件管理**：底部双层悬浮停靠栏统一使用 `DsScrollDockCollapseState`（`rememberDsScrollDockCollapseState` + `dsDockCollapseLowerLayer` / `dsDockCollapseUpperStatus`），并沿用同套渐进边缘模糊与柔边渐隐材质。文件管理保留专用双层雾蓝文件夹（`DsFolderIcon`）与隐文件区分；非选择态用底部位置胶囊与独立搜索，选择态、文件权限与读屏不变。

### 专用面板规范

| 面板类型 | 展示内容与状态 | 动作、生命周期与复用 |
| --- | --- | --- |
| **安装与更新面板** | 对象、必要版本、当前阶段、真实进度与可执行动作；日志默认折叠 | 取消/后台/重试/安装按能力出现，离页不取消或重复启动；复用 [公共进度与日志](feedback.md) |
| **服务管理与账号卡片** | 对象与运行位置、公共状态标签、必要信息与主次操作；账号不显示凭据 | 按真实状态驱动连接/运行/失败/处理中并防重复触发；保留原生登录、退出与恢复流程 |
| **首次引导与权限申请** | 每步只做一件事，显示真实进度；区分必需与可选权限（仅允许步骤可跳过） | 复用公共容器，保留系统授权、拒绝与恢复，不以自定义弹窗替代 |
| **日志查看器** | 嵌入默认折叠；未结构化日志不猜等级，保留原文、ANSI、分页与脱敏 | 复用 `DsLogPanel` / `DsTextLogPanel`（自动跟随、上滑暂停、回底按钮）；独立页配公共搜索/筛选/复制 |

原生授权、媒体、终端键盘与文本选择保留平台行为。开发聊天进入终端后，实际选区可通过原生选择菜单「添加到聊天草稿」追加到原编辑器（每次最多 8,000 字符）；返回后可继续编辑或删除，不自动发送。已切换会话、工作区或终端不沿用旧选区，普通日志、复制与分享保持原行为。

## UI 文案与功能指南

- **少解释、去极客黑话**：普通设置只显示名称、实际值和控件；标题或当前状态已说清的条目不硬凑副标题。常规卡片、按钮与主列表使用直白日常用语（如「登录」「已连接」「已过期」），不在表面堆砌底层协议术语（如 `OAuth 2.1`、`远程 HTTP`、`回环回调`、`已同步到 CLI`），技术字段仅放高级展开区、详情页或故障诊断中。功能名称与状态不自行附加「（实验）」「(experimental)」等修饰标签。独立功能入口使用单一、准确的名称；不得用斜杠、并列技术标签拼接不同能力，标题已明确的内容不要重复展示。
- **内置功能指南**：仅复杂流程需要指南；保留前置条件、有效命令、兼容限制及排障，同一内容只在所属指南出现，页面不复述。
- **文案实现**：应用静态文案统一走 Android 字符串资源，保留翻译、占位符、读屏和真实错误；Agent 输出与协议字段不改写。
