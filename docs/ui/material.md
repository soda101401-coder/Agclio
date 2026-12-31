# 表面与材质

[UI 标准索引](../ui-design-system-v1.md)

## 材质准入第一原则（贴底内嵌禁玻璃，悬浮叠层才用玻璃）

**是否使用玻璃材质，只看它是不是「悬浮叠层」**：
- **允许用玻璃**：悬浮在滚动内容上方、背后有内容穿透的**悬浮按钮、悬浮胶囊、悬浮弹出卡片/菜单**，以及**按压/拖动时从轨道浮起的交互控件**。
- **严禁用玻璃**：**贴底内嵌在页面或固定卡片内部、背后没有内容穿透的元素**——页面画布、常规分组卡片、嵌在设置/表单卡片里的实底按钮（安装/下载/确认/保存等）、无背景/`TEXT` 按钮以及正文/代码/终端。

| 准入类别 | 典型控件与区域 | 唯一公共入口 | 材质规则 |
| --- | --- | --- | --- |
| **完整悬浮玻璃** | 悬浮按钮（顶栏圆钮、回到底部 `↓`）、悬浮胶囊（引擎胶囊、工作区胶囊、搜索胶囊）、悬浮弹出卡片与菜单 | `dsFloatingSurfaceChrome` / `dsMaterialBackdrop` | 随三档走完整 `SOLID` / `FROSTED` / `LIQUID_GLASS`（含液态透镜折射与无黑框 Kyant SDF 法线高光边），浮层基色统一 `dsElevatedFloatingSurfaceColor()` |
| **高可读磨砂浮层** | 悬浮主聊天输入框、下拉上下文遥测 HUD 等高文字密度悬浮卡片 | `dsReadableFloatingBackground` | `SOLID` 走纯实色；`FROSTED` 与 `LIQUID_GLASS` 统一锁定**无透镜畸变的高可读磨砂背板**，外圈保留各自档位光学边，确保打字、光标与密集数据清晰可读 |
| **按压浮起交互件** | 分段滑动选择器、开关、数值滑杆 | `DsSlidingSelector` / `DsSwitch` / `DsSlider` | 静止态保持清晰实底易读，仅在按压或拖动浮起时按当前档位切换磨砂柔雾或液态玻璃折射 |
| **严禁玻璃（贴底内嵌）** | 页面画布、常规分组卡片、内嵌块、聊天正文/代码/终端、嵌在卡片内的实底按钮、无背景及 `TEXT` 按钮 | `DsGroupedCard` / `DsCard` / `DsButton`（`dsButtonInnerBevel`） | 严禁加模糊或玻璃光环；仅靠 4 级表面色阶（浅色画布三档统一 `surfaceContainerLow` `#F5F6F8`）与实底细边微棱表达层次，透明与 `TEXT` 按钮不加边框 |

## 表面角色与色度

全局采用 **4 级表面色阶递进**（`DsSurfaceLevel`：`Page` 画布 → `Card` 实色卡片 → `Block` 嵌套块 → `Inset` 内嵌槽，第 4 级封顶——若需要第 5 级必须削减嵌套容器），容器组件（`DsGroupedCard`、`DsStatusHeroCard`、`DsInsetBlock`、`DsModalDialog`、`DsFluidPopupWindow`）通过 `LocalSurfaceLevel` 自动向下透传下一阶（`LocalSurfaceLevel.current.next()`），禁止在业务调用点手写 `if (inSheet)` 分支选底色。`DsSnapBottomSheet` 在 `DsElevatedSurfaceTheme` 内将 `LocalSurfaceLevel` 重置为 `DsSurfaceLevel.Page`，使半屏与普通页共用一致的卡片递进规则；`DsElevatedSurfaceTheme` 通过 `LocalIsElevatedSurface` 保证幂等，半屏内再弹二级半屏或对话框不会在深色模式下二次抬亮。只有悬浮层与边缘渐变消费磨砂或液态玻璃；静态卡片、选中块、正文、终端和编辑器不加模糊。

