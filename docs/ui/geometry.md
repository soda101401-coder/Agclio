# 结构与排版

[UI 标准索引](../ui-design-system-v1.md)

## 全局设计令牌与布局

边距、圆角、字号、线宽、阴影、透明度与组件尺寸只从 `AgclioDesign`（`DesignTokens.kt`）、`ThemeTokens` 及 `MaterialTheme` 读取，不复制数值。

- **核心圆角**：以代码 `AgclioDesign.radii` 为唯一值源。普通阶梯为 `xs/sm/md/lg/xl/xxl`；分组卡 `cardGroup`、浮层菜单 `popover`、底部面板 `sheet`、居中确认 `alert`、聊天输入栏 `composer` 使用各自令牌，不互借半径。常态浮层、分组外缘和独立输入凹槽走 `DsSquircleShape` 公共连续轮廓；圆按钮、胶囊保留真正的圆形或胶囊。
- **核心尺寸**：触控区下限 `touchTarget = 48dp`，行高按下表区分场景，顶栏圆钮 `topBarCircleButton = 44dp`，主胶囊按钮 `primaryPillHeight = 40dp`。
- **硬件窗口圆角**：全屏预测返回等页面级裁切通过 `ProvideDevicePageShape` / `rememberDevicePageShape`（`DevicePageShape.kt`）读取设备物理圆角（RTL 安全的 `AbsoluteRoundedCornerShape`），无硬件圆角时回退至 `AgclioDesign.radii.sheet`。
- **排版与 Insets**：窄屏和大字体按实测宽度换行或改排，不缩字；Insets 由容器统一处理，终端与编辑器保留专用排版。新增或重构列表/卡片页优先通过 `dsListInsets()`（`DsListInsets.forWidth`：`<400dp` 16/16、`400..402dp` 20/16、`>402dp` 20/20）统一顶栏按钮、页面标题与分组卡片的水平对齐基准线。

## 行高与内容对齐

下表标注默认值。行高用 dp 表示，文字行高用 sp 表示。最小高度已包含内边距。实际高度取最小高度和「最高内容加上下内边距」中的较大值。副标题换行、大字体、预览图或尾部控件都可以撑高整行。分割线由组容器另画。

| 用途与组件 | 最小高度 | 左右各 | 上下各 | 排版 |
| --- | --- | --- | --- | --- |
| 设置与操作 `DsSettingsRow` | `settingsRowMinHeight` 54dp | 16dp | 12dp | 标题最多 2 行，副标题默认最多 2 行，两者间距 2dp，尾值 1 行 |
| 设置枚举 `DsOptionRow` | 同上 | 16dp | 12dp | 标题与副标题各最多 2 行，右侧当前值 1 行，值与下箭头合计最宽 176dp |
| 简式锚点选择 `DsAnchoredChoiceRow` | 同上 | 16dp | 8dp | 标题、当前值和下箭头 |
| 菜单与选择器 `DsChoiceRow` | `touchTarget` 48dp | 12dp | 默认 8dp | 标题默认 1 行，副标题默认最多 2 行，按需使用组件的行数和内边距参数 |
| 折叠标题 `DsDisclosureHeader` | 常规至少 54dp，紧凑默认 48dp | 常规 16dp，紧凑 8dp | 无额外内边距 | 按行内最高内容垂直居中 |
| 对象列表 `DsObjectRow` | `listRow` 56dp | 16dp | 8dp | 有 44dp 前导槽时至少 60dp |
| 紧凑列表 `DsCompactRow` | `touchTarget` 48dp | 8dp | 8dp | 前导槽 24dp |
| 分组输入 `DsFormFieldRow` | 52dp | 起始 12dp，末端有图标时 4dp，否则 12dp | 标签 10dp | 标签与输入区间距 12dp |

- `SettingsRowGroup`、`AgentSettingAction` 和 `DsPreviewChoiceGroup` 复用 `DsSettingsRow`。预览选择的副标题限 1 行。设置行与枚举行的前导槽最小宽 24dp，槽后留 14dp，普通文字起线为 16 + 24 + 14 = 54dp。30dp 色块图标对应 60dp 起线。无前导图标时文字从 16dp 起排。
- `DsSettingsRow` 与 `DsChoiceRow` 使用 `rowTitle`（15.5sp / 行高 21sp）、`rowSubtitle`（13sp / 行高 18sp）。`DsOptionRow` 使用主题的 `bodyLarge`、`bodySmall` 和 `bodyMedium`。不要为追求等高把多行文字裁到单行高度。
- 操作前的 `DsInlineHint` 按文字自然增高。无障碍授权组使用左右各 16dp、上下各 12dp，20dp 状态图标与正文间隔 8dp。说明没有独立点击区，分割线从组内 16dp 起。一般补充说明放在组外 `DsSectionFooter`。
- 多列卡片逐行等高。参考 `DsMetricTileRow` / `DsMetricTile`（连续超椭圆圆角 `AgclioDesign.radii.lg`，默认跟随 `LocalSurfaceLevel` 自动分层：放在页面/半屏取 Card 色，嵌在 `DsStatusHeroCard` 内自动进 Block 色），外层行用 `height(IntrinsicSize.Min)`，同排卡片用 `weight(1f).fillMaxHeight()`，跟随本排最高内容。两列间距和排间距均为 8dp，末排单项保留另一列空位；2×2 KPI 概览网格开启 `valueFirst = true`（大号粗体数字在上、弱化标签在下、左对齐）。

