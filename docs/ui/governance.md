# 公共组件管理与验收

[UI 标准索引](../ui-design-system-v1.md) · [模块职责](../ARCHITECTURE.md#ui-管理)

## 分层收口原则（改动前必看）

修改或审计 UI 前，先明确改动属于四层中的哪一层（表面与材质 / 结构与排版 / 交互与动效 / 场景装配）以及页面所属场景，**禁止把所有界面按同一套模板强行统一**：

| 场景类型 | 典型范围 | 允许统一的范围 | 明确边界 |
| --- | --- | --- | --- |
| **高频可见主界面与特化面板** | 聊天主舞台、消息气泡、输入栏、快捷面板、加号弹出面板、代码编辑器、Markdown/STEM/A2UI/音视频渲染器 | **只统一底层**：容器材质（表面色、圆角/描边/阴影令牌）、动效（`AppMotion`、按压反馈、减弱动效）与系统栏/小白条/IME 避让 | **未收到明确问题反馈时，不得擅自修改其布局、信息密度与专属内部样式**；外层套公共弹窗/浮层壳（`DsFloatingPopover` / `DsAnchoredPopup` / `DsButtonAnchoredPopup` / `DsBottomSheet` / `DsFullScreenDialog`），内部保留独立定义 |
| **通用管理区与低频深层角落** | 二三四级设置子页、Agent 配置、文件/备份/服务/插件/定时任务管理，以及冲突、报错、日志、分享、恢复、诊断、崩溃等边缘弹窗 | **全量收口**：统一卡片壳（`DsGroupedCard` / `DsSettingsGroup`）、按钮层级（`DsActionPair` / `DsJoinedActionPair` / `DsDangerRow`）、破坏性二次确认（`DsConfirmDialog`）、底部抽屉与系统栏边距 | 主动排查并清零平时不易注意到的隐藏角落、嵌套卡片、双重边距、未确认破坏性操作与绘制期性能/重组问题 |
| **独立终端区** | 本地终端、PTY 附着页、命令输出 | 统一暗色终端材质、暗色系统栏反色（`terminalSystemBars` / `ApplyDialogSystemBars`）与动效令牌 | 保持终端专用深色画布，不套浅色通用设置卡片 |

## 顶栏与顶部渐进模糊收口规则

所有设置页、二级子页、引导/阅读器全屏弹窗及工作区工具页统一遵循以下顶栏与边缘材质规范：

- **统一页面壳与顶栏组件**：默认使用 `DsPageFrame(overlayHeader = true)` + `DsTopBar`（设置页使用 `SettingsSubPage` / `DsSettingsSubPage` / `SettingsTopBar`），使用统一圆形毛玻璃操作按钮；禁止新增原生 `TopAppBar` / `CenterAlignedTopAppBar` / `SmallTopAppBar` / `MediumTopAppBar` / `LargeTopAppBar`，禁止手搓 `Row + DsIconButton + DsHairlineDivider` 实色顶栏。
- **Telegram 式渐进模糊与柔边渐隐**：顶栏与状态栏区域统一通过 `dsEdgeMaterial` / `dsTopEdgeMaterial` 承载边缘材质。标准磨砂模式可使用渐进模糊与柔和渐隐，液态玻璃模式只使用渐变（`solidFraction = 0f`、开启 `backdrop = true`），禁止使用不透明纯色遮帘或 `DsHairlineDivider` 硬切分界线；正文滚动容器通过 `LocalPageHeaderHeight.current` 预留顶部内边距，让内容自然滚入顶栏与状态栏后方。
- **底部悬浮停靠栏同源规则**：底部悬浮胶囊/输入栏（如文件浏览器底部胶囊、聊天输入停靠栏）遵循同套渐进边缘模糊与柔边渐隐材质规范，保持上下边缘视觉连续。
- **全胶囊悬浮顶/底栏（聊天主舞台，对齐 Telegram 聊天页）**：当顶部/底部所有控件均已由悬浮毛玻璃胶囊承载时，背景仅铺轻透渐变面纱（`dsFloatingChromeEdgeScrim`，顶部/底部柔和衰减），不对整条区域叠全宽模糊，让消息内容在胶囊周围保持清晰通透。
- **原生画布例外（`// ui-native:`）**：仅当全屏页面内容为 WebView、画布、PTY 终端或 IDE 编辑器等交互表面、叠层顶栏会遮挡首行交互区域时，允许使用 `DsPageFrame(overlayHeader = false)` 配合 `DsTopBar`，且必须在调用处显式标注 `// ui-native: 具体原因`。

## 单选控件二元收口规则（全端铁律）

除对话内 Agent 问答与带多列复杂元数据的多选/对象列表外，全端单选交互只允许两种形态，严禁在业务页自创第三套交互：

- **2–4 个固定选项 → 滑块分段选择器**：统一使用 `DsAdaptiveSlidingSelector` / `SettingsSegments` / `AgentModeSetting`，说明文案放在下方以 `DsMorphingContent` 随选项平滑切换。
- **≥5 个选项或动态长列表 → 锚点弹出选择行**：统一使用 `DsAnchoredChoiceRow` / `DsAnchoredChoiceMenu`；超长且需搜索时改用 `DsBottomSheet` + `DsSearchField`。
- **明确禁止**：禁止用 `DsExpandableContent` / 折叠行隐藏单选、禁止整页手写 `DsRadioButton` / `DsSelectionCheck` 单选列表、禁止用 `FlowRow` + `DsPresetChip` 替代常规单选、禁止把多选项拆成两排堆叠滑块。

## 折叠（Accordion）vs 二级子页 vs 底部抽屉信息层级规则

折叠（`DsExpandableContent` / `DsExpandableSettingsRow`）是**微展开工具**，不是「二级页面的廉价替代品」：

- **允许保留原位折叠（Inline Conditional）**：状态/告警/加载态条件揭示、单字段条件输入（如开启 SSH / 手动端点 / 手动 DNS 后的 1–3 个关联字段）、有界且 ≤5 行的只读诊断信息或预览。
- **必须直接拍平（Flatten）**：折叠后仅有 1 行操作或 1 段短说明的伪折叠（如单行「服务器日志」折叠壳），直接展示该行并用 `DsHairlineDivider` 分隔。
- **必须升格为二级子页（`SettingsSubPage`）或底部抽屉（`DsBottomSheet`）**：包含多字段表单、代码/JSON 原始文本编辑器、实时 PTY 终端、无界列表（如完整记忆文件/多账户 CRUD/大文件 Diff）或**嵌套折叠（折叠套折叠）**的复杂模块；主列表中同类能力的开关（如所有内置 Agent 与 Paseo）必须在同一层级提供直接 `DsSwitch`，禁止部分直开、部分必须点进二级页才能启用。
- **指示器一致性**：原位展开行统一传入 `expanded = isExpanded`（复用 `AppMotion.disclosureRotation` 旋转箭头），严禁在原位展开行使用静态 `showChevron = true`（仅表示跳页）或额外叠放第二枚 `Up/Down` 图标。

## 分组说明与提示文案下沉规则（Telegram 式卡片外 Footer）

参考 Telegram 分组设置页的视觉层级，将卡片内空间留给操作与状态，说明性文案统一放在卡片外下方：

- **统一使用卡片外 Footer**：静态说明、生效范围、默认策略、兼容说明以及无操作按钮的中性提示，统一放在对应分组卡片**下方**的画布上，设置页优先使用 `SettingsSection(footer = ...)` / `SettingsSectionFooter`，其他模块使用 `DsSectionFooter`。
- **禁止中性说明塞入卡片或横幅**：禁止用无操作按钮的中性 `DsHintBanner`（默认 `tone = DsStatusTone.NEUTRAL` 且无 `actionLabel`）承载静态解释性文案；禁止把纯说明段落塞进卡片内部占行，或通过 `DsSectionHeader(subtitle = ...)` 把长段解释堆在卡片上方。
- **`DsHintBanner` 的保留边界**：仅用于**动态反馈或强提醒**——包括 `DANGER`（错误/失败）、`WARNING`（风险/未生效/配置冲突提醒）、`SUCCESS`（显式完成反馈），或带有 `actionLabel`/`onAction` 可点击动作的引导横幅；这类动态或可交互横幅保持使用 `DsHintBanner`，不降级为静默 footer。

## 高频交互与动效标准（Telegram 式交互原语）

下列 7 套动效原语统一在 `core-designsystem` 单点沉淀、复用 `AppMotion` 弹簧曲线并遵循减弱动效（`AgclioDesign.reducedMotion`）；所有落点必须严守「不改动聊天主舞台既有入口职责」边界：

1. **多选态顶/底栏原位胶囊变形（`FileExplorer`、`BackupsSettingsProjectsPage`）**：进入多选态时禁止硬切整条 ActionMode，原有悬浮圆钮原地旋切（`←` ↔ `×`），中心标题原地弹簧展开为「已选 N 项」毛玻璃胶囊，底部悬浮胶囊原位变形为批量操作栏，退出时原路回弹。
2. **首页顶部引擎胶囊下拉上下文 HUD（`ChatTopBar`）**：保留聊天主舞台极简顶栏；按住顶部中间引擎胶囊下拉或轻点，1:1 跟手撑开为圆角毛玻璃上下文 HUD（`TopBarMorphingContextHudOverlay`，含上下文水位条 + 一键压缩、当前工作区/Git 状态、可折叠会话级 MCP 状态与活跃后台任务、本轮耗时及权限/思考快捷切换），左右圆钮同步淡出让位，上推或点击空白处回弹。
3. **越界蓄力进度环触发动作（`DsOverscrollActionContainer`）**：滚至边界后继续拖拽，浮出圆形图标与进度环，跨过 100% 阈值触发轻弹与触觉反馈、松手执行；适用于**聊天区越界蓄力新建对话**（手势与顶部胶囊下拉错开避免冲突），以及**Diff / 文件阅读器（`UnifiedDiffViewer`、`NativeArtifactPreview`）底部上拉切下一文件**。
4. **侧边栏项目文件夹轻叠堆展开（`ChatHistoryDrawer`）**：仅对「对话数 ≥ 2 且当前折叠」的工作区卡片在底部露 1–2 层 6dp 轻景深薄边，展开时最近 3 条对话带交错弹簧散开，单条对话项目保持扁平，不套用于无真实数据的空态页。
5. **锚定毛玻璃弹层原地二级子菜单（`DsAnchoredPopup` / `DsButtonAnchoredPopup` / `DsAnchoredChoiceMenu` / `DsNestedPopupContent` + `DsPopupBackHeader`）**：菜单项含子级选择时，禁止关闭弹层再跳第二个弹窗；在同一个毛玻璃容器内用 `animateContentSize` 平滑缩放并横滑切入子菜单（带 `← 返回`）。优先落于已有 `⋮` 或多级弹层的页面：`VideoPlayerUi`（倍速子菜单）、`AgentApprovalPanel`（始终允许子菜单）、`FileExplorerBars`（排序/新建子菜单）、`IdeScreenTopBar` / `GitSourceControlHeader`、`ChatHistoryDrawerItemRow`、`LocalTerminalDialogChrome`。
6. **顶栏原位搜索胶囊 + 键盘上方命中跳转条（`DsJellySearchBarHost` / `DsCollapsibleSearchBar` / `DsSearchField(floating = true)`；落点 `NativeArtifactPreview`、`TextReaderHeader`、`FileExplorerBars`）**：进入搜索时顶栏原位展开为毛玻璃搜索胶囊，输入关键词后紧贴键盘上方（`imePadding`）浮出 `1 / N` 命中计数、列表总览与 `↑ ↓` 逐条跳转条。
7. **差异翻页滚字（`DsRollingText`）**：文案或数字发生增量切换时，自动比对前后字符串的最长公共前缀与公共后缀，保持不变部分静止，仅对变化的字符/数字段执行纵向翻页滚动（复用 `AppMotion.Transitions.tickerSlide`），减弱动效下直接瞬切。优先落于 Agent 思考/执行状态与耗时（`ThinkingAccordion`、`AgentExecutionGroup`）、Token 统计切换（`TokenUsageDetailsSheet`）、多选计数（`已选择 N 项`）、搜索命中计数（`1 / N`）及越界蓄力提示文案。

## 公共组件管理与预览

改公共行为去 `core-designsystem` 组件或令牌单点收口，**并在同一轮提交中同步更新 `docs/ui/*` 对应规范**；业务只传内容、真实状态和回调，不在业务模块复制局部卡片包装或私自覆盖底层边框、阴影与动效曲线。测量、绘制共用规格。查入口用 `python3 scripts/check_ui_design_system.py --catalog`，预览复用现有实现。

## 适用边界

按[场景管理](../ui-design-system-v1.md#场景管理)选规范。Navigation 3 和路由归 `core-navigation`，不进通用视觉层。

## 公共组件治理与验收范围

提交前执行 `python3 scripts/check_ui_design_system.py --base <基线提交>`（另支持 `--catalog` 导出公共入口目录、`--motion` 动效专项、`--review` 附带复核提示、`--self-test` 校验脚本自身）。必要平台例外在调用处写 `// ui-native: 具体原因`。编译、构建及人工验收分工见[开发规范](../CONTRIBUTING.md)。

- **自动硬拦截项（FAIL）**：业务层新增原生 M3 控件 / `Surface` / `Dialog` / `Popup`、已废弃的 `DsContentDialog`、设置页堆按钮（`settings:button-pile`）、底部 Sheet 多余关闭按钮（`sheet:close-button`）、不透明顶栏遮帘（`topbar:opaque-scrim`）、无例外标注的非叠层顶栏（`topbar:non-overlay-frame`）、单选折叠套壳（`choice:accordion-selector`）、设置页新增手写 Radio 单选（`choice:settings-radio`）、同容器堆叠双滑块（`choice:stacked-sliders`）、局部硬编码动效（`motion:local-spec`）以及 UI/资源层 Emoji（`emoji:ui/resource`）。
- **人工复核提示项（REVIEW）**：组合卡片重复包装（`review:composite:*`）、手写语义色（`review:semantic-color`）、`FlowRow + DsPresetChip` 单选复核（`review:choice-preset-chip`）、自定义动效曲线（`review:motion`）与后端提示 Emoji（`emoji:backend`）。
