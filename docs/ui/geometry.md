# 结构与排版

[UI 标准索引](../ui-design-system-v1.md)

## 全局设计令牌与布局

边距、圆角、字号、线宽、阴影和尺寸用 `AgclioDesign`、`ThemeTokens` 及 `MaterialTheme`，不复制数值。触控区不得低于公共下限。窄屏和大字体按实测宽度换行或改排，不缩字。Insets 由容器统一处理，终端与编辑器保留专用排版。

## 分组卡片几何（已确认）

`DsSettingsGroup`、`DsGroupedCard` 与 `DsStatusHeroCard` 统一渲染为单张无描边整卡（外圆角 `AgclioDesign.radii.cardGroup = 22dp`，`border = null`）。`LazyColumn` 场景下的 `DsGroupedListRow` 首尾行使用 `22dp` 外圆角、中间行使用 `0dp` 内圆角与 `0dp` 行间距无缝拼合为整卡，并在非末行底部附加 `DsInsetDivider`。不再使用旧版 2dp 缝隙 + 4dp 内圆角的拆散小卡样式。

## 分割线（已确认）

整卡组内相邻行统一使用 `DsInsetDivider`（默认左缩进 `54dp` 对齐图标后的文字起线、右缩进 `16dp`，线宽 `AgclioDesign.borders.hairline`，色值取自 `MaterialTheme.colorScheme.outlineVariant`），独立区域用 `DsHairlineDivider`，时间等语义分组用 `DsLabeledDivider`。不同卡片之间已有 `GroupSpacing` 间距时不再画线。
