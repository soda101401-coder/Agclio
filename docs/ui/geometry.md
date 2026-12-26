# 结构与排版

[UI 标准索引](../ui-design-system-v1.md)

## 全局设计令牌与布局

边距、圆角、字号、线宽、阴影、透明度与组件尺寸只从 `AgclioDesign`（`DesignTokens.kt`）、`ThemeTokens` 及 `MaterialTheme` 读取，不复制数值。

- **核心圆角与尺寸**：分组卡 `cardGroup = 22dp`、悬浮菜单 `popover = 24dp`、底部面板与模态弹窗 `sheet = 26dp`、聊天输入栏 `composer = 28dp`、胶囊 `pill = 999dp`；触控区下限 `touchTarget = 48dp`，设置行最小高 `settingsRowMinHeight = 54dp`，列表行 `listRow = 56dp`，顶栏圆钮 `topBarCircleButton = 44dp`，主胶囊按钮 `primaryPillHeight = 40dp`。
- **硬件窗口圆角**：全屏预测返回等页面级裁切通过 `ProvideDevicePageShape` / `rememberDevicePageShape`（`DevicePageShape.kt`）读取设备物理圆角（RTL 安全的 `AbsoluteRoundedCornerShape`），无硬件圆角时回退至 `AgclioDesign.radii.sheet`（`26dp`）。
- **排版与 Insets**：窄屏和大字体按实测宽度换行或改排，不缩字；Insets 由容器统一处理，终端与编辑器保留专用排版。

## 半屏卡片头部（已确认）

- `DsSnapBottomSheet` / `DsBottomSheet` 统一使用 `DsSheetDragHandle`：公共尺寸令牌规定横杠 32×4dp，卡片顶边留 6dp，向下到头部内容留 2dp，仅占 12dp 流式布局高度；`DsSheetHeader` 保留原有 2dp 纵向内边距、标题与操作按钮。不再调用 Android Material 默认上下大留白拖拽把手。
- 横杠只负责视觉和无障碍描述，真实拖拽及关闭语义仍由整张半屏卡共同承载，不压缩至横杠命中域；标题/关闭/操作按钮触控尺寸、内容滚动区、键盘/导航栏避让及半屏停驻规则不变。

## 分组卡片几何（已确认）

`DsSettingsGroup`、`DsGroupedCard` 与 `DsStatusHeroCard` 统一渲染为单张无描边、零投影整卡（外圆角 `AgclioDesign.radii.cardGroup = 22dp`，`border = null`，`shadowElevation = 0dp`）。`LazyColumn` 场景下的 `DsGroupedListRow`（`dsGroupedRowShape`）首尾行使用 `22dp` 外圆角、中间行使用 `0dp` 内圆角与 `0dp` 行间距无缝拼合为整卡，并在非末行底部附加 `DsInsetDivider`。不再使用旧版 2dp 缝隙 + 4dp 内圆角的拆散小卡样式。独立内容块 `DsCard` 保留 `dsStaticCardBorder`（`0.75dp` 细描边）。

## 分割线（已确认）

整卡组内相邻行统一使用 `DsInsetDivider`（右缩进 `16dp`，线宽 `AgclioDesign.borders.hairline = 0.75dp`）：默认左缩进 `54dp` 对齐前导图标后的文字起线，`DsSettingsGroup` 默认 `16dp`，`SettingsRowGroup` 在开启 `ThemeManager.filledPrefixIcons` 色块图标时自动切换为 `60dp`。独立区域用 `DsHairlineDivider`；两者色值统一取自 `MaterialTheme.colorScheme.onSurface`（深色 `12%` / 浅色 `9%` 不透明度），不再使用 `outlineVariant`。日期、模型切换等语义边界用居中胶囊 `DsLabeledDivider`（`widthIn(max = 260dp)`）。不同卡片之间已有组间距时不再画线。