- **内置中性色板（`AppTheme.kt` / `ThemeColorStyle.kt`）**：
  - **浅色**：画布 `#FCFCFC`（`surface_container_lowest = #FFFFFF`）→ 低容器 `#F5F6F8` → 卡片 `#FFFFFF` / 内嵌块 `#F0F1F4` → 选中槽 `#E9EAEE` → 最高槽 `#E0E1E3`，描边与分割线 `#E6E7EA`，主文字 `#111112`。
  - **深色**：默认近黑炭底 `#050505`（OLED 纯黑支持 `#000000`；`DarkSurfaceStyle.DEEP_CHROMA` 深彩底色 `#0B0D12` 叠四角低饱和径向光晕 `#3B82F6` / `#EC7648` / `#10B981` / `#A855F7`，由 `DsDeepChromaBrushCache` 缓存零分配绘制）→ 低容器 `#0C0C0E` → 卡片 `#141416` → 嵌套块 `#222326` → 选中槽 `#38393B`，描边 `#232428`。弹窗与 Sheet 通过 `DsElevatedSurfaceTheme`（`elevateDarkColorScheme`）自动将深色表面上抬一阶，防止浮层融进暗底。
- **校准钴蓝与双层单强调色（`ThemeColorStyle.kt`）**：
  - **校准钴蓝种子（`META_BLUE_ACCENT_SEED = 0xFF0064D4L`）**：内置「蓝色」默认主题及 `ThemeColorStyle.VIVID` 下的钴蓝直锁 AA 对比度校准值：浅色 `primary = #0064D4` / `primary_container = selected_surface = user_bubble = #E8F1FF` / `on_primary_container = #0B2A52`；深色 `primary = #0070EC` / `primary_container = selected_surface = user_bubble = #0D2847` / `on_primary_container = #D7E6FF`，前景固定纯白 `#FFFFFF`。
  - **双层单强调色**：全局仅保留 **`primary`** 作为唯一高对比强调色；**`secondary`** 中性化（深色 `#B8B9C2` / 浅色 `#4A4B54` 轻混表面微染，`secondaryContainer` 复用中性 `surfaceContainerHigh`），不与主强调色竞争；**`tertiary`** 锁 `hueShift = 0°`、`satScale = 0.62f` 作为主色柔和同色相变体。
  - **强调色白字极性锁（`prefersWhiteOnAccent`）**：深冷/高饱和色系（红、粉、紫、靛、蓝：`H ≥ 325° || H ≤ 14° || H ∈ [195°, 325°]`）在深浅双模下强制锁纯白字（`PureWhite`），`ensureReadablePrimary` 仅沿压暗方向微调至 `≥4.5:1`；自然高亮色系（橙、黄、绿、灰）配近黑字（`PureInk`）。
  - 主题色盘首格「经典黑白」复用原中性主题（浅黑/深白），默认仍为钴蓝；切换内置配色不改变日夜模式，不覆盖另一侧自定义主题。
  - 外观提供可换行色盘、八枚预设色、HSV 滑杆及 HEX 输入；全局色板由 `ThemeManager` 经 `derivePrismColorScheme` 派生并强制可读对比度；聊天语义色由 `ChatContentColors`（含 `AppleChatPalette`）独立管理。终端与 IDE 深色区域（`DarkWorkspaceTheme` / `LocalDarkWorkspaceUi`）独立作用域并透传至 Activity 底层与系统栏。

## 统一界面材质与三档光学规范

由 `ThemeManager`、`DsMaterialPreset`、`DsMaterial`、`DsFrostedGlass` 与 `DsLiquidGlass` 单点提供，悬浮区共享背景源：

- **单一捕获引擎与门控**：`DsMaterialHost` 为 `FROSTED` 与 `LIQUID_GLASS` 统一提供单个 Kyant `LayerBackdrop` 捕获源（切换档位保留引擎），受 `LocalMaterialPageActive`、低内存检测与 Android S+ `WindowManager.isCrossWindowBlurEnabled` 门控；实色模式、系统禁模糊或离页时释放全屏 `GraphicsLayer`。`dsMaterialSource` 子树内通过 `DsClearMaterialBackdrop` 清空 `LocalLiquidBackdrop` 防止递归采样。
- **三档材质精确参数对照**：

