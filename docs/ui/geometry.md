# 结构与排版

[UI 标准索引](../ui-design-system-v1.md)

## 全局设计令牌与布局

边距、圆角、字号、线宽、阴影、透明度与组件尺寸只从 `AgclioDesign`（`DesignTokens.kt`）、`ThemeTokens` 及 `MaterialTheme` 读取，不复制数值。

- **核心圆角**：以代码 `AgclioDesign.radii` 为唯一值源。普通阶梯为 `xs/sm/md/lg/xl/xxl`；分组卡 `cardGroup`、浮层菜单 `popover`、底部面板 `sheet`、居中确认 `alert`、聊天输入栏 `composer` 使用各自令牌，不互借半径。常态浮层、分组外缘和独立输入凹槽走 `DsSquircleShape` 公共连续轮廓；圆按钮、胶囊保留真正的圆形或胶囊。
- **核心尺寸**：触控区下限 `touchTarget = 48dp`，设置行最小高 `settingsRowMinHeight = 54dp`，列表行 `listRow = 56dp`，顶栏圆钮 `topBarCircleButton = 44dp`，主胶囊按钮 `primaryPillHeight = 40dp`。
- **硬件窗口圆角**：全屏预测返回等页面级裁切通过 `ProvideDevicePageShape` / `rememberDevicePageShape`（`DevicePageShape.kt`）读取设备物理圆角（RTL 安全的 `AbsoluteRoundedCornerShape`），无硬件圆角时回退至 `AgclioDesign.radii.sheet`。
- **排版与 Insets**：窄屏和大字体按实测宽度换行或改排，不缩字；Insets 由容器统一处理，终端与编辑器保留专用排版。

## 半屏卡片头部（已确认）

- `DsSnapBottomSheet` / `DsBottomSheet` 统一使用 `DsSheetDragHandle`：公共尺寸令牌规定横杠 32×4dp，卡片顶边留 6dp，向下到头部内容留 2dp，仅占 12dp 流式布局高度；`DsSheetHeader` 保留原有 2dp 纵向内边距、标题与操作按钮。不再调用 Android Material 默认上下大留白拖拽把手。
- 横杠只负责视觉和无障碍描述，真实拖拽及关闭语义仍由整张半屏卡共同承载，不压缩至横杠命中域；标题/关闭/操作按钮触控尺寸、内容滚动区、键盘/导航栏避让及半屏停驻规则不变。

## 圆角令牌与轮廓
- 圆角只由 [`AppRadii` / `AgclioDesign.radii`](../../core-designsystem/src/main/kotlin/ai/antigem/theme/DesignTokens.kt) 和 [`DsSquircleShape`](../../core-designsystem/src/main/kotlin/ai/antigem/ui/designsystem/DsSquircleShape.kt) 管理。标准组外缘用 `cardGroup`，常态浮层用 `popover` 或 `sheet`，确认框用 `alert`，悬浮输入栏用 `composer`，独立输入凹槽用 `md`；胶囊和圆按钮不用连续方角算法。
- [FlClash 固定版本](https://github.com/concord-net/FlClash/tree/3bd22c49e67c1ae805a6278d102bd317435ad844) 通过 [prism_ui 固定版本](https://github.com/chen08209/prism_ui/tree/c661c8040033daac613f12e8bedae0f4d061e69f) 使用 Flutter 圆润超椭圆。Agclio 对齐其分层与连续观感，复用自己的 Kotlin 曲线，不要求与 Flutter 逐点相同。
- Snap 半屏留边时使用同一连续轮廓；有设备圆角时，用已有浮起系数平滑回到贴边的物理圆弧。四角半径、停驻档位、动效参数及预测返回裁切不随形状改动。
- `AppRadii.fit` 按最短边三分之一向下选阶梯；合法的同心内嵌形状用 `AppRadii.concentric` 递减半径。分组相邻行的接缝是方角，不为了圆角额外套卡、加底色或加行间距。

- 底部提示卡是共享 SnapSheet 的内容贴合单停驻形态，不显示拖拽把手、不空撑常规半屏的 9/16/90% 高度；真实内容加物理浮动补偿确定停驻，大字体/内容超过可用短卡空间则原地升级正常半屏。物理圆角、动画与常规半屏不另定义，边界见[通知三级阅读](feedback.md#通知三级阅读已确认)。

## 分组卡片几何（已确认）

独立行内提示横幅 `DsHintBanner`、断连提示 `DsConnectionNotice`、表单组 `DsFormGroup` 与设置分组统一使用 `cardGroup` 连续外圆角，展开前后共用同一轮廓。

`DsSettingsGroup`、`DsGroupedCard` 与 `DsStatusHeroCard` 统一渲染为单张无描边、零投影整卡（外圆角 `AgclioDesign.radii.cardGroup`，`border = null`，`shadowElevation = 0dp`）。`LazyColumn` 场景下的 `DsGroupedListRow`（`dsGroupedRowShape`）首尾行使用同一个连续外圆角、中间行使用 `0dp` 内圆角与 `0dp` 行间距无缝拼合为整卡，并在非末行底部附加 `DsInsetDivider`。不再使用旧版 2dp 缝隙 + 4dp 内圆角的拆散小卡样式。独立内容块 `DsCard` 保留 `dsStaticCardBorder`（`0.75dp` 细描边）。

## 分割线（已确认）

整卡组内相邻行统一使用 `DsInsetDivider`（右缩进 `16dp`，线宽 `AgclioDesign.borders.hairline = 0.75dp`）：默认左缩进 `54dp` 对齐前导图标后的文字起线，`DsSettingsGroup` 默认 `16dp`，`SettingsRowGroup` 在开启 `ThemeManager.filledPrefixIcons` 色块图标时自动切换为 `60dp`。独立区域用 `DsHairlineDivider`；两者色值统一取自 `MaterialTheme.colorScheme.onSurface`（深色 `12%` / 浅色 `9%` 不透明度），不再使用 `outlineVariant`。日期、模型切换等语义边界用居中胶囊 `DsLabeledDivider`（`widthIn(max = 260dp)`）。不同卡片之间已有组间距时不再画线。
