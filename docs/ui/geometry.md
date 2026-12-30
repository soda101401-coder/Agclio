# 结构与排版

[UI 标准索引](../ui-design-system-v1.md)

## 全局设计令牌与布局

边距、圆角、字号、线宽、阴影、透明度与组件尺寸只从 `AgclioDesign`（`DesignTokens.kt`）、`ThemeTokens` 及 `MaterialTheme` 读取，不复制数值。

- **核心尺寸**：触控区下限 `touchTarget = 48dp`，行高按下表区分场景，顶栏圆钮 `topBarCircleButton = 44dp`，主胶囊按钮 `primaryPillHeight = 40dp`。
- **硬件窗口圆角**：全屏预测返回等页面级裁切通过 `ProvideDevicePageShape` / `rememberDevicePageShape`（`DevicePageShape.kt`）读取设备物理圆角（RTL 安全的 `AbsoluteRoundedCornerShape`），无硬件圆角时回退至 `AgclioDesign.radii.sheet`。
- **排版与 Insets**：窄屏和大字体按实测宽度换行或改排，不缩字；Insets 由容器统一处理，终端与编辑器保留专用排版。新增或重构列表/卡片页优先通过 `dsListInsets()`（`DsListInsets.forWidth`：`<400dp` 16/16、`400..402dp` 20/16、`>402dp` 20/20）统一顶栏按钮、页面标题与分组卡片的水平对齐基准线。

## 行高与内容对齐

下表标注默认值（行高用 dp，文字行高用 sp；最小高度已包含内边距；实际高度取最小高度与「最高内容加上下内边距」较大值，分割线由组容器另画）。

| 用途与组件 | 最小高度 | 左右各 | 上下各 | 排版 |
| --- | --- | --- | --- | --- |
| 设置与操作 `DsSettingsRow` | `settingsRowMinHeight` 54dp | 16dp | 12dp | 标题最多 2 行，副标题默认最多 2 行，两者间距 2dp，尾值 1 行 |
| 设置枚举 `DsOptionRow` | 同上 | 16dp | 12dp | 标题与副标题各最多 2 行，右侧当前值 1 行，值与下箭头合计最宽 176dp |
| 简式锚点选择 `DsAnchoredChoiceRow` | 同上 | 16dp | 8dp | 标题、当前值和下箭头 |
| 菜单与选择器 `DsChoiceRow` | `touchTarget` 48dp | 12dp | 默认 8dp | 标题默认 1 行，副标题默认最多 2 行，按需使用行数和内边距参数 |
| 折叠标题 `DsDisclosureHeader` | 常规至少 54dp，紧凑默认 48dp | 常规 16dp，紧凑 8dp | 无额外内边距 | 按行内最高内容垂直居中 |
| 对象列表 `DsObjectRow` | `listRow` 56dp | 16dp | 8dp | 有 44dp 前导槽时至少 60dp |
| 紧凑列表 `DsCompactRow` | `touchTarget` 48dp | 8dp | 8dp | 前导槽 24dp |
| 分组输入 `DsFormFieldRow` | 52dp | 起始 12dp，末端有图标时 4dp，否则 12dp | 标签 10dp | 标签与输入区间距 12dp |

- `SettingsRowGroup`、`AgentSettingAction` 和 `DsPreviewChoiceGroup` 复用 `DsSettingsRow`（预览选择副标题限 1 行）。设置行与枚举行前导槽最小宽 24dp、槽后留 14dp，文字起线为 `16 + 24 + 14 = 54dp`；30dp 色块图标对应 `60dp` 起线；无前导图标从 `16dp` 起排。
- `DsSettingsRow` 与 `DsChoiceRow` 用 `rowTitle`（15.5sp / 行高 21sp）、`rowSubtitle`（13sp / 行高 18sp）；`DsOptionRow` 用 `bodyLarge`、`bodySmall`、`bodyMedium`。不强行把多行文字裁成单行。
- 操作前 `DsInlineHint` 按文字自然增高（无障碍授权组左右 16dp、上下 12dp、20dp 图标距正文 8dp，分割线从 16dp 起）；一般补充说明放组外 `DsSectionFooter`。
- 多列卡片逐行等高：参考 `DsMetricTileRow` / `DsMetricTile`（连续超椭圆 `AgclioDesign.radii.lg`，跟随 `LocalSurfaceLevel` 自动分层），外层行用 `height(IntrinsicSize.Min)`，同排卡片用 `weight(1f).fillMaxHeight()`；列间距和排间距均为 `8dp`，末排单项保留另一列空位；2×2 KPI 概览网格开启 `valueFirst = true`（大号粗体数字在上、弱化标签在下、左对齐）。

