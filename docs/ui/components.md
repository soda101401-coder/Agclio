# 公共控件与场景组合

[UI 标准索引](../ui-design-system-v1.md) · [材质](material.md) · [尺寸](geometry.md) · [动效](motion.md)

## 基础控件 V1（设计定稿）

| 用途 | 公共入口 |
| --- | --- |
| 设置与导航 | `DsSettingsGroup`、`DsSettingsRow`、`DsGroupedListRow`、`DsSectionHeader` |
| 连续配置与预览 | `DsGroupedCard`、`DsKeyValueCard`、`DsInsetBlock` |
| 状态摘要与指标卡 | `DsStatusHeroCard`、`DsMetricTileRow`、`DsUsageMeter` |
| 普通、多行、搜索、密码、分组表单行 | `DsTextField`、`DsStateTextField`、`DsSearchField`、`DsCollapsibleSearchBar`、`DsPasswordField`、`DsFormGroup`、`DsFormFieldRow`、`DsPasswordFormFieldRow` |
| 开关、复选、单选、数值 | `DsSwitch`、`DsCheckbox`、`DsRadioButton`、`DsSlider` |
| 少量就地选择 / 同级切换 | `DsAnchoredChoiceRow` / `DsSlidingSelector` |

- **整卡分组 + 内缩分隔线规范**：`DsSettingsGroup`、`DsGroupedCard` 与 `DsGroupedListRow` 统一使用单张无描边整卡（`cardGroup = 22dp` 外圆角、`border = null`），相邻行之间取消旧版 2dp 拆散缝隙，改用 `DsInsetDivider`（左缩进对齐文字起线）分隔；`LazyColumn` 列表中的 `DsGroupedListRow` 使用 0dp 行间距与 0dp 内圆角无缝拼合成整卡。
- **状态摘要与 KPI 卡片**：仅在具备真实运行状态、配额或存储指标的中心页（如 Runtime & Linux、Codex Home、DSH Home、Project Checkpoints）顶部使用 `DsStatusHeroCard` + `DsMetricTileRow` + `DsUsageMeter`，严格绑定已有真实状态与主题令牌，不引入硬编码色值，也不在纯配置菜单页堆砌指标卡。
- 设置行仅显示影响操作的副标题，普通入口不重复画箭头。对象卡片展示真实状态；次要操作进对象菜单，多字段编辑用内容弹窗，删除/卸载用确认弹窗。
- **设置页动作位置固定**：整页只允许两种可点元素——整行设置项（左图标、右 chevron）与顶栏图标；服务类动作（检查更新、重启、安装）做成设置行，状态写进副标题，不再堆整宽胶囊。
- **危险操作走 `DsDangerRow`**：警告图标 + 错误色文字 + 「需确认」，放在页面或卡片末尾，点击进确认弹窗；不用整宽红色按钮。
- **对象卡**统一用 `DsObjectCard`：名称（≤2 行）、真实状态（≤2 行）、至多一个开关、一个 `⋯` 菜单；编辑、测试、删除等动作只进菜单，卡内不放并排按钮。危险操作单独用 `DsDangerRow` 放在页面末尾。
- **不设刷新按钮**：页面进入、连接恢复时自动加载；失败时在错误提示处给「重试」。需要手动刷新时用下拉刷新，不在工具栏放刷新按钮。
- **胶囊预算**：一屏最多一个实色主操作；刷新、检查更新这类辅助动作改用 `DsIconButton` 或对象菜单，不要并排堆多个胶囊。导航用行 + chevron，不用胶囊代替列表。
- 用 `DsButton` 表达主要、次要、轻量、危险；默认实色，不用描边作为层级。仅同级辅助操作可用 `DsJoinedActionPair`，各项保留独立语义及回调；重要和危险操作独立，窄屏允许改为纵向。
- **输入框统一标准（无框横线规范）**：彻底弃用四边描边方框与聚焦外发光 Halo。
  - **多字段紧凑/数值/凭据表单**（名称、URL、端口、超时、数量、API Key 等）：统一收进 `DsFormGroup` + `DsFormFieldRow` / `DsPasswordFormFieldRow`（左标签 + 右输入 + 内缩细横线分隔），聚焦时只靠柔和行底提亮与清晰光标反馈，压缩纵向高度避免弹键盘顶撞顶栏；
  - **独立单行与多行文本输入**（`DsTextField` / `DsPasswordField` / `DsStateTextField`）：单行采用无框透明底 + 底部细横线（聚焦/报错时横线提亮加粗），多行采用无框柔和底槽 + 底部横线。
  - **统一搜索栏规范（`DsSearchField` / `DsCollapsibleSearchBar`）**：所有常规搜索统一使用 `46.dp` 胶囊高度的 `DsSearchField`（触控聚焦仅轻提填充、不画白色描边，仅键盘焦点显示焦点环；不再使用 `DsTextField` 充当搜索栏，`DsPillSearchField` 仅保留兼容委托）：
    - **内嵌实色胶囊（默认 `floating = false`）**：用于抽屉、弹窗、设置页与列表顶部，无边框柔和实色底（画布上默认 `dsGroupedCardColor()`，卡片/弹窗内可传 `containerColor = dsGroupedCanvasColor()` 保持层次）；
    - **悬浮玻璃胶囊（`floating = true`）**：用于盖在滚动内容之上的悬浮顶栏（如文件管理器、文本阅读器），走 `DsMaterial` 悬浮玻璃材质（`dsMaterialBackdrop` + `dsMaterialCardColor` + `dsSubtleSpecularHighlight` + `dsFloatingControlElevation`），无底层采样源时平滑回退为实色；
    - **紧凑顶栏折叠搜索（`DsCollapsibleSearchBar`）**：当标题栏/工具栏横向空间紧张、放不下整宽胶囊时使用，默认折叠为圆形搜索触发按钮，点击后按 `AppMotion.Transitions.searchBarSwitch` 展开为完整 `DsSearchField`；
    - **IDE / 日志微工具栏搜索（`DsCompactSearchField`）**：严格限定于 `36.dp` 密集 IDE 编辑器查找栏或日志工具栏，不用于常规页面。
