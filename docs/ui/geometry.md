# 结构与排版

[UI 标准索引](../ui-design-system-v1.md)

## 全局设计令牌与布局

边距、圆角、字号、线宽、阴影和尺寸用 `AntiGemDesign`、`ThemeTokens` 及 `MaterialTheme`，不复制数值。触控区不得低于公共下限。窄屏和大字体按实测宽度换行或改排，不缩字。Insets 由容器统一处理，终端与编辑器保留专用排版。

## 分割线（已确认）

列表对齐用 `DsInsetDivider`，独立区域用 `DsHairlineDivider`，时间等语义分组用 `DsLabeledDivider`。已有间距或卡片分隔时不再画线。
