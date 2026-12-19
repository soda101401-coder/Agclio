# 公共控件与场景组合

[UI 标准索引](../ui-design-system-v1.md) · [材质](material.md) · [尺寸](geometry.md) · [动效](motion.md)

## 基础控件 V1（设计定稿）

| 用途 | 公共入口 |
| --- | --- |
| 设置与导航 | `DsSettingsGroup`、`DsSettingsRow`、`DsGroupedListRow`、`DsSectionHeader`、`DsSectionFooter`、`DsSettingsSubPage`、`SettingsRowList` / `SettingsRowGroup` |
| 连续配置、预览与展开 | `DsGroupedCard`、`DsKeyValueCard`、`DsInsetBlock`、`DsPreviewChoiceGroup`、`DsMiniScreenThumb`、`DsTopBarExpandButton` / `DsTopBarExpandCard`、`DsExpandableSettingsRow`、`DsSpacedColumn` |
| 状态摘要与指标卡 | `DsStatusHeroCard`、`DsMetricTileRow`、`DsUsageMeter`、`DsMetricTile`、`DsMetricBar` |
| 普通、多行、搜索、密码、分组表单行 | `DsTextField`、`DsStateTextField`、`DsPasswordField`、`DsSearchField`、`DsCollapsibleSearchBar`、`DsJellySearchBarHost`、`DsCompactSearchField`、`DsFormGroup`、`DsFormFieldRow`、`DsPasswordFormFieldRow` |
| 开关、复选、单选、数值 | `DsSwitch`、`DsCheckbox`、`DsRadioButton`、`DsSlider`、`DsSelectionCheck` / `DsAnimatedSelectionCheck`、`DsChoiceSurface` |
| 少量就地选择 / 同级切换 | `DsAnchoredChoiceRow` / `DsAnchoredChoiceMenu` / `DsSlidingSelector` / `DsAdaptiveSlidingSelector` |

