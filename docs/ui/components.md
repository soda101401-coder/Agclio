# 公共控件与场景组合

[UI 标准索引](../ui-design-system-v1.md) · [材质](material.md) · [尺寸](geometry.md) · [动效](motion.md)

## 基础控件 V1

| 用途 | 公共入口 |
| --- | --- |
| 设置与导航 | `DsSettingsGroup`、`DsSettingsRow`、`DsGroupedListRow`、`DsSectionHeader`、`DsSectionFooter`、`DsSettingsSubPage`、`SettingsRowList` / `SettingsRowGroup` |
| 连续配置、预览与展开 | `DsGroupedCard`、`DsKeyValueCard`、`DsInsetBlock`、`DsPreviewChoiceGroup`、`DsMiniScreenThumb`、`DsTopBarExpandButton` / `DsTopBarExpandCard`、`DsExpandableContent`、`DsSpacedColumn` |
| 状态摘要与指标卡 | `DsStatusHeroCard`、`DsMetricTileRow`、`DsMetricTile`、`DsMetricBar` |
| 输入、密码、搜索与分组表单 | `DsTextField`、`DsStateTextField`、`DsPasswordField`、`DsSearchField`、`DsActionSearchField`、`DsJellySearchBarHost`、`DsCompactSearchField`、`DsFormGroup`、`DsFormFieldRow`、`DsPasswordFormFieldRow` |
| 按钮与悬浮底板 | `DsButton`、`DsPrimaryPillButton`、`DsActionPair`、`DsJoinedActionPair`、`DsActionGroup`、`DsDangerRow`、`DsSolidFloatingSurface` |
| 开关、复选、单选、数值 | `DsSwitch`、`DsCheckbox`、`DsRadioButton`、`DsSlider`、`DsSelectionCheck` / `DsAnimatedSelectionCheck`、`DsChoiceSurface` |
| 单选控件（三场景收口） | **2–5 项设置枚举**：`DsOptionRow`（整行触发 `DsAnchoredPopup`，右显当前值与下箭头）；**2–3 项平级视图/Tab 或 2 项面板模式头**：`DsAdaptiveSlidingSelector`；**≥6 项 / 分组 / 需搜索**：`DsSelectionSheet`（`≥10` 项自动开搜索） |
| 分类与多维筛选（36dp 体系） | **4+ 项平级分类横滑**：`DsCategoryStrip` / `DsCategoryChip`（`36.dp` 无描边中性底 + 唯一主色选中态，超宽自动出 `24.dp` 渐隐与 `36.dp` 溢出菜单）；**多维条件 / 状态 / 排序筛选**：`DsFilterPickerButton`（`36.dp` 中性胶囊 `PILL` 或行内 `BARE` 裸锚点 + `DsAnchoredPopup`） |

`DsSlider` 默认采用实底断轨（`12→14dp`）配竖条游标（`5×26→3.5×30dp`）与停靠指示点（`≤10` 档逐档显示、连续模式仅留终点），不套玻璃折射；主题色盘可传入渐变画刷保持连续渐变轨与纯白柔影游标。

