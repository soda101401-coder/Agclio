# 表面与材质

[UI 标准索引](../ui-design-system-v1.md)

## 表面角色与色度

全局采用 **4 级表面色阶递进**（`DsSurfaceLevel`：`Page` 画布 → `Card` 实色卡片 → `Block` 嵌套块 → `Inset` 内嵌槽），容器组件（`DsSurface`、`DsGroupedCard`、`DsInsetBlock`、`DsBottomSheet`、`DsModalDialog`、`DsFluidPopupWindow`）通过 `LocalSurfaceLevel` 自动向下透传下一阶（`LocalSurfaceLevel.current.next()`），确保卡片、输入凹槽与色调控件在浅色与深色下自然分层。只有 `Floating` 悬浮层与边缘渐变消费磨砂或液态玻璃；静态卡片、选中块、正文、终端和编辑器不直接加模糊。

- **内置中性色板（`AppTheme.kt` / `ThemeColorStyle.kt`）**：
  - **浅色**：画布 `#FCFCFC`（`surface_container_lowest = #FFFFFF`）→ 低容器 `#F5F6F8` → 卡片 `#FFFFFF` / 内嵌块 `#F0F1F4` → 选中槽 `#E9EAEE` → 最高槽 `#E0E1E3`，描边与分割线 `#E6E7EA`，主文字 `#111112`。
  - **深色**：默认近黑炭底 `#050505`（OLED 纯黑模式支持 `#000000`；`DarkSurfaceStyle.DEEP_CHROMA` 深彩氛围底色 `#0B0D12` 叠四角低饱和径向光晕 `#3B82F6` / `#EC7648` / `#10B981` / `#A855F7`，由 `DsDeepChromaBrushCache` 缓存零分配绘制）→ 低容器 `#0C0C0E` → 卡片 `#141416` → 嵌套块 `#222326` → 选中槽 `#38393B`，描边 `#232428`。弹窗与 Sheet 通过 `DsElevatedSurfaceTheme`（`elevateDarkColorScheme`）自动将深色表面上抬一阶，防止浮层融进纯黑/近黑背景。
- **校准钴蓝与「3 层色 → 2 层单强调色」纪律（`ThemeColorStyle.kt`）**：
  - **校准钴蓝种子（`META_BLUE_ACCENT_SEED = 0xFF0064D4L`）**：取代旧版 iOS 系统蓝（`#007AFF` / `#0A84FF`）。内置「蓝色」主题及 `ThemeColorStyle.VIVID` 下的钴蓝种子直锁 AA 对比度校准值：浅色 `primary = #0064D4` / `primary_container = selected_surface = user_bubble = #E8F1FF` / `on_primary_container = #0B2A52`；深色 `primary = #0070EC` / `primary_container = selected_surface = user_bubble = #0D2847` / `on_primary_container = #D7E6FF`，前景固定纯白 `#FFFFFF`。
  - **双层单强调色结构（告别旧版 3 色相混战）**：全局仅保留 **`primary`** 作为唯一高对比强调色；**`secondary`** 彻底中性化（深色 `#B8B9C2` / 浅色 `#4A4B54` 轻混表面微染，`secondaryContainer` 直接复用中性 `surfaceContainerHigh`），不再做 `+16°` 色相偏移，确保次级操作不与主强调色竞争；**`tertiary`** 取消旧版 `-28°` 异色相偏移，锁 `hueShift = 0°`、`satScale = 0.62f` 作为主色柔和同色相变体。
  - **强调色白字极性锁（`prefersWhiteOnAccent`）**：深冷/高饱和色系（红、粉、紫、靛、蓝：`H ≥ 325° || H ≤ 14° || H ∈ [195°, 325°]`）在深浅双模下强制锁纯白字（`PureWhite`），`ensureReadablePrimary` 仅沿压暗方向微调至 `≥4.5:1`，防止深色模式被漂白成浅色底配黑字；自然高亮色系（橙、黄、绿、灰）则配近黑字（`PureInk`）。
  - 外观中提供可换行的主题色盘、八枚预设色与自定义 HSV 滑杆及 HEX 输入；全局色板由 `ThemeManager` 经 `derivePrismColorScheme` 派生并强制可读对比度，聊天语义色由 `ChatContentColors`（含 `AppleChatPalette`）独立管理。终端和 IDE 专属深色区域（`DarkWorkspaceTheme` / `LocalDarkWorkspaceUi`）独立作用域且将工作区画布色透传至 Activity 底层与系统栏，不覆盖全局设置主题。

## 统一界面材质与三档光学规范

由 `ThemeManager`、`DsMaterialPreset`、`DsMaterial`、`DsFrostedGlass` 与 `DsLiquidGlass` 单点提供，悬浮区共享背景源：