- **整卡分组 + 内缩分隔线规范**：`DsSettingsGroup`、`DsGroupedCard` 与 `DsGroupedListRow` 统一使用单张无描边整卡（`cardGroup = 22dp` 外圆角、`border = null`），相邻行取消旧版 2dp 拆散缝隙，改用 `DsInsetDivider`（左缩进对齐文字起线）分隔；`LazyColumn` 中的 `DsGroupedListRow` 以 0dp 行间距与 0dp 内圆角无缝拼合成整卡。含折叠项的纵向列改用 `DsSpacedColumn` + `Modifier.dsCollapsibleGap()` 避免间距跳动。
- **状态摘要与 KPI 卡片**：仅在具备真实运行状态、配额或存储指标的中心页（如 Runtime & Linux、Codex Home、DSH Home、Project Checkpoints）顶部使用 `DsStatusHeroCard` + `DsMetricTileRow` + `DsUsageMeter`，严格绑定真实状态与主题令牌，不在纯配置菜单页堆砌指标卡。
- **设置页动作位置固定**：设置行仅显示影响操作的副标题，普通入口不重复画箭头。整页只允许两类可点入口——整行设置项（左图标、右 chevron）与顶栏图标；服务类动作（检查更新、重启、安装）做成设置行，状态写进副标题，不再堆整宽胶囊。
- **危险操作走 `DsDangerRow`**：警告图标 + 错误色文字，独立置于页面或卡片末尾，点击进 `DsConfirmDialog` 二次确认；不用整宽红色按钮。
- **对象卡**统一用 `DsObjectCard`：名称（≤2 行）、真实状态 `meta`（≤2 行）、至多 1 个开关、1 个 `⋯` 菜单（内置 `DsAnchoredPopup`）；编辑、测试、删除等动作只进菜单，卡内不放并排按钮。
- **不设刷新按钮**：页面进入、连接恢复时自动加载；失败时在错误提示处给「重试」。需要手动刷新时用下拉刷新，不在工具栏放刷新按钮。
- **按钮与胶囊预算**：一屏最多一个实色主操作；用 `DsButton`（`PRIMARY` / `SECONDARY` / `OUTLINE` / `TEXT` / `DANGER`，`STANDARD` / `COMPACT`）表达层级，默认实色。仅同级辅助操作可用 `DsJoinedActionPair` / `DsActionPair` / `DsActionGroup`，各项保留独立语义及回调；重要和危险操作独立，窄屏允许改为纵向。
- **输入框统一标准（无框凹槽与分组表单行）**：彻底弃用四边描边方框与聚焦外发光 Halo。
  - **多字段紧凑/数值/凭据表单**（名称、URL、端口、超时、数量、API Key 等）：统一收进 `DsFormGroup`（`dsFormGroupColor()` 低饱和主题底色、`cardGroup` 圆角无描边）+ `DsFormFieldRow` / `DsPasswordFormFieldRow`（左标签 + 必填点 `required` + 右输入 + 可选 `unit` + 缩进细横线）；聚焦、报错或 `isValid` 时仅由缩进横线与柔和行底、标签色平滑反馈，压缩纵向高度避免弹键盘顶撞顶栏。
  - **独立单行与多行文本输入**（`DsTextField` / `DsPasswordField` / `DsStateTextField`）：单行（`min = 44.dp`）与多行（`min = 48.dp`）统一采用无框圆角凹槽底色（`dsFieldContainerColor()`、`radii.md`），普通聚焦保留光标、不加下划线；无底槽的线式输入保留焦点强调线。错误态保留 `2.dp` 内缩语义强调线、错误底色和错误提示。
  - **统一玻璃搜索栏（`DsSearchField` / `DsCollapsibleSearchBar` / `DsJellySearchBarHost`）**：所有常规搜索共用同一套 `46.dp` 起的圆角玻璃胶囊（`DsTactilePreset.CARD` 弹性外壳与局部柔光；文本、光标、选区和按钮热区不位移，键盘焦点保留焦点环）。
    - 仅当 `floating = true` 且位于独立采样层时采样实时背景（`dsMaterialBackdrop`）；内嵌或无采样层时走 `dsMaterialCardColor` + `dsSubtleSpecularHighlight`，绝不递归采样自身。
    - 顶栏横向空间紧张时使用 `DsCollapsibleSearchBar`；JELLY 动效开启时自动切换为 `DsJellySearchBarHost` 单胶囊 Container Transform（常规动效走 `AppMotion.Transitions.searchBarSwitch`）。
    - **IDE / 日志微工具栏搜索（`DsCompactSearchField`）**：严格限定于 `36.dp` 密集工具栏，不用于常规页面。
- **分段选择（`DsSlidingSelector` / `DsAdaptiveSlidingSelector`）**：优先用 `DsAdaptiveSlidingSelector`（按实测文本宽度在等宽拖拽与自然宽横滑间自动切换），支持 `Compact` / `Standard` 尺寸与 `Surface` / `HighContrast` / `Soft` 三种样式；按压或拖拽选中块时通过 `DsSlidingPillGlassOverlay`（绘制期零重组）平滑浮起为实时折射液态玻璃胶囊，静止态完全旁路着色器并保持实色；等待后端时不移动布局，失败回到已确认项。大字体增高，不裁字。
- 确认弹窗取消在左、确认在右，危险用对应语义色。设置列表选中使用 `DsSelectionCheck` / `DsAnimatedSelectionCheck`，不用「当前」字样；表单问答可用 `DsRadioButton` 或 `DsChoiceSurface`。密码默认隐藏；数字输入选对键盘，不替代校验。

## 顶栏、列表与多选

