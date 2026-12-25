# 应用容器、终端与专用场景

[UI 标准索引](../ui-design-system-v1.md) · 公共按钮、表单和弹窗只见[公共控件](components.md)，提示和进度只见[反馈](feedback.md)。

## 应用容器与独立场景

应用级弹窗选择公共壳（`DsFullScreenDialog` / `DsModalDialog`），业务只提供内容、关闭条件和真实回调。终端、IDE、媒体和专业渲染保留各自的 PTY、编辑、缩放、选择、输入及语法；统一外围，不重写核心链路。

## 应用级容器

- **`DsPageFrame`**：统一管理固定/叠层顶栏、底栏与唯一 Insets，正文由原渲染器接管。`overlayHeader = true` 时自动挂载 `DsMaterialHost`、`dsTopEdgeMaterial` 顶部渐进模糊、底部柔和遮罩并发布 `LocalPageHeaderHeight`，让滚动内容自然穿透顶栏。仅显示真实支持的分享、下载等动作；代码与文档继承主题，媒体可保留沉浸式深色。
- **设置首页扁平化与共享分段 Hub（`SettingsHubScreens`）**：设置根页保持扁平分组结构，将碎片化的同域配置收口为共享分段 Hub（顶部分段器切换关联子页），低频与技术性诊断项统一折叠进高级诊断分组；`Agent 团队` 收口为「常驻角色库」，抽屉侧提供轻量 Dot 纯聊入口。
- **预测返回容器**：全屏预测返回浮层统一使用 `DsPredictiveBackOverlay`（`DsPredictiveBackPreset`：`BOTTOM_TUCK` / `M3_DETACH_CARD` / `IOS_PARALLAX`），配合 `rememberDevicePageShape` 匹配物理屏幕圆角。
- **阅读器顶栏与原位悬浮搜索**：聊天全文选择与 Markdown 阅读器共享 `TextReaderHeader`，集成原位悬浮玻璃搜索（JELLY 档走 `DsJellySearchBarHost`，常规档走 `DsMorphingContent` + `DsSearchField(floating = true)` + `DsTopBarIconButton` + `DsRollingText` `1 / N` 命中计数）与 `DsTopBarSelector`，分别保留选择原文和阅读/进入编辑器的职责及滚动位置。侧栏用既有手势、回弹和切换器。
- **双层底栏滚动折叠与文件管理**：底部双层悬浮停靠栏统一使用 `DsScrollDockCollapseState`（`rememberDsScrollDockCollapseState` + `dsDockCollapseLowerLayer` / `dsDockCollapseUpperStatus`，用于文件管理与历史侧栏）。文件管理保留专用双层雾蓝文件夹与隐文件区分；非选择态用底部位置胶囊和独立搜索，选择态、文件权限与读屏不能因紧凑样式改变。

#### 安装与更新面板（已确认）

展示对象、必要版本、当前阶段、真实进度与可执行动作。日志默认折叠；取消、后台、重试与安装按能力出现，离页不取消或重复启动。用[公共进度与日志](feedback.md)，不新做一套状态。

#### 服务管理与账号卡片（已确认）

显示对象与运行位置、公共状态标签、必要信息和主次操作。按真实状态驱动连接、运行、失败与处理中；防重复触发。账号展示实际身份和授权，不显示凭据；原生登录、退出及恢复流程不改。

#### 首次引导与权限申请（已确认）

每步只做一件事，显示真实进度；区分必需和可选权限，仅允许的步骤可跳过。复用公共容器，保留系统授权、拒绝和恢复，不以自定义弹窗替代。

#### 日志查看器（已确认）

嵌入默认折叠并复用 `DsLogPanel` / `DsTextLogPanel`（支持自动跟随、上滑暂停跟随及 `DsExpandableContent` 回底按钮）；独立页用公共搜索、筛选、复制和跟随。未结构化日志不猜等级，保留原文、ANSI、分页和脱敏；向上浏览暂停跟随，用户可恢复。

### 实现与验收边界

原生授权、媒体、终端键盘与文本选择保留平台行为。

## UI 文案与功能指南（全量迁移统一规则）

### 页面信息层级

普通设置只显示名称、实际值和控件；设置标签与说明优先使用用户可懂的自然语言，避免把底层协议/诊断术语直接暴露在主路径中。复杂功能主页面只放当前步骤、风险、真实异常与恢复；原因和可执行下一步在发生处说明。

### 内置功能指南

只有复杂流程需要指南；保留前置条件、有效命令、兼容限制及排障，复用页面导航。同一内容只在所属指南出现，页面不复述。

### 文案实现

应用静态文案用 Android 字符串资源，保留翻译、占位符、读屏和真实错误；Agent 输出、协议字段不改写。