- **整卡分组与单层纪律（严禁卡套卡）**：`DsSettingsGroup`、`DsGroupedCard` 与 `DsGroupedListRow` 统一渲染为单张无描边整卡（几何与 `DsInsetDivider` 见 [结构与排版](geometry.md#分组卡片几何)），**严禁在分组卡内部再套第二层带底色/圆角的卡片**；一般说明放卡外 `DsSectionFooter` / `SettingsSection(footer = ...)`，操作前必读风险用组内无框 `DsInlineHint`。含折叠项的纵向列改用 `DsSpacedColumn` + `Modifier.dsCollapsibleGap()` 避免间距跳动。
- **动态分组身份**：会因异步清单、筛选、安装或删除而换序的 `DsSettingsGroup` 通过 `itemKey` 传入真实对象 ID；普通 `Column` / `LazyColumn` 的动态行同样使用稳定对象 key。非该对象的刷新或重排不得触发开关动效；静态固定行无需额外 key。
- **状态摘要与 KPI 卡片**：仅在具备真实运行状态、配额或存储指标的中心页顶部使用 `DsStatusHeroCard` + `DsMetricTileRow` + `DsMetricBar`，不在纯配置菜单页堆砌指标卡，也不在设置页顶部放并排胶囊操作卡（新建、同步等动作统一收进顶栏）。`DsStatusHeroCard` 自动透传 `LocalSurfaceLevel.next()`，`DsMetricTileRow` / `DsMetricTile` 随层级自动分层，并支持 `valueFirst = true` 切换「数字先行」2×2 指标网格。
- **设置页动作与危险行**：设置行仅显示影响操作的副标题，单行最多 4 槽位且仅 1 个主控件；服务类动作（检查更新、重启、安装、测试连接）做成整行 `DsSettingsRow`，状态写进副标题，不在卡片内堆并排胶囊按钮。危险操作统一用 `DsDangerRow`（独立置页尾，点击进 `DsConfirmDialog` 二次确认），不用整宽红色按钮。
- **对象卡与刷新**：对象卡统一用 `DsObjectCard`（名称 ≤2 行、真实状态 `meta` ≤2 行、至多 1 个开关 + 1 个 `⋯` 菜单；编辑/测试/删除进菜单，卡内不放并排按钮）。默认进入或连接恢复时自动加载，失败在错误处给「重试」；不在卡片内放显式刷新按钮，确需手动刷新走顶栏隐式同步或按场景保留下拉刷新。
- **按钮预算与双色调自适应**：一屏最多一个实色主操作；用 `DsButton`（`PRIMARY` / `SECONDARY` / `OUTLINE` / `TEXT` / `DANGER`，`STANDARD` / `COMPACT`）表达层级。`PRIMARY` 走唯一主强调色（`dsHighContrastFill()` / `dsOnHighContrastFill()`，深冷饱和色系按 `prefersWhiteOnAccent` 强制纯白字保 `≥4.5:1`）；`SECONDARY` / `OUTLINE` / `TEXT` 与禁用底色走 `dsTonalActionFill(dsCurrentSurfaceColor(), onSurface)` 随 `LocalSurfaceLevel` 自动适配；禁用态前景由 `dsDisabledActionForeground` 保 `≥3.0:1` 可读与极性。仅同级辅助操作用 `DsJoinedActionPair` / `DsActionPair` / `DsActionGroup`，窄屏可改纵向。
- **输入框与搜索栏统一标准（无框凹槽）**：彻底弃用四边描边方框与聚焦外发光 Halo。
  - **分组短字段**（端口、超时、数量等）：`DsFormGroup` + `DsFormFieldRow`（左标签、右输入、可选单位，末行/单行保留短输入线与缩进强调线）。
  - **独立/多行/密文输入**（URL、API Key、密码等）：`DsTextField` / `DsPasswordField` / `DsStateTextField` 实底圆角凹槽；普通聚焦保留光标不加下划线，报错保留语义线、底色和提示。密码默认隐藏；数字输入选对键盘，不替代校验。
  - **玻璃搜索与内嵌提交胶囊**：常规搜索统一用 `DsSearchField`（`46.dp` 玻璃胶囊，`DsTactilePreset.CARD` 弹性外壳；仅 `floating = true` 且位于独立采样层时采样 `dsMaterialBackdrop`，否则走 `dsInsetMaterialSurface` / `dsSurfaceInnerRim` 防止递归采样）；「单行输入 + 主操作」场景统一用 `DsActionSearchField`（`46.dp` 内嵌 `34.dp` 同心提交圆钮，加载态显示 3 柱块扫描 `DsActivityIndicator`）。顶栏原位展开搜索在 `JELLY` 档用 `DsJellySearchBarHost`（常规档走 `AppMotion.Transitions.searchBarSwitch`）。`DsCompactSearchField` 严格限定于 `36.dp` IDE/日志微工具栏。
- **分段选择（`DsSlidingSelector` / `DsAdaptiveSlidingSelector`）**：优先用 `DsAdaptiveSlidingSelector`（按实测宽度在等宽拖拽与自然宽横滑间自动切换），支持 `Compact` / `Standard`、`Surface` / `HighContrast` / `Soft` 及 `SlidingSelectorColorStyle`（默认 `ACCENT_TINT`、`ACCENT_FILL`、`NEUTRAL`）；液态档按压/拖拽时经 `DsSlidingPillGlassOverlay` 浮起折射，静止态旁路着色器；等待后端不移布局，失败回已确认项；大字体增高不裁字。
- **单选、预设与折叠边界**：
  - 2–5 项枚举及设置页服务预设/模板套用统一走 `DsOptionRow`（带色点/图标传 `optionLeading`，高风险切换加 `DsConfirmDialog` 守卫）；已有锚点轻列表可复用 `DsAnchoredChoiceRow` / `DsAnchoredChoiceMenu`。共享技能与共享 MCP 的目标分配用设置行与开关。
  - 禁止用折叠手风琴包裹单选、禁止整页手写 `DsRadioButton` / `DsSelectionCheck` 单选列表、禁止用 `FlowRow` + `DsPresetChip` 承接分类/单选/表单预设、禁止将多选项拆成两排堆叠滑块。`DsSelectionCheck` 仅限多选或复杂元数据列表，`DsRadioButton` 仅限对话内 Agent 问答表单。
  - **折叠克制**：`DsExpandableContent` 仅限 1 层（状态/告警条件揭示、1–3 个关联条件字段或 ≤5 行只读诊断预览）；展开仅 1 行操作或 1 段短说明的伪折叠必须拍平并用 `DsHairlineDivider` 分隔；主列表中同类能力的开关（如内置 Agent 与 ACP）必须在同一层级提供直接 `DsSwitch`；原位展开行统一传 `expanded = isExpanded`（`AppMotion.disclosureRotation`），严禁使用静态 `showChevron = true` 或叠放第二枚箭头。
  - **列表单选状态**：`DsActionItem` / `DsChoiceRow` 用尾部勾选标记当前项，已选与未选行同底色同字样（含工作区）；仅终端标签等持续导航场景显式启用 `showSelectedFill`；选中项不用「当前」字样。
- **分类与多维筛选（36dp 体系 + 正文上方单层上限）**：
  - 2–3 项互斥主视图/作用域用 `DsAdaptiveSlidingSelector`（顶栏用 `DsTopBarSelector`），禁止横滑或叠第二排分段器。
  - 4+ 项平级分类横滑统一用 `DsCategoryStrip`（`36.dp` 高度、`dsGroupedCardColor()` 无描边中性底、仅选中项用实色 `primary`；超宽右侧自动出 `24.dp` 渐隐与 `36.dp` `⌄` 溢出按钮，点开 7.5 行限高 `DsAnchoredPopup`），严禁业务私有 `TagFilterChip` 或 `FlowRow` 胶囊墙。
  - 多维条件/状态/排序筛选统一用 `DsFilterPickerButton`（`PILL` 胶囊或行内 `BARE` 裸锚点，显示当前值 + 等宽计数 + 下拉箭头，原地弹 `DsAnchoredPopup` / `DsNestedPopupContent`）。
  - **正文上方单层上限**：搜索优先收进顶栏 `DsJellySearchBarHost` / `DsSearchField`；正文顶部最多保留 **1 层**分类或筛选条，严禁分段器、常驻搜索栏、分类条与筛选行多层叠放。
- **确认与单值弹窗**：`DsConfirmDialog` 取消在左、确认在右，最多 2 个按钮（破坏性动作红字浅底），纯告知 1 个按钮，禁止用底部 Sheet 做破坏性确认。`DsInputDialog` 支持密文小眼睛、校验提示与取消→重置切换；输入标签与标题完全重复时设 `showFieldLabel = false`（保留无障碍标签）。`DsModalDialog` 仅作居中轻模态（如紧凑取色器）底层壳，禁止拉成 ≥80% 屏的搜索/列表/编辑页。

## 顶栏、列表与多选

| 用途 | 公共入口 |
| --- | --- |
| 二级顶栏及滚动联动 | `DsTopBar` / `DsWorkspaceTopBar`，宿主持有滚动与 Insets |
| 顶栏单动作 / 合并多动作 | `DsTopBarIconButton`（`40.dp` 玻璃胶囊 + `48.dp` 触控区；卡内图标用 `DsIconButton`）；同侧 2–3 个高频动作合并进 `DsTopBarActionCapsule` + `DsTopBarCapsuleAction`（各槽独立热区与语义，低频/危险收溢出菜单） |
| 顶栏展开新建 / 双项切换 | `DsTopBarExpandButton` + `DsTopBarExpandCard`（配 `LocalDsScrollToTop` 回顶）；`DsTopBarSelector`（`Compact, floatingTrack = true`） |
| 对象列表 / 文件树 / 多选 | `DsObjectRow` / `DsCompactRow` + `LazyItemScope.dsObjectItemMotion`（稳定 key）；`DsObjectRow.selectionMode` + `DsSelectionToolbar` / `DsSelectionAction`（业务持有选中 ID） |
| 对象菜单与浮层 | `DsAnchoredPopup` / `DsButtonAnchoredPopup` / `DsFloatingActionPopup` / `DsActionItem` / `DsGestureMenuActionItem`；图标与结构见 [图标](icons.md)、[结构](geometry.md) |

- 多选整行可点并保留复选语义，多选态以勾选替代对象菜单；实机核查点击/长按冲突、键盘与系统栏避让。
- **文件路径与限定滚轮**：文件浏览器顶栏路径胶囊展开后自当前目录向根目录纵向连线展示，支持直跳祖先目录与复制路径；`DsNumberPicker` 仅用于有限整数选择（滚动收定后保存，支持无障碍范围与方向键，不改调度时区）。
- **标签页、滚动条与拖拽排序**：对象标签用中性选中块（不用彩色底线），溢出可横滑且保持当前标签可见，切换与关闭独立；滚动条按真实滚动显示（无需滚动不画）；排序复用公共手柄与稳定 key、取消恢复及无障碍排序。

## 操作浮层与底部操作面板

容器分级严格遵循 [L0–L5 容器路由](../ui-design-system-v1.md#1-一屏决策l0l5-容器路由)，能就地放进页面就不单独弹窗：

- **画布底 Sheet + 单层内容卡**：`DsBottomSheet` 默认开启键盘避让并取 `dsSheetContainerColor()`；底层 `DsSnapBottomSheet` 在幂等 `DsElevatedSurfaceTheme` 内重置 `LocalSurfaceLevel = DsSurfaceLevel.Page`，使内部的 `DsSheetCardGroup`（`dsSheetCardColor()` 委托 `dsGroupedCardColor()`）、`DsSettingsGroup`、`DsFormGroup`、`DsMetricTileRow` 与普通页共享自动分层，**严禁在分组卡内套第二层卡片**。常规 L3 使用共享标准停驻（首停 9/16 屏，长内容可上拉，最高 90%），禁止用 `CONTENT_FIT` 把详情、表单、管理及选择面板压成短底卡；短事件提示才使用专用 `DsBottomNoticeCard`。长列表用 `Modifier.dsSheetHeightCap(fraction)` 限高；`DsBottomSheet` / `SettingsSheet` 共用 `DsSnapBottomSheet` 动画与关闭回调；纯平面轻量动作/选择半屏复用 `DsSheetActionRow`、`DsSheetDivider` 与 `DsSheetFooterNote`。
- **Sheet 顶栏与翻页**：传入 `title` 自动固定显示 `DsSheetHeader`（通过 `LocalDsSheetDismiss` 在左上角提供 `×`，二级子页可用 `leading` 覆写为 `←`；移动 Sheet 顶栏 ≤3 个动作槽位；无多余「关闭」按钮）；编辑/排序确认型半屏直接传 `onConfirm`（及 `confirmEnabled`）在右侧渲染对称圆形 `✓`，表单半屏移动端 **0 底部悬浮按钮栏** + 顶部单条错误提示；多操作通过 `headerActions` 进 `DsTopBarCapsuleSurface`。标题栏与正文对齐 `screenHorizontal`（`16dp`）、顶栏与正文间距 `md`（`12dp`）；多字说明落正文卡片下方 `DsSectionFooter`。同任务钻取用 `DsMorphingContent` 原地翻页；独立编辑最多叠第 2 张 Sheet（须标 `// ui-native:`）。
- **滚动与可上拉详情**：普通纵向正文用 `DsSheetScrollColumn`（仅隐藏内容侧用 `dsEdgeMaterial`）；分段摘要与明细共用 `DsSegmentedContent`；浮层显隐与父布局解耦用 `DsOverlayVisibility`。先短览再上拉展开的面板统一接入 [`DsSnapBottomSheet`](../../core-designsystem/src/main/kotlin/com/agclio/ui/designsystem/DsSnapBottomSheet.kt)。
- **就地锚定浮层与归属**：行尾/顶部用 `DsAnchoredPopup`，底部输入区贴触发器上沿用 `DsButtonAnchoredPopup`（配 `dsReportButtonAnchor`），二级子菜单原地用 `DsNestedPopupContent` + `DsPopupBackHeader` 或 `DsAnchoredChoiceMenu`（`DsChoiceMenuOption.children`）。点击空白收回且与键盘焦点独立；原页离开、锚点卸载或会话失效时立即卸载，禁止跨页置顶。工作区菜单复用 `ProjectPickerContent`。

### 设置页 5 槽位统一法

设置二级页统一走 `SettingsSubPage` 或 `DsSettingsSubPage`，按以下 **5 个固定槽位**顺位排布（按需选用）：

| 槽位 | 职责 | 公共控件与按钮预算 |
| --- | --- | --- |
| **1 · 状态区** | 顶部对象状态与核心开关 | `AgentSettingsStatusHeader` / `DsStatusHeroCard` / `DsObjectCard`：名称、真实状态、至多 1 开关 + 1 `⋯` 菜单；**仅未安装/未登录/空态**允许放 1 个整宽 `DsButton(PRIMARY)`；新建/同步上移顶栏 |
| **2 · 操作与配置区** | 服务控制、依赖安装、跳转与诊断 | `SettingsSection` / `DsSettingsGroup` + 整行 `DsSettingsRow` / `DsOptionRow` / `DsExpandableContent`；次要动作进 `⋯` 菜单，说明落 `SettingsSection(footer = ...)` |
| **3 · 表单输入区** | 多字段配置、JSON/规则编辑与高级参数 | 默认收进 `AgentSettingsDetails`、`DsTopBarExpandCard` 或 `SettingsSheet`，底部至多 1 组 `DsActionPair`（次在左、主在右） |
| **4 · 日志与诊断区** | 服务日志、安装输出与诊断详情 | 默认折叠在 `AgentSettingsDetails` + `DsLogPanel` / `DsTextLogPanel` 内按需展开 |
| **5 · 危险操作区** | 退出登录、卸载移除、清空数据 | 独立 `DsDangerRow` 锚定页底，点击进 `DsConfirmDialog` 二次确认 |

- **Agent 账号首页**：AGY、Codex、Claude、OpenCode、DSH 和 ACP 详情统一使用 `ProviderAccountHeroCard`（原生首页由 `ProviderSettingsHeroHeader` 保持相同间距），账号状态由现有原生账号投射确定，未启动/离线与未登录分开；仅明确需要登录、重新登录或安装才允许整宽主按钮。CLI 运行、版本、连接及充值等独立操作放相应设置行，未知状态不得假设为未登录。
