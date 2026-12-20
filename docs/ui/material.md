# 表面与材质

[UI 标准索引](../ui-design-system-v1.md)

## 表面角色与色度

全局采用 **4 级表面色阶**（`Canvas` 画布 → `Card` 实色卡片 → `Inset` 内嵌槽/分组表单底 → `Floating` 悬浮层）。只有 `Floating` 与边缘渐变消费磨砂或液态玻璃；静态卡片、选中块、正文、终端和编辑器不直接加模糊。

全局色板由 `ThemeManager` 经 `derivePrismColorScheme`（`ThemeColorStyle`：`VIVID` / `TINTED` / `SOFT` / `MONOCHROME` + `pureBlackEnabled` OLED 纯黑）派生并强制可读对比度；聊天语义色由 `ChatContentColors`（`FOCUSED` / `CLASSIC` / `SPECTRUM` / `VIVID` 及自定义覆写）独立管理。大型底部阅读面板用实色；终端和 IDE 专属深色区域（`DarkWorkspaceTheme` / `LocalDarkWorkspaceUi`）独立作用域且将工作区画布色透传至 Activity 底层与系统栏（`workspaceCanvasColor`），路由淡入淡出时不露白，且不覆盖全局设置主题。

## 统一界面材质

由 `ThemeManager`、`DsMaterial` 与 `DsLiquidGlass` 提供，悬浮区共享背景源：

- **单一捕获引擎与门控**：`DsMaterialHost` 为 `FROSTED` 与 `LIQUID_GLASS` 统一提供单个 Kyant `LayerBackdrop` 捕获源（切换材质不重建引擎），受 `LocalMaterialPageActive`、低内存检测与 Android S+ `WindowManager.isCrossWindowBlurEnabled` 门控；磨砂模式下模糊归零、系统禁模糊或离页时释放全屏 `GraphicsLayer`。`dsMaterialSource` 子树内通过 `DsClearMaterialBackdrop` 清空 `LocalLiquidBackdrop`，防止递归采样。
- **磨砂与液态玻璃**：默认磨砂（`dsDrawFrostedBackdrop`）沿用 Kyant 背景模糊，参考 Miuix 悬浮栏材质在同一效果链内执行浅色压暗、柔光、强光与深色压暗、明度、叠加。主题薄纱由透明度控制，模糊半径仍独立读取；不支持运行时着色器时使用原磨砂底色。Miuix 参考配方只用于标准磨砂。液态玻璃（`dsDrawInteractiveLiquidGlass`）使用 Kyant Backdrop 固定预设，不读这两项滑杆，也不会改变已保存的磨砂开关，分标准与 Plus（`liquidGlassPlus`：满血动态按压折射、色散与高光，开启时弹出性能提示）两档；背景亮度自适应通过 `rememberDsGlassLuminance`（5×5 GPU 采样）并统一用 `AppMotion.glassLuminanceTween()` 过渡；浅色表面纱使用 `0xFFF5F6F8`，不叠灰纱。缺源退回实色，前景不随底色淡化。
- **全局统一高光边与微抬升**：磨砂悬浮面、液态玻璃、弹层及暗色表面边界统一通过 `dsSubtleSpecularHighlight`（`dsSpecularRimBrush`）绘制零离屏层 **`0.65dp` 45° 连续内高光边（`BlendMode.Screen`）**，已彻底移除旧版内部白雾光泽（`sheenBrush`）与浅色冷灰外轮廓（`lightContourBrush`）；`dsFloatingControlBorder()` 为透明占位，`Surface` 保持 `shadowElevation = 0dp`，改由 `dsFloatingControlElevation` 提供柔化浅色微阴影。悬浮玻璃搜索栏启用 `adaptiveLuminance = true` 与轻面纱；独立胶囊按自身轮廓裁剪，宿主处理正文和 IME 避让，不补整块底板。
- **边缘材质与按压浮起玻璃**：顶/底渐进模糊由 `dsEdgeMaterial` / `dsTopEdgeMaterial`（`dsDrawProgressiveEdgeBackdrop` + `BlendMode.DstIn`）承载；纯悬浮胶囊页改用零模糊轻纱 `dsFloatingChromeEdgeScrim`。分段选择器（`DsSlidingPillGlassOverlay`）与液态玻璃开关/滑杆（`DsLiquidGlassControls`：`DsSwitch`、`DsSlider`，支持键盘与范围无障碍）静止态保持低开销实感，按压/拖动时通过 `AppMotion.LiquidGlassControls` 平滑浮起并切换实时液态玻璃折射。

## 悬浮菜单与柔边阴影

近不透明的悬浮菜单由 `DsFloatingPopover` 承载：保持高可读实感表面（深色 `≥0.92`、浅色 `≥0.96`、`LocalDarkWorkspaceUi` 为 `1.0`，不跨窗采样 Backdrop），在绘制层通过 8 层 `dsSoftPopoverShadow` 同步绘制柔边阴影。阴影随卡片一起缩放、裁剪、位移和淡入淡出，沿用弹层预留的 `LocalPopoverShadowInset` 外缘空间。