- **单一捕获引擎与门控**：`DsMaterialHost` 为 `FROSTED` 与 `LIQUID_GLASS` 统一提供单个 Kyant `LayerBackdrop` 捕获源（磨砂与液态之间切换保留引擎），受 `LocalMaterialPageActive`、低内存检测与 Android S+ `WindowManager.isCrossWindowBlurEnabled` 门控；实色模式、系统禁模糊或离页时释放全屏 `GraphicsLayer`。`dsMaterialSource` 子树内通过 `DsClearMaterialBackdrop` 清空 `LocalLiquidBackdrop`，防止递归采样。
- **三档材质精确参数对照**：

| 维度 | `SOLID`（实色） | `FROSTED`（磨砂玻璃） | `LIQUID_GLASS`（液态玻璃） |
| --- | --- | --- | --- |
| **背板采样与模糊** | 零背景采样、零模糊、零材质透明度，直接使用原实底色 | 共享 `LayerBackdrop`（`dsDrawFrostedBackdrop`）；有效模糊 `(blurRadius * 0.72f).coerceIn(1f, 44f)`，读用户模糊与透明度滑杆 | 共享 `LayerBackdrop`；独立于磨砂滑杆。卡片/浮窗（`dsDrawLiquidCardBackdrop`）有效模糊 `(blurRadius * 0.55f).coerceIn(1f, 32f)` + GPU 凸透镜 `lens(refractionHeight = 18.dp, refractionAmount = 46.dp, depthEffect = true, chromaticAberration = true)` |
| **色彩控制与薄纱** | 无 | `colorControls`：深色 `brightness=0.03f, contrast=0.88f, saturation=1.10f`（纱缩放 `0.90f`、石墨提亮 `0.16f`、内柔光 `0.04f/0.018f`）；浅色 `brightness=0.08f, contrast=0.90f, saturation=1.08f`（纱缩放 `0.96f`、内柔光 `0.06f/0.025f`）。用户透明度限幅：深 `0.56f..0.94f`、浅 `0.72f..0.96f` | `colorControls`：深色 `brightness=0.06f, contrast=1.0f, saturation=1.85f`；浅色 `brightness=0.03f, contrast=1.0f, saturation=1.75f`。浮动基准纱 `0.56f`（深）/ `0.72f`（浅）；卡片透射薄纱深 `tintAlpha*0.58f`（`0.28f..0.68f`）、浅 `tintAlpha*0.70f`（`0.40f..0.78f`） |
| **卡片 / 浮窗光学边缘** | `dsSurfaceInnerRim`（`FLOATING` / `TACTILE` 两档克制描边） | `dsFrostedOpticalRim` 2 层 2.5D 凹槽高光边：<br>Layer 1（3 阶内凹槽，强调填充跳过）：深 `4.2/2.6/1.4 dp` @ 黑 `0.020f/0.034f/0.046f`；浅 `4.4/2.8/1.5 dp` @ `#10141C` `0.010f/0.016f/0.020f`。<br>Layer 2（`1.15.dp` 45° 五段双高光外环，强调填充 `×0.76f`）：深 `0.42f/0.18f/0.06f/0.13f/0.21f`（`Screen`）；浅 `0.94f/0.68f/0.46f/0.56f/0.72f` | `dsLiquidOpticalRim` 双通道晶透光学边：<br>Pass 1：外圈 `0.67.dp`（`DS_PRISM_HAIRLINE_WIDTH`）侧向加权黑发丝收边（侧/角/平：深 `0.52f/0.18f/0.10f`、浅 `0.36f/0.18f/0.12f`，强调填充 `×0.55f`）。<br>Pass 2（内缩 `0.67.dp`）：`3.2.dp` 指数光晕尾（`Plus`，深 `0.14f/0.09f`、浅 `0.22f/0.14f`）+ `1.25.dp` `ColorDodge` 色散亮边（深 `0.42f/0.08f/0.26f`、浅 `0.85f/0.22f/0.68f`，强调跳过）+ `1.0.dp` 锐利高光环（深 `0.46f/0.14f/0.04f/0.28f` `Screen`、浅 `0.90f/0.28f/0.08f/0.64f`） |
| **交互胶囊与按钮（`dsButtonInnerBevel`）** | 仅中性填充绘 `0.67.dp` 单层细腻外缘线（深中性白 `0.09f` / 深强调白 `0.08f`、浅中性 `#0F172A @ 0.09f`、浅强调省略），移除旧版 2.5D 凸边 | 按钮与胶囊复用 `dsFrostedOpticalRim(shape, isDarkTheme, isAccentFill)`，与磨砂卡片保持同源 2.5D 凹槽质感 | 按钮复用 `dsLiquidOpticalRim(shape, isDarkTheme, isAccentFill)`；交互胶囊（`dsDrawInteractiveLiquidGlass`、`DsSlidingPillGlassOverlay`）按压采用纯高光折射反馈并开启 `chromaticAberration = true`，配合 `rememberDsGlassLuminance`（5×5 GPU 采样 + `AppMotion.Optical.glassLuminance()`）自适应亮度，浅色表面纱 `0xFFF5F6F8` |