| 用途 | 公共入口 |
| --- | --- |
| 二级顶栏及滚动联动 | `DsTopBar` / `DsWorkspaceTopBar`，宿主持有滚动与 Insets |
| 顶栏单动作 | `DsTopBarIconButton`（`40.dp` 悬浮玻璃胶囊 + `48.dp` 触控区；卡内图标仍用 `DsIconButton`） |
| 顶栏展开新建 | `DsTopBarExpandButton` + `DsTopBarExpandCard`（配合 `LocalDsScrollToTop` 自动回顶） |
| 顶栏双项切换 | `DsTopBarSelector`（基于 `DsAdaptiveSlidingSelector(Compact, floatingTrack = true)`，按可用宽度等分、超宽横滑） |
| 顶栏合并双/多动作胶囊 | `DsTopBarActionCapsule` + `DsTopBarCapsuleAction`（单个 `40.dp` 玻璃胶囊内置 2–3 个同级图标动作） |
| 对象列表 / 文件树 | `DsObjectRow` / `DsCompactRow` + `LazyItemScope.dsObjectItemMotion`（稳定 key） |
| 多选 | `DsObjectRow.selectionMode` + `DsSelectionToolbar` / `DsSelectionAction`；业务持有选中 ID |
| 对象菜单、图标、分隔线 | `DsAnchoredPopup` / `DsButtonAnchoredPopup` / `DsActionItem` / `DsGestureMenuActionItem`；见[图标](icons.md)和[结构](geometry.md) |

- **顶栏合并动作胶囊（`DsTopBarActionCapsule`）**：顶栏一侧有 2–3 个同级高频图标动作（如新建 `+` 与设置 `⚙`、搜索与更多）时，优先合进同一个 `40.dp` 玻璃胶囊；各槽位保留独立热区、无障碍标签与按压反馈，低频或破坏性动作收进溢出菜单。
- 整行可多选并有可读的复选语义；多选时以勾选替代对象菜单。实机查点击/长按冲突、键盘与系统栏避让。

### 标签页与快捷工具栏（已确认）

对象标签用中性选中块，不用彩色底线；溢出可横滑，当前标签保持可见。切换和关闭独立，不破坏未保存状态、终端会话和关闭确认。工具栏用公共图标和对象菜单，空间不够先收低频动作。固定同级视图仍用 `DsAdaptiveSlidingSelector`。

### 滚动条与拖拽排序（已确认）

滚动条按真实滚动位置显示；无需滚动则不画，减少动效直接显隐。排序复用公共手柄和列表动效，保留稳定 key、取消恢复、顺序持久化和无障碍排序。聊天定位、IDE、终端和媒体保留专用手势。

## 操作浮层与底部操作面板

按**「最小容器原则 + 触发锚点 × 信息层级」**选型，不叠同类浮层：

- **能就地放进页面合理位置，就不单独弹窗**：信息量极少且与当前视图直接相关的内容，优先内联展示在页面或所属区块中，不为几行字硬套半屏或独立弹窗。
- **禁止给少量信息硬撑半屏**：`DsBottomSheet` 默认 `skipPartiallyExpanded = true`、`imePadding = true`、主题调和底色 `dsSheetContainerColor()`，高度必须贴合内容；长列表可用 `Modifier.dsSheetHeightCap(fraction)` 限高而不拉长短内容。
- 普通纵向正文用 `DsSheetScrollColumn` + `DsSheetHeader`，仅在仍有隐藏内容的一侧复用 `dsEdgeMaterial`，关闭模糊时保留渐隐；手柄与固定操作区在滚动区外。分段切换的摘要与明细共用 `DsSegmentedContent`。浮层显隐与父容器布局解耦时用 `DsOverlayVisibility`。
- `DsSectionHeader` / `DsSheetHeader` 的标题文本标注读屏标题语义；副标题与独立操作保持原焦点。

| 容器形态 | 适用条件（锚点 × 信息层级） | 公共入口与典型场景 |
| --- | --- | --- |
| **页面内联卡片 / 区块** | **信息极少且常驻相关**，可直接放在页面合理位置 | `DsGroupedCard` / `DsSectionFooter` / `DsHintBanner`：状态摘要、内嵌多 Agent 卡、行内提示 |
| **锚定浮层卡片** | **有明确触发按钮锚点** + 轻层级（少量短动作、快捷切换、手势菜单或二级子菜单） | `DsAnchoredPopup` / `DsButtonAnchoredPopup`（配 `dsReportButtonAnchor`）/ `DsAnchoredChoiceMenu` / `DsFloatingPopover` / `DsNestedPopupContent`：行尾 `⋮` 菜单、输入区快捷面板、`/` 斜杠命令 |
| **底部自适应短 Sheet** | **无就地锚点**，信息量中等、需完整折行并附 2~3 个操作，高度贴合内容 | `DsBottomSheet(skipPartiallyExpanded = true)`：当前目标、用量详情、文件详情、思考强度、项目上下文、预设选择 |
| **底部半屏 / 大屏 Sheet** | **信息层级重**，确实需要搜索、长列表滚动、多分区或独立浏览任务 | `DsBottomSheet` / `DsContentSheet`：引用历史对话、轨迹账本、会话统计、后台终端列表、变更审阅 |
| **居中确认弹窗** | **强打断的不可逆确认**，需要用户明确点「取消 / 确认」 | `DsConfirmDialog`（底层模态壳为 `DsModalDialog`）：删除对话、卸载组件、终止终端、清空数据 |