| 维度 | `SOLID`（实色） | `FROSTED`（磨砂玻璃） | `LIQUID_GLASS`（液态玻璃） |
| --- | --- | --- | --- |
| **背板采样与模糊** | 零采样、零模糊、零材质透明度，直用实底色 | 共享 `LayerBackdrop`（`dsDrawFrostedBackdrop`）；有效模糊 `(blurRadius * 0.72f).coerceIn(1f, 44f)`，读用户模糊与透明度滑杆 | 共享 `LayerBackdrop`（独立于磨砂滑杆）；卡片/浮窗（`dsDrawLiquidCardBackdrop`）有效模糊 `(blurRadius * 0.55f).coerceIn(1f, 32f)` + GPU 凸透镜 `lens(refractionHeight = 18.dp, refractionAmount = 46.dp, depthEffect = true, chromaticAberration = true)` |
| **色彩控制与薄纱** | 浅色页面画布经 `dsResolvedScreenCanvasColor` 微沉至 `surfaceContainerLow`（`#F5F6F8`），悬浮控件统一用 `dsElevatedFloatingSurfaceColor()`（浅 `#FFFFFF` / 深 `surfaceContainerHigh`） | `colorControls`：深 `brightness=0.04f, contrast=0.92f, saturation=1.24f`（纱缩放 `0.84f`、石墨提亮 `0.14f`、内柔光 `0.035f/0.015f`）；浅 `brightness=0.06f, contrast=0.94f, saturation=1.22f`（纱缩放 `0.84f`、内柔光 `0.045f/0.020f`）。用户透明度限幅：深 `0.50f..0.94f`、浅 `0.56f..0.96f`；展开下限 `frostedExpandedFloor`（深 `0.82f` / 浅 `0.84f`）；浅色画布同享 `surfaceContainerLow` | `colorControls`：深 `brightness=0.06f, contrast=1.0f, saturation=1.85f`；浅 `brightness=0.03f, contrast=1.0f, saturation=1.75f`。浮动基准纱 `0.56f`（深）/ `0.72f`（浅）；卡片透射薄纱深 `tintAlpha*0.58f`（`0.28f..0.68f`）、浅 `tintAlpha*0.70f`（`0.40f..0.78f`）；浅色画布同享 `surfaceContainerLow` 映衬无黑框 SDF 亮边 |
| **卡片 / 浮窗光学边缘** | `dsSurfaceInnerRim`（`FLOATING` / `TACTILE` 两档克制描边） | `dsFrostedOpticalRim` 克制 45° 双高光单外环（零内灰槽）：五段双高光外环（强调填充 `×0.76f`），深 `0.90.dp` `0.30f/0.10f/0.035f/0.09f/0.21f`（`Screen`）；浅 `1.1.dp` `0.96f/0.42f/0.14f/0.34f/0.84f`。悬浮顶栏按钮、胶囊与弹卡共享该清晰白边 | `dsLiquidOpticalRim` 晶透 SDF 法线光学边（零黑线外框）：Android 13+ 在 `drawWithCache` 缓存圆角 SDF 法线高光 AGSL Shader（收束角 `falloff = 2.0f / 1.65f` 聚焦 45° 圆角），驱动深色 `1.7.dp` 柔光尾（`0.07f Plus`）+ `0.95.dp` `ColorDodge` 拾色亮边（`0.21f`）+ `0.90.dp` 镜面环（深 `0.39f` `Screen`、浅 `0.95.dp` `0.86f`）；低版本回退无黑框 45° 线性光学边 |
| **实底卡片/表单按钮（`dsButtonInnerBevel`）** | 三档统一：不透明实底按钮不跟切玻璃光环；无背景与 `TEXT` 跳过，主色实底走克制顶光微棱，中性次级实底走 `0.8.dp` 柔灰细边 + 轻顶光 | 同左侧统一实底键帽微棱规范 | 同左侧统一实底键帽微棱规范；交互悬浮胶囊（`dsDrawInteractiveLiquidGlass`、`DsSlidingPillGlassOverlay`）按压保留纯高光折射；高文字密度浮层（`dsReadableFloatingBackground`）固定无透镜畸变高可读磨砂背板 + 液态 SDF 法线高光边 |

