# 表面与材质

[UI 标准索引](../ui-design-system-v1.md)

## 表面角色与色度

全局采用 **4 级表面色阶**（`Canvas` 画布 → `Card` 实色卡片 → `Inset` 内嵌槽/分组表单底 → `Floating` 悬浮层）。只有 `Floating` 与边缘渐变消费磨砂或液态玻璃；静态卡片、选中块、正文、终端和编辑器不直接加模糊。

内置色板采用分层表面色：浅色聊天等阅读页面使用纯白画布 `#FFFFFF`，分组页使用浅灰底 `#F2F2F7` 承托白色卡片，选中槽与分割线使用 `#E5E5EA`；深色默认采用 OLED 纯黑 `#000000` → 卡片 `#1C1C1E` → 嵌套块 `#2C2C2E` → 选中槽 `#3A3A3C`，弹窗与 Sheet 通过 `DsElevatedSurfaceTheme` 自动上抬一阶；蓝色内置主题同步使用系统蓝 `#007AFF` / `#0A84FF`。外观中提供可换行的主题色盘、八枚预设色与自定义 HSV 滑杆及 HEX 输入；全局色板由 `ThemeManager` 经 `derivePrismColorScheme` 派生并强制可读对比度，聊天语义色由 `ChatContentColors`（含 `AppleChatPalette`）独立管理。终端和 IDE 专属深色区域（`DarkWorkspaceTheme` / `LocalDarkWorkspaceUi`）独立作用域且将工作区画布色透传至 Activity 底层与系统栏，不覆盖全局设置主题。

## 统一界面材质

由 `ThemeManager`、`DsMaterial` 与 `DsLiquidGlass` 提供，悬浮区共享背景源：

- **单一捕获引擎与门控**：`DsMaterialHost` 为 `FROSTED` 与 `LIQUID_GLASS` 统一提供单个 Kyant `LayerBackdrop` 捕获源（磨砂与液态之间切换保留引擎），受 `LocalMaterialPageActive`、低内存检测与 Android S+ `WindowManager.isCrossWindowBlurEnabled` 门控；实色模式、系统禁模糊或离页时释放全屏 `GraphicsLayer`。`dsMaterialSource` 子树内通过 `DsClearMaterialBackdrop` 清空 `LocalLiquidBackdrop`，防止递归采样。
- **材质三档**：默认实色使用原底色，不开启背景采样、模糊或材质透明度。中档磨砂（`dsDrawFrostedBackdrop`）使用 Agclio 自研磨砂配方：在共享 Kyant 背景模糊上叠加轻度光学明暗与饱和度平衡（`colorControls`），再覆盖受透明度滑杆控制的主题薄纱，模糊半径独立读取；非悬浮内嵌控件通过 `dsFrostedSurfaceColor` 保持一致视觉并避免纯白底消失。第三档液态玻璃（`dsDrawInteractiveLiquidGlass` 与 `DsSlidingPillGlassOverlay`）统一使用单一固定光学预设（`DsLiquidGlassPressSpec`），不读磨砂滑杆也不再拆分 Plus/棱镜/水滴或自定义滑块：静止态保持低开销自适应玻璃，按压或拖动时统一呈现清透凸透镜折射与棱镜彩虹边缘色散；背景亮度自适应通过 `rememberDsGlassLuminance`（5×5 GPU 采样）并统一用 `AppMotion.glassLuminanceTween()` 过渡；浅色表面纱使用 `0xFFF5F6F8`，不叠灰纱。缺源退回实色，前景不随底色淡化。
- **统一悬浮表面与 360° 全向柔和外阴影**：悬浮胶囊、顶/底栏控件与浮窗统一通过 `dsFloatingSurfaceChrome` 组合阴影、背板材质与光学边缘，不再在业务层重复手拼 `dsFloatingControlBorder`、`dsCardElevationShadow` 或 `dsSubtleSpecularHighlight`。磨砂悬浮面由 `dsFrostedOpticalRim` 绘制单层 ColorDodge 色散边缘及斜向白色高光，浅色主题高光更明亮，深色主题降低强度；非磨砂实底面使用 `dsSurfaceInnerRim`（`FLOATING` / `TACTILE` 两档）；外阴影由 `dsFloatingControlElevation` 与 `dsSoftPopoverShadow` 以 `ClipOp.Difference` 纯外部双层绘制，不污染半透明内部。悬浮玻璃搜索栏启用 `adaptiveLuminance = true` 与轻面纱；独立胶囊按自身轮廓裁剪，宿主处理正文和 IME 避让，不补整块底板。
- **边缘材质与按压浮起玻璃**：顶/底渐进模糊由 `dsEdgeMaterial` / `dsTopEdgeMaterial`（`dsDrawProgressiveEdgeBackdrop` + `BlendMode.DstIn`）承载；纯悬浮胶囊页改用零模糊轻纱 `dsFloatingChromeEdgeScrim`。分段选择器（`DsSlidingPillGlassOverlay`）与液态玻璃开关/滑杆（`DsLiquidGlassControls`：`DsSwitch`、`DsSlider`，支持键盘与范围无障碍）静止态使用轻透的主题色滑块与数值轨道，液态档按压/拖动时通过 `AppMotion.LiquidGlassControls` 平滑浮起并切换实时液态玻璃折射。

## 悬浮菜单与柔边阴影

选择「磨砂」或「玻璃」时，公共悬浮菜单、操作卡、对话框和半屏卡统一使用胶囊的双层磨砂配方。两档的卡片共用局部模糊半径、主题薄纱颜色和透明度，前景文字与图标独立绘制。玻璃档的交互控件仍使用液态玻璃光学预设。选择「无」时使用容器原有的实色底。悬浮菜单默认沿用胶囊的主题卡片底色，调用方可提供语义底色。

独立的 Popup 或 Dialog 通过屏幕坐标读取页面已有的捕获层，无需重新捕获背景。同窗口弹层须位于页面捕获子树之外。无可用背景源时使用原容器底色。

常规弹层沿用 `DS_POPOVER_SHADOW_INSET` 和双层全向 `dsSoftPopoverShadow`。流体弹层用原有动画轮廓裁切磨砂背板，与边缘和阴影使用同一帧的几何和透明度。
