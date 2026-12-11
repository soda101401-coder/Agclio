# 公共控件与场景组合

[UI 标准索引](../ui-design-system-v1.md) · [材质](material.md) · [尺寸](geometry.md) · [动效](motion.md)

## 基础控件 V1（设计定稿）

| 用途 | 公共入口 |
| --- | --- |
| 设置与导航 | `DsSettingsGroup`、`DsSettingsRow`、`DsGroupedListRow`、`DsSectionHeader` |
| 连续配置与预览 | `DsGroupedCard`、`DsKeyValueCard`、`DsInsetBlock` |
| 普通、多行、搜索、密码 | `DsTextField`、`DsStateTextField`、`DsSearchField`、`DsPasswordField` |
| 开关、复选、单选、数值 | `DsSwitch`、`DsCheckbox`、`DsRadioButton`、`DsSlider` |
| 少量就地选择 / 同级切换 | `DsAnchoredChoiceRow` / `DsSlidingSelector` |

- 设置行仅显示影响操作的副标题，普通入口不重复画箭头。对象卡片展示真实状态；次要操作进对象菜单，多字段编辑用内容弹窗，删除/卸载用确认弹窗。
- **设置页动作位置固定**：整页只允许两种可点元素——整行设置项（左图标、右 chevron）与顶栏图标；服务类动作（检查更新、重启、安装）做成设置行，状态写进副标题，不再堆整宽胶囊。
- **危险操作走 `DsDangerRow`**：警告图标 + 错误色文字 + 「需确认」，放在页面或卡片末尾，点击进确认弹窗；不用整宽红色按钮。
- **对象卡**统一用 `DsObjectCard`：名称（≤2 行）、真实状态（≤2 行）、至多一个开关、一个 `⋯` 菜单；编辑、测试、删除等动作只进菜单，卡内不放并排按钮。危险操作单独用 `DsDangerRow` 放在页面末尾。
- **不设刷新按钮**：页面进入、连接恢复时自动加载；失败时在错误提示处给「重试」。需要手动刷新时用下拉刷新，不在工具栏放刷新按钮。
- **胶囊预算**：一屏最多一个实色主操作；刷新、检查更新这类辅助动作改用 `DsIconButton` 或对象菜单，不要并排堆多个胶囊。导航用行 + chevron，不用胶囊代替列表。
- 用 `DsButton` 表达主要、次要、轻量、危险；默认实色，不用描边作为层级。仅同级辅助操作可用 `DsJoinedActionPair`，各项保留独立语义及回调；重要和危险操作独立，窄屏允许改为纵向。
- 确认弹窗取消在左、确认在右，危险用对应语义色。保持真实范围、后果、关闭、返回、IME 和提交；业务负责校验。密码默认隐藏；数字输入选对键盘，不替代校验。
- 设置列表选中使用公共无框勾号、不用「当前」字样；表单问答可用单选圆框。分段选择用紧凑或标准变体，选中块保持实色；等待后端时不移动原有布局，失败回到已确认项。大字体增高，不裁字。

## 顶栏、列表与多选

| 用途 | 公共入口 |
| --- | --- |
| 二级顶栏及滚动联动 | `DsTopBar`，宿主持有滚动和 Insets |
| 对象列表 / 文件树 | `DsObjectRow` / `DsCompactRow`，使用稳定 key |
| 多选 | `DsObjectRow.selectionMode` + `DsSelectionToolbar`；业务持有选中 ID |
| 对象菜单、图标、分隔线 | `DsAnchoredPopup` / `DsActionItem`；见[图标](icons.md)和[结构](geometry.md) |

整行可多选，并有可读的复选语义；多选时以勾选替代对象菜单。低频操作继续收进菜单。实机查点击/长按冲突、键盘和系统栏避让。

### 标签页与快捷工具栏（已确认）

对象标签用中性选中块，不用彩色底线；溢出可横滑，当前标签保持可见。切换和关闭独立，不破坏未保存状态、终端会话和关闭确认。工具栏用公共图标和对象菜单，空间不够先收低频动作。固定同级视图仍用滑动选择器。

### 滚动条与拖拽排序（已确认）

滚动条按真实滚动位置显示；无需滚动则不画，减少动效直接显隐。排序复用公共手柄和列表动效，保留稳定 key、取消恢复、顺序持久化和无障碍排序。聊天定位、IDE、终端和媒体保留专用手势。

## 操作浮层与底部操作面板

按任务选择，不叠同类浮层：

- 就地选择、对象菜单：`DsAnchoredPopup` / `DsActionItem`。
- **少量短选项（版本、模式、语言等）统一用 `DsAnchoredChoiceMenu`**：锚定在触发它的那一行，自带选中勾、加载/失败/空态；不要为几个字另开页面或整页底部面板。选项多、文字长或需要搜索时改用 `DsContentSheet` + `DsSearchField`。
- 短确认或短表单：`DsConfirmDialog`；辅助详情：`DsContentDialog`。
- 长内容或复杂选择：`DsActionSheet` / `DsBottomSheet` / `DsContentSheet`；复杂编辑和多步任务用独立页面。
- 工作区菜单复用 `ProjectPickerContent`，先显示已有项目；多个添加入口走同一浮层内的子菜单。仅显示调用方支持的动作。

标题、滚动正文和必要操作各居其位；无提交不设高对比关闭按钮。锚点、返回、退出回调与 IME 一起验收；过渡、预测返回及 Tooltip 见[交互与动效](motion.md)。