- **顶栏按钮与统一悬浮表面**：悬浮圆钮（`DsCircleIconButton(separatedSurface = true)`）、浮动顶栏胶囊（`DsTopBarCapsuleSurface`）与浮窗统一通过 `dsFloatingSurfaceChrome` 组合阴影、背板材质与对应档位光学边（严禁在业务层重复手拼描边、阴影或高光）。外阴影由 `dsFloatingControlElevation` 与 `dsSoftPopoverShadow`（默认高程 `DsMaterialPreset.popoverShadowElevation`：深 `14.dp` / 浅 `16.dp`）以 `ClipOp.Difference` 纯外部双层绘制：实色与液态保持全向柔晕，磨砂采用下沉方向性柔影。悬浮玻璃搜索栏启用 `adaptiveLuminance = true` 与轻面纱；缺源无感退回实色，前景文字与图标不淡化。
- **边缘材质与按压浮起玻璃**：磨砂档顶/底边缘由 `dsEdgeMaterial` / `dsTopEdgeMaterial` 路由至 `dsDrawFrostedProgressiveEdge`（Android 13+ 2-pass 可分离 AGSL 可变半径渐进高斯模糊 + 轻透顶幕，旧系统回退渐隐）；普通聊天与 DOT 的浅色浮动顶栏仅用同一画布色渐隐，不再叠加矩形采样层，三个浮动按钮仍保留各自玻璃材质。实色与液态保持顺滑渐隐。分段选择器（`DsSlidingPillGlassOverlay`）与液态玻璃开关/滑杆（`DsLiquidGlassControls`：`DsSwitch`、`DsSlider`）在液态档按压/拖动时经 `AppMotion.LiquidGlassControls` 浮起并切换实时折射。

## 面板、悬浮菜单与 Sheet 运用规范

- **三档严格分流**：公共悬浮菜单、操作卡、对话框与半屏卡各自走对应光学管线（`SOLID` 实底 + `DsElevatedSurfaceTheme`、`FROSTED` 磨砂 + `dsFrostedOpticalRim`、`LIQUID_GLASS` 液态 + `dsLiquidOpticalRim`）。展开浮窗、扩展卡与 HUD 可读性底线由 `DsMaterialPreset.expandedFloor`（深 `0.92f` / 浅 `0.96f`）兜底。
- **面板圆角与单层卡片**：圆角遵循 [圆角令牌与轮廓](geometry.md#圆角令牌与轮廓)，材质档位不另设半径；半屏 Sheet 的 `LocalSurfaceLevel = Page` 重置与「画布底 + 至多单层卡（`DsSheetCardGroup` / `DsSettingsGroup`）」分层见上方 [表面角色与色度](#表面角色与色度) 与 [操作浮层与底部操作面板](components.md#操作浮层与底部操作面板)。
- **结构靠填充，颜色只给状态**：常规分组行与对象卡选中态保持原表面底色，用主色勾选标示；仅分段控制器与单选胶囊等紧凑切换组用实心 `primary` 填充唯一选中项。
- **同窗捕获与去重材质层**：锚点流体弹窗统一挂入同窗 `DsFluidPopupOverlayHost`（共享 VSync 与 `LayerBackdrop`）；独立 Dialog 位于 `dsMaterialSource` 子树之外并读取捕获层；常规弹层沿用 `DS_POPOVER_SHADOW_INSET` 与 `dsSoftPopoverShadow`。已由公共浮面绘制光学边的顶栏按钮与胶囊不叠业务描边；代码、媒体、图表与真实状态边圈保留内容绘制，不另建捕获源。
