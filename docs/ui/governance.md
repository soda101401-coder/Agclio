# 公共组件管理与验收

[UI 标准索引](../ui-design-system-v1.md) · [模块职责](../ARCHITECTURE.md#ui-管理)

## 分层收口原则（改动前必看）

修改或审计 UI 前，先明确改动属于四层中的哪一层（表面与材质 / 结构与排版 / 交互与动效 / 场景装配）以及页面所属场景，**禁止把所有界面按同一套模板强行统一**：

| 场景类型 | 典型范围 | 允许统一的范围 | 明确边界 |
| --- | --- | --- | --- |
| **高频可见主界面与特化面板** | 聊天主舞台、消息气泡、输入栏、快捷面板、加号弹出面板、代码编辑器、Markdown/STEM/A2UI/音视频渲染器 | **只统一底层**：容器材质（表面色、圆角/描边/阴影令牌）、动效（`AppMotion`、按压反馈、减弱动效）与系统栏/小白条/IME 避让 | **未收到明确问题反馈时，不得擅自修改其布局、信息密度与专属内部样式**；外层套公共弹窗/浮层壳（`DsFloatingPopover` / `DsAnchoredPopup` / `DsButtonAnchoredPopup` / `DsBottomSheet` / `DsFullScreenDialog`），内部保留独立定义 |
| **通用管理区与低频深层角落** | 二三四级设置子页、Agent 配置、文件/备份/服务/插件/定时任务管理，以及冲突、报错、日志、分享、恢复、诊断、崩溃等边缘弹窗 | **全量收口**：统一卡片壳（`DsGroupedCard` / `DsSettingsGroup`）、单层面板防嵌套、按钮层级（`DsActionPair` / `DsJoinedActionPair` / `DsDangerRow`）、破坏性二次确认（`DsConfirmDialog`）、底部抽屉与系统栏边距 | 主动排查并清零平时不易注意到的隐藏角落、**卡套卡嵌套**、顶部按钮堆砌、双重边距、未确认破坏性操作与绘制期性能/重组问题 |
| **独立终端区** | 本地终端、PTY 附着页、命令输出 | 统一暗色终端材质、暗色系统栏反色（`terminalSystemBars` / `ApplyDialogSystemBars`）与动效令牌 | 保持终端专用深色画布，不套浅色通用设置卡片 |

## 信息层级与容器路由标准（L0–L5 硬门槛，全端唯一标准）

所有新增与重构界面必须按**信息量 × 交互复杂度 × 任务独立性**的硬指标落到唯一容器层级，**禁止按个人感觉在弹窗、半屏卡、折叠区与二级页之间混用**。不新增冗余样式，只锁死既有公共组件的路由边界：

| 层级 | 触发硬门槛 | Agclio 唯一标准容器 | 明确禁止 |
| --- | --- | --- | --- |
| **L0 行内** | 开关、2–3 项平级视图/Tab 或 2 项面板模式头滑块、状态/告警条件揭示、单层轻折叠（≤5 行只读预览或 1–3 个关联条件字段） | 行内控件 / `DsAdaptiveSlidingSelector` / `DsExpandableContent`（**仅限 1 层**） | 禁止嵌套折叠（折叠套折叠）、折叠内放多字段表单或滚动列表、伪折叠（展开仅 1 行操作/短说明必须拍平）、禁止在卡片内再套外框卡片（卡套卡） |
| **L1 锚点浮层** | 2–5 项设置枚举单选、明确按钮锚点的次级操作菜单、轻量级联子菜单 | `DsOptionRow` / `DsAnchoredChoiceMenu` / `DsAnchoredPopup` / `DsButtonAnchoredPopup` / `DsNestedPopupContent` | 禁止放文本输入框或复杂表单状态；禁止把多个设置枚举堆叠成一排排滑块或卡片内预设小药丸 |
| **L2 居中弹窗** | 破坏性确认、纯告知决策、或 **≤1 个输入字段**的轻输入（如重命名、单 URL、单密码） | `DsConfirmDialog` / `DsInputDialog`（已统一接入 iOS 27 物理动效） | 严禁塞入 **≥2 个输入字段**或混合多种表单控件（输入+复选/选择器）；禁止充当信息/详情/列表展示页 |
| **L2 · 底部提示卡（轻提示变体）** | 值得注意的短事件通知、无需输入或强制决策的简短信息与可选后续处理 | `DsBottomNoticeCard`，见[通知三级阅读](feedback.md#通知三级阅读已确认) | 禁止把短提示变成管理/长日志/搜索/表单；普通轻提示不滥弹；有锚点操作仍走 L1，强制/危险确认仍走居中 L2，溢出使用同一 L3 壳 |
| **L3 表单/详情半屏卡** | **≥2 个字段**表单、≥6 项/分组/需搜索单选、无锚点上下文详情、筛选/对象选择面板 | 标准底部 Sheet（`DsBottomSheet` / `SettingsSheet` / `DsSelectionSheet` 共用 `DsSnapBottomSheet`，不再新增 `SettingsFormDialog` 命名混淆包装） | 禁止为 1 句话说明或 2 项轻操作开整张 Sheet；禁止在 Sheet 内放多余的「关闭」按钮；**禁止在 Sheet 内再套一层多余的外框卡片** |
| **L4 半屏卡续接** | 在半屏卡内继续钻取子步骤，或从详情卡发起独立编辑任务 | **同任务钻取**：同一张卡内用 `DsMorphingContent` 原地翻页（高度自适应、把手不动）；**独立新模态任务**（如详情卡点编辑进表单卡）：最多叠加第 2 张 Sheet（深度上限 2 层，须显式标注 `// ui-native:`） | 严禁在原生 Material3 `DsBottomSheet` 内无序套娃叠 3+ 张 Sheet |
| **L5 二级全屏页** | 独立长列表、多分组设置、完整搜索过滤、大文件 Diff/代码/JSON 全屏编辑、实时 PTY 终端 | `SettingsSubPage` / `DsSettingsSubPage` / `DsFullScreenDialog` | 禁止把 `DsModalDialog` 硬撑到 80%+ 屏幕当作搜索页或编辑器 |

### 4 条不可突破的分流铁律

1. **字段数量红线（0–1 vs ≥2）**：`DsConfirmDialog` / `DsInputDialog` 严格限定为 **0 或 1 个交互字段**（二元确认或单值输入）。只要表单包含 **2 个及以上字段**（哪怕只是「名称 + 地址」或「输入框 + 复选框」组合），一律升格到 L3 底部 Sheet，不再往确认弹窗里堆表单。
2. **折叠（Accordion）克制原则**：`DsExpandableContent` / `DsExpandableSettingsRow` 只是微展开工具，不是「二级页面的廉价替代品」。
   - 允许原位折叠：状态/告警/加载态条件揭示、单层 1–3 个关联条件字段、有界且 ≤5 行的只读诊断预览。
   - 必须拍平：折叠后仅有 1 行操作或 1 段短说明的伪折叠，直接展示并用 `DsHairlineDivider` 分隔。
   - 必须升格为 L3 Sheet 或 L5 二级子页：多字段表单、代码/JSON 原始文本编辑、实时 PTY 终端、无界列表（完整记忆文件/多账户 CRUD/大文件 Diff）或**任何嵌套折叠**；主列表中同类能力的开关（如内置 Agent 与 ACP）必须在同一层级提供直接 `DsSwitch`，禁止部分直开、部分必须点进二级页才能启用。
   - 指示器一致性：原位展开行统一传入 `expanded = isExpanded`（复用 `AppMotion.disclosureRotation` 旋转箭头），严禁在原位展开行使用静态 `showChevron = true`（仅表示跳页）或额外叠放第二枚 `Up/Down` 图标。
3. **半屏卡内部翻页 vs 叠卡边界**：在 Sheet 内点击进入同任务下一步（如列表项看明细、选分支、切步骤）必须走卡内原地切换（`DsMorphingContent`），保持同一张卡与顶部把手连续；只有真正独立的模态写任务（例如查看对象详情时点「编辑」）才允许在最顶层开启第 2 张 Sheet，且全端任何场景不得出现 ≥3 层 Sheet 堆叠。
4. **`DsModalDialog` 严格白名单**：`DsModalDialog` 仅作为 `DsConfirmDialog` / `DsInputDialog` 及极少数居中轻量定制弹窗（如紧凑取色器）的底层壳，禁止在业务层直接用 `DsModalDialog` 拼装占屏 ≥80% 的搜索抽屉、长列表或全屏编辑页（此类场景统一走 L3 Sheet 或 L5 `DsFullScreenDialog`）。

## 顶栏与顶部渐进模糊收口规则

所有设置页、二级子页、引导/阅读器全屏弹窗及工作区工具页统一遵循以下顶栏与边缘材质规范：

- **统一页面壳与顶栏组件**：默认使用 `DsPageFrame(overlayHeader = true)` + `DsTopBar`（设置页使用 `SettingsSubPage` / `DsSettingsSubPage` / `SettingsTopBar`），使用统一圆形毛玻璃操作按钮；禁止新增原生 `TopAppBar` / `CenterAlignedTopAppBar` / `SmallTopAppBar` / `MediumTopAppBar` / `LargeTopAppBar`，禁止手搓 `Row + DsIconButton + DsHairlineDivider` 实色顶栏。
- **渐进模糊与柔边渐隐**：顶栏与状态栏区域统一通过 `dsEdgeMaterial` / `dsTopEdgeMaterial` 承载渐进毛玻璃模糊与柔和渐变渐隐（`solidFraction = 0f`、开启 `backdrop = true`），禁止使用不透明纯色遮帘或 `DsHairlineDivider` 硬切分界线；正文滚动容器通过 `LocalPageHeaderHeight.current` 预留顶部内边距，让内容自然滚入顶栏与状态栏后方。
- **底部悬浮停靠栏同源规则**：底部悬浮胶囊/输入栏（如文件浏览器底部胶囊、聊天输入停靠栏）遵循同套渐进边缘模糊与柔边渐隐材质规范，保持上下边缘视觉连续。
- **全胶囊悬浮顶/底栏（聊天主舞台）**：磨砂档通过 `dsEdgeMaterial` 自动启用 2-pass AGSL 真渐进模糊加轻透顶幕，实色与液态档保留顺滑渐隐；玻璃材质仅用于悬浮按钮、悬浮胶囊与悬浮弹出卡片等悬浮叠层，禁止对贴底内嵌卡片或卡内实底按钮叠加玻璃材质（详见 [表面与材质 — 材质准入第一原则](material.md#材质准入第一原则贴底内嵌禁玻璃悬浮叠层才用玻璃)）。
- **原生画布例外（`// ui-native:`）**：仅当全屏页面内容为 WebView、画布、PTY 终端或 IDE 编辑器等交互表面、叠层顶栏会遮挡首行交互区域时，允许使用 `DsPageFrame(overlayHeader = false)` 配合 `DsTopBar`，且必须在调用处显式标注 `// ui-native: 具体原因`。

## 统一交互语法与单选收口规则（全端铁律）

除聊天主舞台（消息气泡、工具调用卡、思考折叠、Diff 与输入栏）外，全端设置、管理、表单与选择场景统一收口到同一套交互语法，严禁在业务页自创额外变体：

- **2–5 项设置枚举单选 → 锚定弹出菜单行（`DsOptionRow`）**：统一使用 `DsOptionRow`（整行触发 `DsAnchoredPopup`，右侧显示当前值和下箭头），默认只写标题，影响选择的短信息可用副标题，解释性说明统一落到卡片外 `DsSectionFooter` / `SettingsSection(footer = ...)`。
- **2–3 项平级视图/Tab 切换或 2 项面板模式头 → 滑块分段器（`DsSlidingSelector` / `DsAdaptiveSlidingSelector`）**：仅用于平级视图切换（如页面 Tab / 筛选器）或 2 项面板模式头（如「跟随系统 / 自定义」），禁止把多个设置枚举堆叠成一排排滑块。
- **≥6 项 / 分组 / 带副标题或需搜索的单选 → 统一选择抽屉（`DsSelectionSheet`）**：条目 `≥10` 时自动开启搜索栏；`DsCheckbox` 仅用于多选实体列表。
- **单字段输入弹窗 → `DsInputDialog`**：居中单字段输入（支持密文小眼睛、校验提示、取消→重置按钮切换）；≥2 字段表单一律进底部 `FormSheet`（左标签右无框输入、顶栏 `✕`/`✓`、移动端 0 底部悬浮按钮栏、顶部单条 `ErrorBanner`）。
- **确认与破坏性操作 → 居中 `DsConfirmDialog`**：最多 2 个按钮（破坏性动作使用红字浅底），纯告知 1 个按钮；禁止用底部 Sheet 做破坏性确认。
- **单层面板与零按钮堆砌**：`DsBottomSheet` 与 `DsSettingsGroup` 内不套子卡片（依赖 `LocalSurfaceLevel` 与 `DsInsetDivider` 分层）；设置页顶部不放并排胶囊操作卡，新建/同步等动作统一进顶栏 `DsTopBarIconButton` / `DsTopBarActionCapsule`，连接测试等服务动作做成整行 `DsSettingsRow`。
- **异步进度与零禁用清单**：统一非阻塞顶部进度条 + 行内锁定 + 顶部浮层提示（`DsNotificationHost`），零阻塞 Loading 弹窗；全端 **0 FAB、0 侧滑删除、0 下拉刷新、0 底部 SnackBar/Toast**；单行最多 4 槽位且仅 1 个主控件，移动 Sheet 顶栏 ≤3 个动作槽位。
- **4+ 项平级分类与多维筛选 → 36dp 公共标准（`DsCategoryStrip` / `DsFilterPickerButton`）**：4 项以上平级分类走 `36dp` 横滑 `DsCategoryStrip`（超宽自动附 `24dp` 渐隐与 `36dp` `⌄` 溢出菜单）；多维状态/排序/属性筛选走 `36dp` 中性 `DsFilterPickerButton` + `DsAnchoredPopup`。正文顶部最多保留 1 层分类或筛选条，禁止把分段器、常驻搜索栏、分类条与筛选行多层叠放。
- **明确禁止**：禁止用 `DsExpandableContent` / 折叠行隐藏设置单选、禁止整页手写 `DsRadioButton` 单选列表、禁止用 `FlowRow` + `DsPresetChip` 或业务私有 `TagFilterChip` 替代分类/单选/表单预设、禁止把多选项拆成两排堆叠滑块。

## 分组说明与提示文案下沉规则（卡片外 Footer）

遵循分组设置页的清晰视觉层级，将卡片内空间留给操作与状态，说明性文案统一放在卡片外下方：

- **统一使用卡片外 Footer**：静态说明、生效范围、默认策略、兼容说明以及无操作按钮的中性提示，统一放在对应分组卡片**下方**的画布上，设置页优先使用 `SettingsSection(footer = ...)` / `SettingsSectionFooter`，其他模块使用 `DsSectionFooter`。
- **禁止中性说明塞入卡片或横幅**：禁止用无操作按钮的中性 `DsHintBanner`（默认 `tone = DsStatusTone.NEUTRAL` 且无 `actionLabel`）承载静态解释性文案；禁止把纯说明段落塞进卡片内部占行，或通过 `DsSectionHeader(subtitle = ...)` 把长段解释堆在卡片上方。
- **`DsHintBanner` 的保留边界**：仅用于**动态反馈或强提醒**——包括 `DANGER`（错误/失败）、`WARNING`（风险/未生效/配置冲突提醒）、`SUCCESS`（显式完成反馈），或带有 `actionLabel`/`onAction` 可点击动作的引导横幅；这类动态或可交互横幅保持使用 `DsHintBanner`，不降级为静默 footer。

## 文案克制与去极客化原则（少解释、重真实信息）

信息页、管理页与对象卡片依靠真实状态、关键数据与明确操作撑起页面层次，**不追求空洞极简**，但必须砍掉“生怕用户看不懂”的冗余解释与极客术语堆砌：

- **少解释、不重复说教**：标题或当前状态已经说清的条目，不硬凑副标题或长段解释；副标题与卡片外 `DsSectionFooter` 只保留影响决策的真实信息（如当前状态、来源、生效范围或必要风险提示），禁止把同一含义换句话再解释一遍。
- **日常界面去协议黑话**：常规卡片、按钮和主列表默认用直白日常用语（如「登录」「已连接」「已过期」「管理笔记与文档」），不在表面堆砌底层协议与工程术语（如 `OAuth 2.1`、`远程 HTTP`、`回环回调`、`已同步到 CLI` 等）；技术字段与底层参数只放在高级展开区、详情页或故障诊断中按需查看。
- **不自行加冗余标签**：功能名称与状态直呼其名，不自行附加「（实验）」「(experimental)」等修饰前缀或后缀，除非需求明确要求。

## 高频交互与动效标准（公共交互原语）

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

- **自动硬拦截项（FAIL）**：业务层新增原生 M3 控件 / `Surface` / `Dialog` / `Popup`、已废弃的 `DsContentDialog`、设置页堆按钮（`settings:button-pile`）、底部 Sheet 多余关闭按钮（`sheet:close-button`）、不透明顶栏遮帘（`topbar:opaque-scrim`）、无例外标注的非叠层顶栏（`topbar:non-overlay-frame`）、单选折叠套壳（`choice:accordion-selector`）、设置页新增手写 Radio 单选（`choice:settings-radio`）、同容器堆叠双滑块（`choice:stacked-sliders`）、确认弹窗塞入多字段表单（`confirm:form-content`）、Sheet 内无序嵌套 Sheet（`sheet:nested-sheet`）、嵌套折叠（`expandable:nested`）、局部硬编码动效（`motion:local-spec`）以及 UI/资源层 Emoji（`emoji:ui/resource`）。
- **人工复核提示项（REVIEW）**：组合卡片重复包装与卡套卡嵌套（`review:composite:*`）、手写语义色（`review:semantic-color`）、`FlowRow + DsPresetChip` 单选复核（`review:choice-preset-chip`）、自定义动效曲线（`review:motion`）与后端提示 Emoji（`emoji:backend`）。