- **统一悬浮表面与 360° 全向柔和外阴影**：悬浮胶囊、顶/底栏控件与浮窗统一通过 `dsFloatingSurfaceChrome` 组合阴影、背板材质与光学边缘，不再在业务层重复手拼 `dsFloatingControlBorder`、`dsCardElevationShadow` 或 `dsSubtleSpecularHighlight`。外阴影由 `dsFloatingControlElevation` 与 `dsSoftPopoverShadow`（默认高程 `DsMaterialPreset.popoverShadowElevation`：深 `14.dp` / 浅 `16.dp`）以 `ClipOp.Difference` 纯外部双层绘制，不污染半透明内部。悬浮玻璃搜索栏启用 `adaptiveLuminance = true` 与轻面纱；独立胶囊按自身轮廓裁剪，宿主处理正文和 IME 避让，不补整块底板。缺源一律无感退回实色，前景文字与图标不随底色淡化。
- **边缘材质与按压浮起玻璃**：顶/底渐进模糊由 `dsEdgeMaterial` / `dsTopEdgeMaterial`（`dsDrawProgressiveEdgeBackdrop` + `BlendMode.DstIn`，液态边缘默认半径 `12.dp`）承载；纯悬浮胶囊页改用零模糊轻纱 `dsFloatingChromeEdgeScrim`。分段选择器（`DsSlidingPillGlassOverlay`）与液态玻璃开关/滑杆（`DsLiquidGlassControls`：`DsSwitch`、`DsSlider`，支持键盘与范围无障碍）静止态使用轻透的主题色滑块与数值轨道，液态档按压/拖动时通过 `AppMotion.LiquidGlassControls` 平滑浮起并切换实时液态玻璃折射。

## 面板、悬浮菜单与 Sheet 统一运用规范

- **三档严格分流，禁止混用配方**：公共悬浮菜单、操作卡、对话框和半屏卡按当前材质档位各自走对应光学管线——`SOLID` 走实底色 + `DsElevatedSurfaceTheme`、`FROSTED` 走 `dsDrawFrostedBackdrop` + `dsFrostedOpticalRim`、`LIQUID_GLASS` 走 `dsDrawLiquidCardBackdrop` + `dsLiquidOpticalRim`。展开类浮窗、扩展卡片与 HUD 的可读性底线由 `DsMaterialPreset.expandedFloor`（深 `0.92f` / 浅 `0.96f`）统一兜底，前景文字与图标独立绘制。
- **超椭圆圆角阶梯与同心嵌套（对齐 FlClash `prism_ui` / iOS 26–27）**：
  - **统一圆角阶梯（`AgclioDesign.radii`）**：`xs = 4.dp`、`sm = 8.dp`、`md = 16.dp`（输入槽、内嵌块）、`lg = 20.dp`（内容卡、气泡）、`xl / popover = 24.dp`（锚点浮窗）、`cardGroup = 26.dp`（分组设置卡，对应 `AppCorner.listGroup`）、`xxl / sheet / composer = 28.dp`（底部面板与悬浮输入栏）、`alert = 34.dp`（模态确认弹窗）、`pill = 999.dp`（单行胶囊与动作条）。
  - **G2 连续曲率超椭圆（`DsSquircleShape`）**：大卡片（`DsCard`、`DsGroupedCard`、`DsSettingsGroup`、`DsDashboardCard`）、锚点浮窗（`DsFloatingPopover`）、底部面板（`DsBottomSheet`）与悬浮输入栏（`ChatInputBar`）统一采用 `DsSquircleShape(cornerSmoothing = 0.6f)`，消除标准 1/4 圆弧在 20–28dp 处的折角感；完整胶囊与圆形按钮自动走圆弧快路径保持像素级圆润。
  - **同心与自适应规则**：嵌套容器遵守 `radii.concentric(outer, inset)`（$R_{\text{内}} = \max(\text{xs}, R_{\text{外}} - \text{inset})$），小尺寸元素用 `radii.fit(shortestSide)` 按 `shortestSide / 3` 向下吸附至标准阶梯。
- **单层面板原则（严禁卡套卡）**：`DsBottomSheet` / `SettingsSheet` / `DsModalDialog` / `DsSettingsGroup` 本身已是 `Card` 级容器（自动透传 `LocalSurfaceLevel`），内部直接放置表单行、设置项、输入槽或列表项并以 `DsInsetDivider` 分隔；**禁止在半屏 Sheet 或设置分组卡内部再额外包裹一层带圆角与底色的外框卡片**，避免出现双层圆角嵌套与多余留白。
- **同窗捕获与柔边阴影**：锚点流体弹窗统一挂入 Activity 根部同窗覆盖层（`DsFluidPopupOverlayHost`），与触发器共享同一 Android Window、Choreographer VSync 与 `LayerBackdrop`；独立 Dialog 仍通过屏幕坐标读取已有捕获层且须位于 `dsMaterialSource` 子树之外，无可用背景源时退回原容器实色底。常规弹层沿用 `DS_POPOVER_SHADOW_INSET` 和双层全向 `dsSoftPopoverShadow`；流体弹层用原有动画轮廓裁切背板，与光学边缘和外阴影使用同一帧的几何和透明度。
