# 公共控件与场景组合

[UI 标准索引](../ui-design-system-v1.md) · [材质](material.md) · [尺寸](geometry.md) · [动效](motion.md)

## 基础控件 V1（设计定稿）

| 用途 | 公共入口 |
| --- | --- |
| 设置与导航 | `DsSettingsGroup`、`DsSettingsRow`、`DsGroupedListRow`、`DsSectionHeader`、`DsSectionFooter`、`DsSettingsSubPage`、`SettingsRowList` / `SettingsRowGroup` |
| 连续配置、预览与展开 | `DsGroupedCard`、`DsKeyValueCard`、`DsInsetBlock`、`DsPreviewChoiceGroup`、`DsMiniScreenThumb`、`DsTopBarExpandButton` / `DsTopBarExpandCard`、`DsExpandableSettingsRow`、`DsSpacedColumn` |
| 状态摘要与指标卡 | `DsStatusHeroCard`、`DsMetricTileRow`、`DsUsageMeter`、`DsMetricTile`、`DsMetricBar` |
| 普通、多行、搜索、内嵌操作输入、密码、分组表单行 | `DsTextField`、`DsStateTextField`、`DsPasswordField`、`DsSearchField`、`DsActionSearchField`、`DsCollapsibleSearchBar`、`DsJellySearchBarHost`、`DsCompactSearchField`、`DsFormGroup`、`DsFormFieldRow`、`DsPasswordFormFieldRow` |
| 开关、复选、单选、数值 | `DsSwitch`、`DsCheckbox`、`DsRadioButton`、`DsSlider`、`DsSelectionCheck` / `DsAnimatedSelectionCheck`、`DsChoiceSurface` |
| 单选控件（三场景收口） | **2–5 项设置枚举**：`DsOptionRow`（整行触发 `DsAnchoredPopup`，右侧显示当前值和下箭头）；**2–3 项平级视图/Tab 或 2 项面板模式头**：`DsAdaptiveSlidingSelector`；**≥6 项 / 分组 / 需搜索**：`DsSelectionSheet` |
| 分类与多维筛选（36dp 体系） | **4+ 项平级分类横滑**：`DsCategoryStrip` / `DsCategoryChip`（36dp 无描边中性底 + 唯一主色选中态，超宽自动出 24dp 渐隐与 36dp 溢出菜单）；**多维条件 / 状态 / 排序筛选**：`DsFilterPickerButton`（36dp 中性胶囊 `PILL` 或行内 `BARE` 裸锚点 + `DsAnchoredPopup`） |

`DsSlider` 默认使用半透明主题色轨道和滑钮，主题色盘可传入渐变画刷展示数值对应的颜色范围。