### 设置页 5 槽位统一法（已确认）

设置二级页统一按 **5 个固定槽位**归口，按需选用、顺位不变，杜绝同类按钮在卡片内并排堆砌：

| 槽位 | 职责 | 公共控件与按钮预算 |
| --- | --- | --- |
| **1 · 状态区** | 顶部对象状态与核心开关 | `AgentSettingsStatusHeader` / `DsStatusHeroCard` / `DsObjectCard`：名称、真实状态、至多 1 个开关 + 1 个 `⋯` 菜单；**仅在未安装 / 未登录 / 空态**时允许放 1 个整宽 `DsButton(PRIMARY)` |
| **2 · 操作与配置区** | 服务控制、依赖安装、跳转与诊断入口 | `SettingsSection` / `DsSettingsGroup` + 整行 `DsSettingsRow` / `DsExpandableSettingsRow`；对象卡内禁止并排堆胶囊，次要动作进 `⋯` 菜单 |
| **3 · 表单输入区** | 多字段配置、JSON/规则编辑与高级参数 | 默认收进 `AgentSettingsDetails`、`DsTopBarExpandCard` 或 `SettingsSheet`，底部至多 1 组 `DsActionPair`（次操作在左、主操作在右） |
| **4 · 日志与诊断区** | 服务日志、安装输出与诊断详情 | 默认折叠在 `AgentSettingsDetails` + `DsLogPanel` / `DsTextLogPanel` 内按需展开，不直接裸铺在页面底部 |
| **5 · 危险操作区** | 退出登录、卸载移除、清空数据 | 独立 `DsDangerRow` 锚定在页面最底部，点击进 `DsConfirmDialog` 二次确认 |

- **设置页统一容器收口（`SettingsDesign.kt` & `DsSettingsLayout.kt`）**：所有设置二级页走 `SettingsSubPage` 或 `DsSettingsSubPage`（悬浮顶栏穿透滚动 + `LocalPageHeaderHeight` 统一间距），一次性支线任务与短表单统一走 `SettingsSheet`（`SettingsFormDialog` 为其收口封装）；禁止新增已废弃的 `DsContentDialog`。
- **保留就地锚定浮层**：明确按钮触发且一张小卡片即可完成的交互紧贴锚点弹出（行尾/顶部用 `DsAnchoredPopup`，底部输入区贴触发器上沿用 `DsButtonAnchoredPopup`），二级子菜单原地复用 `DsNestedPopupContent` + `DsPopupBackHeader` 或 `DsAnchoredChoiceMenu`（`DsChoiceMenuOption.children`）。
- **收紧居中弹窗**：禁止用居中弹窗承接信息/状态/详情/列表展示；无就地锚点的按需信息卡改用底部自适应短 `DsBottomSheet`，靠下拉或遮罩关闭，**不设多余的「关闭」按钮**。
- **少量短选项统一用 `DsAnchoredChoiceMenu`**：锚定触发行，自带选中勾、加载/失败/空态与原地子菜单；选项多、文字长或需要搜索时改用 `DsBottomSheet` / `DsContentSheet` + `DsSearchField`。
- 工作区菜单复用 `ProjectPickerContent`，先显示已有项目；多个添加入口走同一浮层内的子菜单。复杂编辑和多步任务用独立页面；过渡、预测返回及 Tooltip 见[交互与动效](motion.md)。
