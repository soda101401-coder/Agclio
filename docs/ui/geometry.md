# 结构与排版

[返回 UI 标准索引](../ui-design-system-v1.md)

## 全局设计令牌与布局

现有 core-designsystem 的 DesignTokens.kt（AntiGemDesign / ThemeTokens）、MaterialTheme 及 AppMotion 是全局令牌的实现入口。下表为已确认的默认值与使用范围；各子规范中已明确的专用规格保留，不另建平行令牌体系。

| 范围 | 现有令牌 / 默认值 |
| --- | --- |
| 页面水平边距、卡片内距 | spacing.screenHorizontal、spacing.cardPadding：16dp |
| 常规控件间距 | spacing.sm / md：8 / 12dp |
| 独立区域间距 | spacing.xxl / sectionGap：24 / 28dp |
| 输入框 | radii.md：14dp |
| 大卡片及设置分组外侧 | radii.cardGroup：22dp |
| 锚点浮层 | radii.popover：24dp |
| 底部面板及确认弹窗 | radii.sheet：26dp |
| 聊天输入区 | radii.composer：28dp |
| 最小有效触控区域 | sizes.touchTarget：48dp；视觉尺寸可依组件契约更紧凑 |
| 边框 | borders.hairline / thin / focus / strong：0.75 / 1 / 1.5 / 2dp |
| 阴影层级 | elevation.flat / card / raised / floating / modal：0 / 1 / 3 / 6 / 12dp |
| 常规设置行 | sizes.settingsRowMinHeight：54dp；为最小高度，大字体或多行内容允许增高 |
| 文字 | typography.pageTitle / sectionTitle / rowTitle / rowSubtitle：18 / 13 / 15.5 / 13sp；字重分别为 SemiBold / Medium / Medium / Normal，正文使用 MaterialTheme 排版 |
| 等宽文本 | typography.codeBlock / codeInline / monoBadge；保留原生终端与编辑器字体配置 |

标题、正文、辅助信息与操作建立清晰层级；字号、行高、前景和背景取自主题。按内容实测宽度响应窄屏、大字体及横屏，必要时换行、调整排列或滚动；系统 Insets 由唯一宿主管理。

## 分割线（已确认）

统一使用 core-designsystem 现有分割线组件，颜色与线宽消费主题令牌，深浅主题采用适度可见的中性对比度。

| 规格 | 公共入口 | 使用场景 |
| --- | --- | --- |
| 内缩分割 | DsInsetDivider | 列表内部，按文字列或内容起点对齐，避开前置图标 |
| 全宽分割 | DsHairlineDivider | 相邻独立功能区域，沿容器可用内容宽度 |
| 带文字分割 | DsLabeledDivider | 时间、历史记录等语义分组，两侧细线与文字垂直居中 |

分割线使用现有 hairline 线宽令牌（0.75dp），前景采用主题分隔色；区域层级优先由间距、卡片及分组表达，已经有明确间隔的设置行不重复添加线条。文字分隔采用次要文字色，长文字及大字体时保持可读，不压缩文字。业务页面直接引用公共组件，不单独指定固定黑白色或重复绘制。