- 确认弹窗取消在左、确认在右，危险用对应语义色。保持真实范围、后果、关闭、返回、IME 和提交；业务负责校验。密码默认隐藏；数字输入选对键盘，不替代校验。
- 设置列表选中使用公共无框勾号、不用「当前」字样；表单问答可用单选圆框。分段选择用紧凑或标准变体，选中块保持实色；等待后端时不移动原有布局，失败回到已确认项。大字体增高，不裁字。

## 顶栏、列表与多选

| 用途 | 公共入口 |
| --- | --- |
| 二级顶栏及滚动联动 | `DsTopBar`，宿主持有滚动和 Insets |
| 顶栏单动作 | `DsTopBarIconButton`（导航与单独的复制、关闭等动作共用悬浮材质和触控区；卡内图标仍用 `DsIconButton`） |
| 顶栏双项切换 | `DsTopBarSelector`（图解/代码、代码/预览、阅读/源码等。按可用宽度等分，超宽标签滚动；只有轨道用悬浮材质，指示块跟随胶囊配色） |
| 顶栏合并双/多动作胶囊 | `DsTopBarActionCapsule`（单个 40dp 玻璃胶囊内置 2–3 个同级图标动作） |
| 对象列表 / 文件树 | `DsObjectRow` / `DsCompactRow`，使用稳定 key |
| 多选 | `DsObjectRow.selectionMode` + `DsSelectionToolbar`；业务持有选中 ID |
| 对象菜单、图标、分隔线 | `DsAnchoredPopup` / `DsActionItem`；见[图标](icons.md)和[结构](geometry.md) |

- **顶栏合并动作胶囊（`DsTopBarActionCapsule`）**：当顶栏一侧有 2–3 个同级高频图标动作（如新建 `+` 与设置 `⚙`、搜索与更多）时，优先合进同一个 `40dp` 玻璃胶囊，不必为每个图标单独拆成多个独立胶囊；各槽位保留独立热区、无障碍标签与指尖按压反馈，低频或破坏性动作仍收进溢出菜单。
- 整行可多选，并有可读的复选语义；多选时以勾选替代对象菜单。低频操作继续收进菜单。实机查点击/长按冲突、键盘和系统栏避让。

### 标签页与快捷工具栏（已确认）

对象标签用中性选中块，不用彩色底线；溢出可横滑，当前标签保持可见。切换和关闭独立，不破坏未保存状态、终端会话和关闭确认。工具栏用公共图标和对象菜单，空间不够先收低频动作。固定同级视图仍用滑动选择器。

### 滚动条与拖拽排序（已确认）

滚动条按真实滚动位置显示；无需滚动则不画，减少动效直接显隐。排序复用公共手柄和列表动效，保留稳定 key、取消恢复、顺序持久化和无障碍排序。聊天定位、IDE、终端和媒体保留专用手势。

## 操作浮层与底部操作面板

按**「最小容器原则 + 触发锚点 × 信息层级」**选型，不叠同类浮层：

- **能就地放进页面合理位置，就不单独弹窗**：信息量极少且与当前视图直接相关的内容（如 1–2 行状态、简短摘要、轻量卡片），优先直接内联展示在页面或所属区块中，不要为了几行字硬套半屏或独立弹窗。
- **禁止给少量信息硬撑半屏**：`DsBottomSheet` 默认高度必须贴合内容（`skipPartiallyExpanded = true` / wrap-content），绝不允许只有几行内容却撑出大片空白半屏。
- 普通纵向正文用 `DsSheetScrollColumn`，仅在仍有隐藏内容的一侧复用 `dsEdgeMaterial`，关闭模糊时保留渐隐。手柄与固定操作区在滚动区外；已有独立列表或专用滚动器不再套一层。分段切换的摘要与明细共用 `DsSegmentedContent`，保持原有折叠动效。