## 半屏卡片头部（已确认）

- `DsSnapBottomSheet` / `DsBottomSheet` 统一使用 `DsSheetDragHandle`：公共尺寸令牌规定横杠 28×4dp，卡片顶边留 6dp，向下到头部内容留 2dp，仅占 12dp 流式布局高度。横杆水平居中。
- 横杆保留主题混色。以 44% 不透明度的 `onSurfaceVariant` 为底，向 `primary` 混合，深色比例 42%，浅色 30%。更换强调色时同步变化。
- `DsSheetHeader` 最小高 44dp，与二级页共用标题居中算法。先测左右控件，标题以整卡中心为基准，空间不足时在两侧控件之间避让。无操作的单行标题中心距卡顶 34dp，带 48dp 关闭触控区时为 36dp，长标题和副标题按内容增高。顶栏动作遵循三种标准语法：① 纯浏览型（左 `×` + 居中标题）；② 编辑/排序确认型（传 `onConfirm` 自动渲染右侧对称圆形 `✓`，把确认收进顶栏省掉底部通栏按钮）；③ 多操作型（右侧将 2 个高频图标收进连体 `DsTopBarCapsuleSurface`）。单字段输入用 `DsInputDialog`，≥2 个字段统一走 `DsBottomSheet` + `DsFormGroup`。模型服务商与数量作为列表分组信息。
- 横杠只负责视觉和无障碍描述，真实拖拽及关闭语义仍由整张半屏卡共同承载，不压缩至横杠命中域；标题/关闭/操作按钮触控尺寸、内容滚动区、键盘/导航栏避让及半屏停驻规则不变。

## 圆角令牌与轮廓
- 圆角只由 [`AppRadii` / `AgclioDesign.radii`](../../core-designsystem/src/main/kotlin/com/agclio/theme/DesignTokens.kt) 和 [`DsSquircleShape`](../../core-designsystem/src/main/kotlin/com/agclio/ui/designsystem/DsSquircleShape.kt) 管理。标准组外缘用 `cardGroup`，常态浮层用 `popover` 或 `sheet`，确认框用 `alert`，悬浮输入栏用 `composer`，独立输入凹槽用 `md`；胶囊和圆按钮不用连续方角算法。
- [FlClash 固定版本](https://github.com/concord-net/FlClash/tree/3bd22c49e67c1ae805a6278d102bd317435ad844) 通过 [prism_ui 固定版本](https://github.com/chen08209/prism_ui/tree/c661c8040033daac613f12e8bedae0f4d061e69f) 使用 Flutter 圆润超椭圆。Agclio 对齐其分层与连续观感，复用自己的 Kotlin 曲线，不要求与 Flutter 逐点相同。
- Snap 半屏留边时使用同一连续轮廓；有设备圆角时，用已有浮起系数平滑回到贴边的物理圆弧。四角半径、停驻档位、动效参数及预测返回裁切不随形状改动。
- `AppRadii.fit` 按最短边三分之一向下选阶梯；合法的同心内嵌形状用 `AppRadii.concentric` 递减半径。分组相邻行的接缝是方角，不为了圆角额外套卡、加底色或加行间距。

- 底部提示卡是共享 SnapSheet 的内容贴合单停驻形态，不显示拖拽把手、不空撑常规半屏的 9/16/90% 高度；真实内容加物理浮动补偿确定停驻，大字体/内容超过可用短卡空间则原地升级正常半屏。物理圆角、动画与常规半屏不另定义，边界见[通知三级阅读](feedback.md#通知三级阅读已确认)。

## 分组卡片几何（已确认）

独立行内提示横幅 `DsHintBanner`、断连提示 `DsConnectionNotice`、表单组 `DsFormGroup` 与设置分组统一使用 `cardGroup` 连续外圆角，展开前后共用同一轮廓。

`DsSettingsGroup`、`DsGroupedCard` 与 `DsStatusHeroCard` 统一渲染为单张无描边、零投影整卡（外圆角 `AgclioDesign.radii.cardGroup`，`border = null`，`shadowElevation = 0dp`）。`LazyColumn` 场景下的 `DsGroupedListRow`（`dsGroupedRowShape`）首尾行使用同一个连续外圆角、中间行使用 `0dp` 内圆角与 `0dp` 行间距无缝拼合为整卡，并在非末行底部附加 `DsInsetDivider`。不再使用旧版 2dp 缝隙 + 4dp 内圆角的拆散小卡样式。独立内容块 `DsCard` 保留 `dsStaticCardBorder`（`0.75dp` 细描边）。

## 分割线（已确认）

整卡组内相邻行统一使用 `DsInsetDivider`（右缩进 `16dp`，线宽 `AgclioDesign.borders.hairline = 0.75dp`）：默认左缩进 `54dp` 对齐前导图标后的文字起线，`DsSettingsGroup` 默认 `16dp`，`SettingsRowGroup` 在开启 `ThemeManager.filledPrefixIcons` 色块图标时自动切换为 `60dp`。独立区域用 `DsHairlineDivider`；两者色值统一取自 `MaterialTheme.colorScheme.onSurface`（深色 `12%` / 浅色 `9%` 不透明度），不再使用 `outlineVariant`。日期、模型切换等语义边界用居中胶囊 `DsLabeledDivider`（`widthIn(max = 260dp)`）。不同卡片之间已有组间距时不再画线。