## 半屏卡片头部

- `DsSnapBottomSheet` / `DsBottomSheet` 统一使用 `DsSheetDragHandle`：横杠 `28×4dp`，顶边留 `6dp`、向下留 `2dp`（仅占 `12dp` 流式高度），水平居中；横杠以 44% 不透明度 `onSurfaceVariant` 向 `primary` 混色（深色 42%、浅色 30%），随强调色同步变化。
- `DsSheetHeader` 最小高 `44dp`，与二级页共用标题居中算法（先测左右控件，以整卡中心为基准避让）。无操作单行标题中心距卡顶 `34dp`，带 `48dp` 关闭触控区时为 `36dp`，长标题和副标题按内容增高。顶栏动作遵循三种标准语法：① 纯浏览型（左 `×` + 居中标题）；② 编辑/排序确认型（传 `onConfirm` 右侧渲染对称圆形 `✓`）；③ 多操作型（右侧 2 个高频图标收进 `DsTopBarCapsuleSurface`）。
- 横杠只负责视觉与无障碍描述，真实拖拽与关闭语义由整张半屏卡承载，不压缩至横杠命中域。

## 圆角令牌与轮廓

- 圆角只由 [`AppRadii` / `AgclioDesign.radii`](../../core-designsystem/src/main/kotlin/com/agclio/theme/DesignTokens.kt) 和 [`DsSquircleShape`](../../core-designsystem/src/main/kotlin/com/agclio/ui/designsystem/DsSquircleShape.kt) 管理：普通阶梯为 `xs/sm/md/lg/xl/xxl`；分组卡外缘 `cardGroup`、浮层菜单 `popover`、底部面板 `sheet`、居中确认 `alert`、悬浮输入栏 `composer`、独立输入凹槽 `md`，不互借半径；胶囊和圆按钮保留真正的圆形或胶囊轮廓。
- [FlClash 固定版本](https://github.com/concord-net/FlClash/tree/3bd22c49e67c1ae805a6278d102bd317435ad844) 通过 [prism_ui 固定版本](https://github.com/chen08209/prism_ui/tree/c661c8040033daac613f12e8bedae0f4d061e69f) 使用 Flutter 圆润超椭圆；Agclio 对齐其分层与连续观感，复用自身 Kotlin 曲线。
- Snap 半屏留边时用同一连续轮廓；有设备圆角时随浮起系数平滑回到贴边物理圆弧。`AppRadii.fit` 按最短边三分之一向下选阶梯；同心内嵌用 `AppRadii.concentric` 递减半径。分组相邻行接缝为方角，不额外套卡、加底色或加行间距。
- 底部提示卡 `DsBottomNoticeCard` 是共享 SnapSheet 的内容贴合单停驻形态：无拖拽把手、不空撑常规半屏的 9/16/90% 高度，内容溢出时原地升级正常半屏，边界见 [通知三级阅读](feedback.md#通知三级阅读)。

## 分组卡片几何

独立行内提示横幅 `DsHintBanner`、断连提示 `DsConnectionNotice`、表单组 `DsFormGroup` 与设置分组统一使用 `cardGroup` 连续外圆角，展开前后共用同一轮廓。

`DsSettingsGroup`、`DsGroupedCard` 与 `DsStatusHeroCard` 统一渲染为单张无描边、零投影整卡（外圆角 `AgclioDesign.radii.cardGroup`，`border = null`，`shadowElevation = 0dp`）。`LazyColumn` 场景下的 `DsGroupedListRow`（`dsGroupedRowShape`）首尾行用连续外圆角、中间行用 `0dp` 内圆角与 `0dp` 行间距无缝拼合，非末行底部附 `DsInsetDivider`。独立内容块 `DsCard` 保留 `0.75dp` 细描边。

## 分割线

| 组件 | 线宽 / 色值 | 缩进与适用场景 |
| --- | --- | --- |
| `DsInsetDivider` | `AgclioDesign.borders.hairline`（`0.75dp`），`onSurface`（深 `12%` / 浅 `9%`） | 整卡组内相邻行；右缩进 `16dp`，左缩进默认 `54dp`（`DsSettingsGroup` 默认 `16dp`，`SettingsRowGroup` 开启 `ThemeManager.filledPrefixIcons` 自动扩至 `60dp`） |
| `DsHairlineDivider` | 同上 | 独立区域分隔（不同卡片已有组间距时不再画线） |
| `DsLabeledDivider` | 居中胶囊，`widthIn(max = 260dp)` | 日期、模型切换等语义边界 |