| 容器形态 | 适用条件（锚点 × 信息层级） | 公共入口与典型场景 |
| --- | --- | --- |
| **页面内联卡片 / 区块** | **信息极少且常驻相关**，可直接放在页面合理位置，无需额外点击弹窗 | `DsGroupedCard` / `DsHintBanner` / 副标题：状态摘要、内嵌多 Agent 卡、行内提示 |
| **锚定浮层卡片** | **有明确触发按钮锚点** + 轻层级（少量短动作、快捷切换或打字补全，无需大面积阅读） | `DsAnchoredPopup` / `DsAnchoredChoiceMenu` / `DsFloatingPopover`：行尾 `⋮` 菜单、输入区快捷面板（模型/附件/工作区/清单）、`/` 斜杠命令 |
| **底部自适应短 Sheet** | **无就地锚点**，信息量中等（需按需展开看全一段正文/状态并附 2~3 个操作），高度贴合内容 | `DsBottomSheet(skipPartiallyExpanded = true)`：当前目标、用量详情、文件详情、思考强度、项目上下文、预设选择 |
| **底部半屏 / 大屏 Sheet** | **信息层级重**，确实需要搜索、长列表滚动、多分区或独立浏览任务 | `DsBottomSheet` / `DsContentSheet`：引用历史对话、轨迹账本、会话统计、后台终端列表、变更审阅 |
| **居中确认弹窗** | **强打断的不可逆确认**或极短表单输入，需要用户停下来明确点「取消 / 确认」 | `DsConfirmDialog`：删除对话、卸载组件、终止终端、清空数据 |

### 设置页 5 槽位统一法（已确认）

设置二级页的内容形态差异很大（有的带表单、有的带日志、有的带远程诊断），统一按 **5 个固定槽位**归口，按需选用、顺位不变，杜绝同类按钮在卡片内并排堆砌：

| 槽位 | 职责 | 公共控件与按钮预算 |
| --- | --- | --- |
| **1 · 状态区** | 顶部对象状态与核心开关 | `AgentSettingsStatusHeader` / `DsObjectCard`：名称、真实状态、至多 1 个开关 + 1 个 `⋯` 菜单；**仅在未安装 / 未登录 / 空态**时允许放 1 个整宽 `DsButton(PRIMARY)` |
| **2 · 操作与配置区** | 服务控制、依赖安装、跳转与诊断入口 | `SettingsSection` / `DsSettingsGroup` + 整行 `AgentSettingAction` / `DsSettingsRow`；对象卡内禁止并排堆胶囊，次要动作进 `⋯` 菜单 |
| **3 · 表单输入区** | 多字段配置、JSON/规则编辑与高级参数 | 默认收进 `AgentSettingsDetails` 或 `SettingsSheet`，底部至多 1 组 `DsActionPair`（次操作在左、主操作在右） |
| **4 · 日志与诊断区** | 服务日志、安装输出与诊断详情 | 默认折叠在 `AgentSettingsDetails` 内按需展开，不直接裸铺在页面底部 |
| **5 · 危险操作区** | 退出登录、卸载移除、清空数据 | 独立 `DsDangerRow` 锚定在页面最底部，点击后进 `DsConfirmDialog` 二次确认 |

- **设置页统一容器收口（`SettingsDesign.kt`）**：所有设置二级页走 `SettingsSubPage`（悬浮顶栏穿透滚动 + 统一间距），搜索/单选列表直接喂数据给 `SettingsPickerSubPage<T>`，一次性支线任务与短表单统一走 `SettingsSheet`（`SettingsFormDialog` 已收口至 `SettingsSheet`）；业务页不再手写 `DsContentDialog` 或重复布局壳。
- **保留就地锚定浮层**：只要交互由明确按钮触发且一张小卡片即可完成（如行尾 `⋮` 菜单、输入区快捷切换），紧贴锚点原地弹出，不强行改半屏。
- **收紧居中内容弹窗**：禁止再用居中 `DsContentDialog` 承接信息/状态/详情/列表展示；无就地锚点的按需信息卡改用底部自适应短 `DsBottomSheet`，内容完整折行不截断，靠下拉或遮罩关闭，**不设多余的高对比「关闭」按钮**。
- **少量短选项（版本、模式、语言等）统一用 `DsAnchoredChoiceMenu`**：锚定在触发它的那一行，自带选中勾、加载/失败/空态；选项多、文字长或需要搜索时改用 `DsBottomSheet` / `DsContentSheet` + `DsSearchField`。
- 工作区菜单复用 `ProjectPickerContent`，先显示已有项目；多个添加入口走同一浮层内的子菜单。仅显示调用方支持的动作。
- 复杂编辑和多步任务用独立页面。标题、滚动正文和必要操作各居其位；锚点、返回、退出回调与 IME 一起验收；过渡、预测返回及 Tooltip 见[交互与动效](motion.md)。