- **整卡分组 + 单层面板纪律（严禁卡套卡）**：`DsSettingsGroup`、`DsGroupedCard` 与 `DsGroupedListRow` 统一使用单张无描边整卡（连续外圆角 `AgclioDesign.radii.cardGroup`、`border = null`），相邻行取消旧版 2dp 拆散缝隙，改用 `DsInsetDivider`（左缩进对齐文字起线）分隔；`LazyColumn` 中的 `DsGroupedListRow` 以 0dp 行间距与 0dp 内圆角无缝拼合成整卡。**严禁卡内套卡（禁止在 `DsSettingsGroup` / `DsGroupedCard` 内部再套一层带底色/圆角的分组卡片）**；画布型半屏（`DsBottomSheet` / `DsSnapBottomSheet` / `SettingsSheet`，底色走 `dsSheetContainerColor()` 画布色）允许内放**单层** `DsSettingsGroup`、`DsFormGroup` 或内容卡片以对齐 FlClash / iOS 分组层级，同样严禁卡内再套第二层卡。一般解释放在组外 `DsSectionFooter` / `SettingsSection(footer = ...)`。必须在操作前读到的风险或前提用组内无框 `DsInlineHint`，详见[行高与内容对齐](geometry.md#行高与内容对齐)。含折叠项的纵向列改用 `DsSpacedColumn` + `Modifier.dsCollapsibleGap()` 避免间距跳动。
- **动态分组身份**：会因异步清单、筛选、安装或删除而换序的 `DsSettingsGroup` 通过 `itemKey` 传入真实对象 ID；普通 `Column` / `LazyColumn` 的动态行同样使用稳定对象 key。开关的初始值来自真实持久选项，非该对象的刷新或重排不得触发开关动效；用户实际修改仍保留公共动效。静态固定行不需要额外 key。
- **状态摘要与 KPI 卡片**：仅在具备真实运行状态、配额或存储指标的中心页（如 Runtime & Linux、Codex Home、DSH Home、Project Checkpoints）顶部使用 `DsStatusHeroCard` + `DsMetricTileRow` + `DsUsageMeter`，严格绑定真实状态与主题令牌，不在纯配置菜单页堆砌指标卡，也不在设置页顶部放带并排胶囊按钮的操作仪表盘卡（新建、同步等页面动作统一收进顶栏 `DsTopBarIconButton` / `DsTopBarActionCapsule`）。`DsStatusHeroCard` 自动向下透传 `LocalSurfaceLevel.next()`，`DsMetricTileRow` / `DsMetricTile` 默认取 `dsGroupedCardColor()` 随层级自动分层，并支持 `valueFirst = true` 切换 FlClash 风格「数字先行」2×2 指标网格。
- **设置页动作位置固定**：设置行仅显示影响操作的副标题，普通入口不重复画箭头。整页只允许两类可点入口——整行设置项（左图标、右 chevron）与顶栏图标；服务类动作（检查更新、重启、安装、测试连接）做成设置行，状态写进副标题，不再在卡片内堆并排或孤立胶囊按钮。
- **危险操作走 `DsDangerRow`**：警告图标 + 错误色文字，独立置于页面或卡片末尾，点击进 `DsConfirmDialog` 二次确认；不用整宽红色按钮。
- **对象卡**统一用 `DsObjectCard`：名称（≤2 行）、真实状态 `meta`（≤2 行）、至多 1 个开关、1 个 `⋯` 菜单（内置 `DsAnchoredPopup`）；编辑、测试、删除等动作只进菜单，卡内不放并排按钮。
- **不设刷新按钮**：页面进入、连接恢复时自动加载；失败时在错误提示处给「重试」。需要手动刷新时用下拉刷新或顶栏隐式同步，不在卡片内放显式刷新按钮。
- **按钮与胶囊预算（双色调与宿主页阶自适应）**：一屏最多一个实色主操作；用 `DsButton`（`PRIMARY` / `SECONDARY` / `OUTLINE` / `TEXT` / `DANGER`，`STANDARD` / `COMPACT`）表达层级。`PRIMARY` 走唯一主强调色（`dsHighContrastFill()` / `dsOnHighContrastFill()`，深冷饱和色系按 `prefersWhiteOnAccent` 强制纯白字保 `≥4.5:1`）；`SECONDARY` / `OUTLINE` / `TEXT` 与禁用底色走中性色调填充 `dsTonalActionFill(dsCurrentSurfaceColor(), onSurface)`，随 `LocalSurfaceLevel` 自动适配当前宿主容器（不与主强调色竞争）；禁用态前景由 `dsDisabledActionForeground` 阶梯柔化并保证 `≥3.0:1` 可读与黑白极性。仅同级辅助操作可用 `DsJoinedActionPair` / `DsActionPair` / `DsActionGroup`，各项保留独立语义及回调；重要和危险操作独立，窄屏允许改为纵向。
- **输入框统一标准（无框凹槽与分组表单行）**：彻底弃用四边描边方框与聚焦外发光 Halo。
  - **分组内的短字段**（端口、超时、数量等）：用 `DsFormGroup` + `DsFormFieldRow`，左标签、右输入、可选单位；末行和单行仍保留短输入线，聚焦和校验沿用原有缩进强调线。
  - **服务器地址、完整 URL、API Key、独立表单字段和多行文本**：使用 `DsTextField` / `DsPasswordField` / `DsStateTextField` 的实底圆角凹槽；普通聚焦保留光标，不加下划线，报错仍保留语义线、底色和提示。搜索、聊天输入和终端继续用各自的公共控件。
  - **统一玻璃搜索栏（`DsSearchField` / `DsCollapsibleSearchBar` / `DsJellySearchBarHost`）与内嵌操作胶囊（`DsActionSearchField`）**：所有常规搜索共用同一套 `46.dp` 起的圆角玻璃胶囊（`DsTactilePreset.CARD` 弹性外壳与局部柔光；文本、光标、选区和按钮热区不位移，键盘焦点保留焦点环）。仓库查找、市场添加、快捷添加模型 ID 等「单行输入 + 主操作」场景统一使用 `DsActionSearchField`（`46.dp` 单胶囊内嵌 `34.dp` 同心主色圆形提交按钮，输入非空或加载中时弹出，加载态显示 3 柱块扫描 `DsActivityIndicator`），不再在输入框外侧并排摆笨重药丸按钮。
    - 仅当 `floating = true` 且位于独立采样层时采样实时背景（`dsMaterialBackdrop`）；内嵌或无采样层时走 `dsInsetMaterialSurface` / `dsSurfaceInnerRim`，绝不递归采样自身。
    - 顶栏横向空间紧张时使用 `DsCollapsibleSearchBar`；JELLY 动效开启时自动切换为 `DsJellySearchBarHost` 单胶囊 Container Transform（常规动效走 `AppMotion.Transitions.searchBarSwitch`）。
    - **IDE / 日志微工具栏搜索（`DsCompactSearchField`）**：严格限定于 `36.dp` 密集工具栏，不用于常规页面。
- **分段选择（`DsSlidingSelector` / `DsAdaptiveSlidingSelector`）**：优先用 `DsAdaptiveSlidingSelector`（按实测文本宽度在等宽拖拽与自然宽横滑间自动切换），支持 `Compact` / `Standard` 尺寸、`Surface` / `HighContrast` / `Soft` 三种结构样式，以及跟随外观主题设置的 `SlidingSelectorColorStyle` 三档配色（默认 `ACCENT_TINT` 主题点缀、`ACCENT_FILL` 主题反差、`NEUTRAL` 柔白浮起）；静止态带柔和微阴影，液态档按压或拖拽选中块时通过 `DsSlidingPillGlassOverlay`（绘制期零重组）平滑浮起为实时折射胶囊，静止态旁路着色器；等待后端时不移动布局，失败回到已确认项。大字体增高，不裁字。
- **单选控件三场景铁律（全端统一，与 `governance.md` 完全一致）**：
  - **2–5 项设置枚举单选**：统一使用锚定弹出菜单行 **`DsOptionRow`**（整行触发 `DsAnchoredPopup`，右侧显示当前值和下箭头），默认只写标题，影响选择的短信息可用副标题；解释性说明统一下沉到卡片外 `DsSectionFooter` / `SettingsSection(footer = ...)`；涉及高风险切换时在回调中接入 `DsConfirmDialog` 守卫。
  - **2–3 项平级视图/Tab 切换或 2 项面板模式头**：使用滑块分段选择器 **`DsAdaptiveSlidingSelector`**（如页面顶部 Tab、筛选器、或「跟随系统 / 自定义」类 2 项面板模式头），禁止把多个设置枚举堆叠成一排排滑块。
  - **≥6 项 / 分组 / 带副标题或需搜索的单选**（如语音音色、回滚缓冲、执行器、备份历史、模型预设、动态分页等）：统一使用 **`DsSelectionSheet`**（条目 `≥10` 时自动开启 `DsSearchField` 搜索栏）；已有锚点轻列表可复用 `DsAnchoredChoiceRow` / `DsAnchoredChoiceMenu`。
  - **严禁事项**：禁止用折叠手风琴包裹单选（如已移除的 `ChatExpandableSelectorRow`）、禁止用整页手写 `DsRadioButton` / `DsSelectionCheck` 列表或卡片内横排 `FlowRow` 预设 Chip（`DsPresetChip`）承接常规单选或预设套用、禁止将多选项拆成两排堆叠滑块。`DsSelectionCheck` 仅限多选或带多列复杂元数据的专用列表，`DsRadioButton` 仅限对话内 Agent 问答表单。
- **浮层及普通列表单选状态**：`DsActionItem` / `DsChoiceRow` 用尾部勾选标记当前项，已选与未选行使用相同底色和文字样式；工作区（包括无工作区、云端）同样使用该规则，不额外加选中底色。终端标签切换等需要持续高亮的对象导航场景显式启用 `showSelectedFill`；分段选择器、开关、多选复选框以及按压/跟手反馈遵循各自标准。
- **分类与多维筛选统一标准（36dp 体系 + 正文上方单层上限）**：
  - **2–3 项互斥主视图 / 作用域切换**（如「已安装 / 发现」、各 Agent 视图、文件搜索范围）：使用 `DsAdaptiveSlidingSelector`（顶栏用 `DsTopBarSelector`），禁止横滑或叠第二排分段器。
  - **4+ 项平级分类横滑**（如市场分类、镜头标签、模型能力过滤）：统一使用 **`DsCategoryStrip`**（固定 `36.dp` 高度、无描边 `dsGroupedCardColor()` 中性底、仅选中项用实色 `primary`；超宽时右侧自动出现 `24.dp` 边缘渐隐与 `36.dp` 圆形 `⌄` 溢出按钮，点开 7.5 行限高 `DsAnchoredPopup`），严禁各业务页手写私有 `TagFilterChip` 或堆叠 `FlowRow` 胶囊墙。
  - **多维条件 / 状态 / 排序筛选**：移动端统一收口为 **`DsFilterPickerButton`**（`36.dp` 中性全圆角胶囊 `PILL`，或在轻量内联 Tab 行尾用 `BARE` 裸锚点，显示当前值 + 等宽计数 + 下拉箭头，原地弹出 `DsAnchoredPopup` / `DsNestedPopupContent`）。
  - **正文上方单层排版上限**：搜索优先收进顶栏 `DsCollapsibleSearchBar` / `DsJellySearchBarHost`（不常驻吃掉一行高度）；正文顶部最多保留 **1 层**分类或筛选条，严禁将主分段器、搜索框、分类横滑条、筛选行三四层竖向叠罗汉。
- **预设与快捷套用**：设置页与表单内的服务预设/模板套用统一收口为 `DsOptionRow`（弹出预设菜单；带色点或图标预览的枚举可传 `optionLeading` 槽位），不在表单卡片内插一排小胶囊按钮；`DsPresetChip` 不再用于列表分类筛选。共享技能与共享 MCP 的目标分配使用设置行和开关。
- 确认弹窗取消在左、确认在右，危险用对应语义色；选中项不用「当前」字样。密码默认隐藏；数字输入选对键盘，不替代校验。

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

- **顶栏合并动作胶囊（`DsTopBarActionCapsule`）**：顶栏一侧有 2–3 个同级高频图标动作（如新建 `+` 与同步/设置、搜索与更多）时，优先合进同一个 `40.dp` 玻璃胶囊；各槽位保留独立热区、无障碍标签与按压反馈，低频或破坏性动作收进溢出菜单。
- 整行可多选并有可读的复选语义；多选时以勾选替代对象菜单。实机查点击/长按冲突、键盘与系统栏避让。

### 文件路径与限定滚轮

- **文件浏览器路径胶囊**：顶栏显示当前目录和展开箭头。展开后从当前目录向根目录纵向排列，使用圆点和连线表示层级，点祖先目录直接跳转。菜单同时提供复制目录路径和位置入口。
- `DsNumberPicker` 只用于有限整数选择（当前为本地自动化每日的小时、分钟），保留现有数字输入用于其他场景。滚动收定后再保存，支持系统无障碍范围调整、方向键和减弱动效；不改变调度时区。

### 标签页与快捷工具栏（已确认）

对象标签用中性选中块，不用彩色底线；溢出可横滑，当前标签保持可见。切换和关闭独立，不破坏未保存状态、终端会话和关闭确认。工具栏用公共图标和对象菜单，空间不够先收低频动作。固定同级视图仍用 `DsAdaptiveSlidingSelector`。

### 滚动条与拖拽排序（已确认）

滚动条按真实滚动位置显示；无需滚动则不画，减少动效直接显隐。排序复用公共手柄和列表动效，保留稳定 key、取消恢复、顺序持久化和无障碍排序。聊天定位、IDE、终端和媒体保留专用手势。

## 操作浮层与底部操作面板

严格遵循[信息层级与容器路由标准（L0–L5）](governance.md#信息层级与容器路由标准l0l5-硬门槛全端唯一标准)，按**「最小容器原则 + 量化门槛」**选型，禁止跨级混用或无序叠卡：

- **能就地放进页面合理位置，就不单独弹窗**：信息量极少且与当前视图直接相关的内容，优先内联展示在页面或所属区块中，不为 1 句话说明或 2 项操作硬套半屏或独立弹窗。
- **0–1 字段 vs ≥2 字段红线**：`DsConfirmDialog` / `DsInputDialog` 仅承接确认、警示或 **≤1 个输入字段**的轻输入；只要涉及 **≥2 个字段**或混合表单控件，一律进底部 Sheet，禁止往确认框里塞表单。 单字段弹窗的输入标签与弹窗标题完全重复时，用 `showFieldLabel = false` 隐藏视觉标签，仍保留实际输入节点的无障碍标签。
- **禁止给少量信息硬撑半屏，且 Sheet 内至多单层卡片**：`DsBottomSheet` 默认开启键盘避让并使用画布底色 `dsSheetContainerColor()`；底层 `DsSnapBottomSheet` 在幂等 `DsElevatedSurfaceTheme`（防深色嵌套二次抬亮）内将 `LocalSurfaceLevel` 重置为 `DsSurfaceLevel.Page`，使半屏内的 `DsSheetCardGroup`（`dsSheetCardColor()` 统一委托 `dsGroupedCardColor()`）、`DsSettingsGroup`、`DsFormGroup`、`DsMetricTileRow` 与普通页共用同一套自动分层逻辑。停驻高度由公共组件按内容决定，高度必须贴合内容；长列表可用 `Modifier.dsSheetHeightCap(fraction)` 限高而不拉长短内容。信息、列表与表单类半屏遵循 FlClash / iOS「画布底 Sheet + 单层内容卡」层级，**严禁在分组卡内部再套第二层圆角卡片**；纯平面轻量动作/选择半屏则直接复用 `DsSheetActionRow`、`DsSheetDivider` 与 `DsSheetFooterNote`。`DsBottomSheet` / `SettingsSheet` / `DsContentSheet` 共用 `DsSnapBottomSheet` 动画；内容需要主动触发动画关闭时使用 `DsSnapBottomSheet` 的关闭回调。不再新增 `SettingsFormDialog`。
- **Sheet 内部翻页 vs 叠第二张卡**：同一任务的步骤钻取在卡内使用 `DsMorphingContent` 平滑切换（不叠卡）；仅当从详情卡发起独立模态编辑任务时，允许最多叠加第 2 张 Sheet（深度上限 2 层），严禁 Material3 无序套娃叠 3+ 张 Sheet。
- 页面级半屏给 `DsBottomSheet` 传入 `title`，顶部固定显示 `DsSheetHeader`。可关闭时默认显示左侧关闭按钮，沿用整卡退场动画。已有返回、取消或标识的页面用 `leading` 接管左侧；编辑/排序确认型半屏直接传 `onConfirm`（及 `confirmEnabled`）自动在右侧渲染对称圆形 `✓` 按钮，多操作半屏通过 `headerActions` 放入 `DsTopBarCapsuleSurface` 连体胶囊。正文按需直接放列表、表单、图表或日志，无需再套卡；半屏内的平面动作/选择列表统一复用 `DsSheetActionRow`、`DsSheetDivider` 与 `DsSheetFooterNote`（单点维护行高、图标槽、间距、分隔线缩进与底部说明，禁止各业务页手写重复行或嵌套小卡）。可选 `footer` 固定在正文下方。轻提示仍用 `DsBottomNoticeCard`。
- 普通纵向正文用 `DsSheetScrollColumn`，仅在仍有隐藏内容的一侧复用 `dsEdgeMaterial`，关闭模糊时保留渐隐；手柄与固定操作区在滚动区外。分段切换的摘要与明细共用 `DsSegmentedContent`。浮层显隐与父容器布局解耦时用 `DsOverlayVisibility`。
- `DsSectionHeader` / `DsSheetHeader` 的标题文本标注读屏标题语义；副标题与独立操作保持原焦点。所有可关闭底部 Sheet 通过 `LocalDsSheetDismiss` 在 `DsSheetHeader` 左上角统一提供 `×` 关闭按钮（二级子页可覆写为 `←` 返回），标题栏与正文统一对齐 `screenHorizontal`（`16dp`）左右留白并保持 `md`（`12dp`）顶栏与正文间距；多字说明文案不塞进顶栏副标题，统一放进正文卡片下方的 `DsSectionFooter`。
- **可上拉展开的底部详情**：像 Token 统计详情这样先短览、再上拉看更多的面板，由公共入口统一接入 [`DsSnapBottomSheet`](../../core-designsystem/src/main/kotlin/com/agclio/ui/designsystem/DsSnapBottomSheet.kt)。内容够长时先以留边浮卡打开，上拉后过渡到贴边展开档；短内容按自身高度展示。业务页传入内容和关闭回调，档位、留边与动画手感由公共组件统一管理。

| 层级与容器形态 | 触发硬门槛 | 公共入口与典型场景 |
| --- | --- | --- |
| **L0 页面内联卡片 / 轻折叠** | 开关、2–3 项平级视图/Tab 或 2 项面板模式头滑块、≤5 行条件预览或单层轻展开 | `DsGroupedCard` / `DsAdaptiveSlidingSelector` / `DsSectionFooter` / `DsHintBanner` / `DsExpandableContent`（仅 1 层）：状态摘要、行内提示、条件字段 |
| **L1 锚定浮层卡片** | 2–5 项设置枚举单选、明确锚点的行/顶栏动作菜单或二级子菜单（无文本输入） | `DsOptionRow` / `DsAnchoredChoiceMenu` / `DsAnchoredPopup` / `DsButtonAnchoredPopup`（配 `dsReportButtonAnchor`）/ `DsFloatingPopover` / `DsNestedPopupContent` |
| **L2 居中确认 / 单值弹窗** | 不可逆确认、纯告知决策、或 **≤1 个输入字段** | `DsConfirmDialog` / `DsInputDialog`（底层壳 `DsModalDialog` 仅限居中轻模态，禁止拉成 80%+ 搜索/编辑页）：删除确认、重命名、单密码/URL 输入 |
| **L3 底部自适应 / 表单 Sheet** | **≥2 个字段**表单、≥6 项/分组/需搜索单选、无锚点详情、筛选/对象选择面板 | `DsSnapBottomSheet`（优先）/ `DsBottomSheet` / `SettingsSheet` / `DsSelectionSheet` / `DsContentSheet`：多字段配置表单、用量详情、文件详情、轨迹账本、引用历史对话 |
| **L4 半屏卡续接** | 卡内钻取子步骤（同卡翻页）vs 卡内发起独立编辑（上限 2 层） | 同卡翻页：`DsMorphingContent`；独立编辑任务：最多叠第 2 张 Sheet（须写 `// ui-native:` 说明） |
| **L5 二级全屏页** | 多分组设置、复杂搜索过滤、全屏编辑器、Diff/代码/PTY | `SettingsSubPage` / `DsSettingsSubPage` / `DsFullScreenDialog` |

### 设置页 5 槽位统一法（已确认）

设置二级页统一按 **5 个固定槽位**归口，按需选用、顺位不变，杜绝同类按钮在卡片内并排堆砌：

| 槽位 | 职责 | 公共控件与按钮预算 |
| --- | --- | --- |
| **1 · 状态区** | 顶部对象状态与核心开关 | `AgentSettingsStatusHeader` / `DsStatusHeroCard` / `DsObjectCard`：名称、真实状态、至多 1 个开关 + 1 个 `⋯` 菜单；**仅在未安装 / 未登录 / 空态**时允许放 1 个整宽 `DsButton(PRIMARY)`；新建/同步等常规操作上移至顶栏胶囊，不在顶部卡片里堆并排按钮 |
| **2 · 操作与配置区** | 服务控制、依赖安装、跳转与诊断入口 | `SettingsSection` / `DsSettingsGroup` + 整行 `DsSettingsRow` / `DsOptionRow` / `DsExpandableSettingsRow`；对象卡内禁止并排堆胶囊，次要动作进 `⋯` 菜单，说明文案落 `SettingsSection(footer = ...)` |
| **3 · 表单输入区** | 多字段配置、JSON/规则编辑与高级参数 | 默认收进 `AgentSettingsDetails`、`DsTopBarExpandCard` 或 `SettingsSheet`，底部至多 1 组 `DsActionPair`（次操作在左、主操作在右） |
| **4 · 日志与诊断区** | 服务日志、安装输出与诊断详情 | 默认折叠在 `AgentSettingsDetails` + `DsLogPanel` / `DsTextLogPanel` 内按需展开，不直接裸铺在页面底部 |
| **5 · 危险操作区** | 退出登录、卸载移除、清空数据 | 独立 `DsDangerRow` 锚定在页面最底部，点击进 `DsConfirmDialog` 二次确认 |

- **设置页统一容器收口（`SettingsDesign.kt` & `DsSettingsLayout.kt`）**：所有设置二级页走 `SettingsSubPage` 或 `DsSettingsSubPage`（悬浮顶栏穿透滚动 + `LocalPageHeaderHeight` 统一间距），一次性支线任务与多字段表单统一走 `SettingsSheet` / `DsSnapBottomSheet`（不再新增命名混淆的 `SettingsFormDialog` 包装）；禁止新增已废弃的 `DsContentDialog`。
- **保留就地锚定浮层**：明确按钮触发且一张小卡片即可完成的交互紧贴锚点弹出（行尾/顶部用 `DsAnchoredPopup`，底部输入区贴触发器上沿用 `DsButtonAnchoredPopup`），二级子菜单原地复用 `DsNestedPopupContent` + `DsPopupBackHeader` 或 `DsAnchoredChoiceMenu`（`DsChoiceMenuOption.children`）。
- **锚点归属**：普通锚定浮层点击空白即按现有动效收回，外侧关闭与键盘焦点独立；原页面离开、锚点卸载或所属会话失效时立即卸载对应浮层，不得跨页面或后台置顶。长按滑选仍由原手势持有期间控制。
- **收紧居中弹窗**：禁止用居中弹窗承接多字段表单、信息/状态/详情/列表展示；无就地锚点的按需信息卡改用底部自适应短 Sheet，靠下拉或遮罩关闭，**不设多余的「关闭」按钮**。
- **单选弹窗边界**：2–5 项设置枚举走 `DsOptionRow`；2–3 项平级视图/Tab 或 2 项面板模式头走 `DsAdaptiveSlidingSelector`；≥6 项、分组、带副标题或需搜索的单选走 `DsSelectionSheet`（`≥10` 项自动带搜索栏）。
- 工作区菜单复用 `ProjectPickerContent`，先显示已有项目；多个添加入口走同一浮层内的子菜单。复杂编辑和多步任务用独立页面；过渡、预测返回及 Tooltip 见[交互与动效](motion.md)。
