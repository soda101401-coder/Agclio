# 公共组件管理与验收

[UI 标准索引](../ui-design-system-v1.md) · [模块职责](../ARCHITECTURE.md#ui-管理)

## 分层收口原则（改动前必看）

修改或审计 UI 前，先明确改动属于四层中的哪一层（表面与材质 / 结构与排版 / 交互与动效 / 场景装配）以及页面所属场景，**禁止把所有界面按同一套模板强行统一**：

| 场景类型 | 典型范围 | 允许统一的范围 | 明确边界 |
| --- | --- | --- | --- |
| **高频可见主界面与特化面板** | 聊天主舞台、消息气泡、输入栏、快捷面板、加号弹出面板、代码编辑器、Markdown/STEM/A2UI/音视频渲染器 | **只统一底层**：容器材质（表面色、圆角/描边/阴影令牌）、动效（`AppMotion`、按压反馈、减弱动效）与系统栏/小白条/IME 避让 | **未收到明确问题反馈时，不得擅自修改其布局、信息密度与专属内部样式**；外层套公共弹窗/浮层壳（`DsFloatingPopover` / `DsAnchoredPopup` / `DsBottomSheet` / `DsFullScreenDialog`），内部保留独立定义 |
| **通用管理区与低频深层角落** | 二三四级设置子页、Agent 配置、文件/备份/服务/插件/定时任务管理，以及冲突、报错、日志、分享、恢复、诊断、崩溃等边缘弹窗 | **全量收口**：统一卡片壳（`DsGroupedCard` / `DsSettingsGroup`）、按钮层级（`DsActionPair` / `DsJoinedActionPair` / `DsDangerRow`）、破坏性二次确认（`DsConfirmDialog`）、底部抽屉与系统栏边距 | 主动排查并清零平时不易注意到的隐藏角落、嵌套卡片、双重边距、未确认破坏性操作与绘制期性能/重组问题 |
| **独立终端区** | 本地终端、PTY 附着页、命令输出 | 统一暗色终端材质、暗色系统栏反色（`terminalSystemBars` / `ApplyDialogSystemBars`）与动效令牌 | 保持终端专用深色画布，不套浅色通用设置卡片 |

## 顶栏与顶部渐进模糊收口规则

所有设置页、二级子页、引导/阅读器全屏弹窗及工作区工具页统一遵循以下顶栏与边缘材质规范：

- **统一页面壳与顶栏组件**：默认使用 `DsPageFrame(overlayHeader = true)` + `DsTopBar`（设置页使用 `SettingsSubPage` / `SettingsTopBar`），使用统一圆形毛玻璃操作按钮；禁止新增原生 `TopAppBar` / `CenterAlignedTopAppBar` / `SmallTopAppBar` / `MediumTopAppBar` / `LargeTopAppBar`，禁止手搓 `Row + DsIconButton + DsHairlineDivider` 实色顶栏。
- **Telegram 式渐进模糊与柔边渐隐**：顶栏与状态栏区域统一通过 `dsEdgeMaterial` / `dsTopEdgeMaterial` 承载渐进毛玻璃模糊与柔和渐变渐隐（`solidFraction = 0f`、开启 `backdrop = true`），禁止使用不透明纯色遮帘或 `DsHairlineDivider` 硬切分界线；正文滚动容器通过 `LocalPageHeaderHeight.current` 预留顶部内边距，让内容自然滚入顶栏与状态栏后方。
- **底部悬浮停靠栏同源规则**：底部悬浮胶囊/输入栏（如文件浏览器底部胶囊、聊天输入停靠栏）遵循同套渐进边缘模糊与柔边渐隐材质规范，保持上下边缘视觉连续。
- **原生画布例外（`// ui-native:`）**：仅当全屏页面内容为 WebView、画布、PTY 终端或 IDE 编辑器等交互表面、叠层顶栏会遮挡首行交互区域时，允许使用 `DsPageFrame(overlayHeader = false)` 配合 `DsTopBar`，且必须在调用处显式标注 `// ui-native: 具体原因`。

## 分组说明与提示文案下沉规则（Telegram 式卡片外 Footer）

参考 Telegram 分组设置页的视觉层级，将卡片内空间留给操作与状态，说明性文案统一放在卡片外下方：

- **统一使用卡片外 Footer**：静态说明、生效范围、默认策略、兼容说明以及无操作按钮的中性提示，统一放在对应分组卡片**下方**的画布上，设置页优先使用 `SettingsSection(footer = ...)` / `SettingsSectionFooter`，其他模块使用 `DsSectionFooter`。
- **禁止中性说明塞入卡片或横幅**：禁止用无操作按钮的中性 `DsHintBanner`（默认 `tone = DsStatusTone.NEUTRAL` 且无 `actionLabel`）承载静态解释性文案；禁止把纯说明段落塞进卡片内部占行，或通过 `DsSectionHeader(subtitle = ...)` 把长段解释堆在卡片上方。
- **`DsHintBanner` 的保留边界**：仅用于**动态反馈或强提醒**——包括 `DANGER`（错误/失败）、`WARNING`（风险/未生效/配置冲突提醒）、`SUCCESS`（显式完成反馈），或带有 `actionLabel`/`onAction` 可点击动作的引导横幅；这类动态或可交互横幅保持使用 `DsHintBanner`，不降级为静默 footer。

## 公共组件管理与预览

改公共行为去 `core-designsystem` 组件或令牌单点收口；业务只传内容、真实状态和回调，不在业务模块复制局部卡片包装或私自覆盖底层边框、阴影与动效曲线。测量、绘制共用规格。查入口用 `python3 scripts/check_ui_design_system.py --catalog`，预览复用现有实现。

## 适用边界

按[场景管理](../ui-design-system-v1.md#场景管理)选规范。Navigation 3 和路由归 `core-navigation`，不进通用视觉层。

## 公共组件治理与验收范围

提交前执行 `python3 scripts/check_ui_design_system.py --base <基线提交>`。必要平台例外在调用处写 `// ui-native: 具体原因`。编译、构建及人工验收分工见[开发规范](../CONTRIBUTING.md)。
- **全胶囊悬浮顶/底栏（聊天主舞台，对齐 Telegram 聊天页）**：当顶部/底部所有控件均已由悬浮毛玻璃胶囊承载时，背景仅铺轻透渐变面纱（`dsFloatingChromeEdgeScrim`，顶部/底部约 56%→0% 柔和衰减），不对整条区域叠全宽模糊，让消息内容在胶囊周围保持清晰通透。
