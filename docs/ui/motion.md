# 交互与动效


**动画优先**：原路由与半屏动效立即执行；目标页必要轻量读取并行进行，既不等待动效结束才启动，也不因后台数据完成更改已有的过渡布局。用现有 route motion 协调器持稳同所有者只读投影，动效结束后更新实际差量。不改变原曲线、时序或触觉反馈。
[返回 UI 标准索引](../ui-design-system-v1.md)

## Agclio Motion System V1

20 类公共动效（M01–M20）与 8 类专用动效（S01–S08）按语义索引；具体几何及交互由对应子规范定义。

### 1. 全局动效令牌（空间物理弹簧 vs 非空间光学二分）

时间、缓动、弹簧及循环参数只查 `AppMotion`；页面从主题读取 `AgclioDesign.reducedMotion`（监听系统 `ANIMATOR_DURATION_SCALE`），不复制数字。跟手、回弹及循环沿用所属公共组件的契约。

- **空间物理与非空间光学硬边界**：
  - **所有空间/几何动效（位移、缩放、形变、页面推进、列表展开、预测返回提交）必须使用 `AppMotion.Springs` 或 `AppMotion.Sheet`**，彻底淘汰固定时长贝塞尔 `tween`，确保可中断、零跳变与速度继承。
  - **仅非空间光学过渡（透明度、颜色填充、主题渐切、玻璃亮度、触点柔光）使用 `AppMotion.Optical`**（`fadeIn`、`fadeOut`、`colorTransition`、`themeCrossFade`、`glassLuminance`）。
- **常用物理弹簧与光学原语**：
  - `AppMotion.Springs`：通用 `snappy` / `gentle`；**临界阻尼无过冲物理核心（`Spring.DampingRatioNoBouncy`）**——`pagePush`（`Ios27Motion.DragBackReleaseStiffness`，约 300ms 速度继承推页）、`listRowEnter`（`stiffness = 560f`，替代固定时长错峰展开）、`predictiveBackCommit`（`stiffness = 560f`，替代预测返回退出贝塞尔 `tween`）；按压 `pressFeedback` / `tactilePressIn` / `tactileRelease` / `tactileScrollCancel` / `jellyCardReleaseX/Y` / `tactileHighlightEnter/Exit` / `liquidGlassPress`；胶囊与果冻 `capsuleStretchX/Y/Velocity` / `jellyLead/Trail` / `searchCancelLink/Close` / `collapseReboundX/Y`；弹窗与返回 `modalEnter` / `predictiveBackSettle` / `predictiveBackCancel`；下拉与回弹 `chatPullWidth/Height/Badge` / `overscrollReturn` / `topBarHudSettle`（顶栏胶囊轻推引导同源使用 `snappy` / `gentle`）；滚动底栏与折叠展开 `scrollCollapse` / `disclosureSize/Float` / `topBarExpandRotate` / `topBarExpandCardEnter/Exit`。
  - 液态玻璃控件专属弹簧 `AppMotion.LiquidGlassControls`（`switchLift` / `liftReturn` / `switchSettle` / `sliderLift`），以及统一徽章入出场 `Transitions.badgePopEnter/Exit`（`0.72f` 缩放 + `MICRO` 淡入淡出）。
- **零重组物理修饰符与全局档位**：`AppMotionPressFeedback` 提供 `Modifier.pressScaleFeedback`、`Modifier.dsCollapseRebound` 与 `Modifier.dsJellyPopupRebound`（`Modifier.Node` 绘制层变换，零重组）；弹窗与展开卡片支持 `ThemeManager.popupMotionStyle`（用户可选 `BOUNCY` 普通 / `JELLY` 果冻，默认果冻；`CRISP` 仅保留内部原版参数），跟随系统无障碍降级。可点击对象卡与选择卡（`DsGroupedCard(tactile = true)`）经 `tactileCardPreset` 映射至 `DsTactilePreset`（`CRISP` 关闭、`BOUNCY` 用 `CARD`、`JELLY` 用 `JELLY_CARD`），由 `DsTactileStretch` 驱动壳/内容分离弹性拉伸、速度继承回弹与滚动接管零过冲取消（`tactileScrollCancel`），不消费手势。
- **「设置 → 外观 → 弹窗与卡片动效」两档边界**：**普通**沿用 `BOUNCY` 轻弹与克制卡片拉伸；**果冻**沿用 `JELLY` 非模态锚定菜单单容器变形、单胶囊搜索变形及增强卡片拉伸回弹，未选择时默认果冻。已保存普通或果冻选择继续生效，旧 `CRISP` 选择映射到普通，不再提供第三档。实时预览复用真实锚点菜单，不改主题渐变、页面导航、玻璃或静态卡片。系统减少动效优先。
- **流体弹窗同窗统一宿主（`DsFluidPopupOverlayHost`）与果冻 Container Transform V2**：所有锚点流体弹窗统一挂入 Activity 根部同窗覆盖层 `DsFluidPopupOverlayHost`，与触发锚点共享同一个 Android Window、Choreographer VSync 与 `LayerBackdrop`，彻底消除跨窗口掉帧、交接中断与收尾闪白。`JELLY` 档由 `PopupOrigin.kt` 的 `dsJellyContainerClip` 与 `dsJellyContentFadeThrough` 在绘制层驱动——外壳按同一组横纵双轴弹簧在触发器与完整卡片间裁切圆角矩形（覆盖四角及顶/中/底全部 9 锚点 `PopupContainerBounds`，过冲期间保持裁剪、仅静止后释放）；内部正文保持自然宽度不压扁，仅以纯 `graphicsLayer` 轻缩放（`0.95→1`）与透明度（`jellyFadeThroughContentAlpha`）做 Fade-Through，零离屏 `RenderEffect` 模糊分配。`DsJellySearchBarHost` 仅在 `JELLY` 档且未开启系统减少动效时启用：真实搜索圆钮/组内搜索槽按点击记录几何，同一胶囊壳以 `searchCancelLink` / `searchCancelClose` 弹簧伸缩（保留空间回弹和当前反转速度），正文以稳定宽度裁切显隐，单个搜索字形回到原槽；标题与其他按钮分阶段交接。无顶栏源（例如文件底部停靠栏触发）用自身中心胶囊，不虚构按钮。关闭时输入立即失效，退出正文沿最后的可编辑画面退场。普通档、系统减少动效及原生 IME 保持原路径；锚点按钮用同一 `DsPopupTriggerState` 在果冻壳首次不可见的落点接力回弹；菜单收尾动作仍由 `onClosed` 完成，重开取消旧落点，不使用固定等待。
- **浮层三种源形态**：M05 的 `dsPopupMenuTrigger` 在同一真实点击行或按钮记录位置与图层，并以 `DsPopupTriggerState.dragSelection` 携带原始按住滑选；触摸移动超过阈值前不抢滚动。带材质按钮按真实壳落回；无底色文字/行（`BARE`）按真实内容边界外扩光学轮廓，文字/图标最后精确回到真实位置。确实没有可回收视觉源的轻菜单用 `DETACHED` 在同一窗口按自身实测宽高收成无字胶囊再消隐，不虚构按钮或源截图。以上复用原流体渲染器与 AppMotion 时序、着色、阴影和中断接力；普通档、减少动效、长内容、半屏、确认及系统窗口不受影响。
- **同窗流体浮层正文与源字形接力**：正文围绕实际流体主壳中心等比缩放，绘制与滑选共用同一可见正文矩形，不随外壳纵横形变压扁文字；收回的 100ms 内从当前实际透明度和模糊量平滑退场，实际源层从当前透明度提前回显（400ms 内完成），无视觉源不绘源层。几何 450/500ms、原曲线、阴影和同窗接力不变；中断反转延续最后已绘制的几何与光学值。
- 第三方动效算法声明统一维护在 [third_party/NOTICES.md](../../third_party/NOTICES.md)（当前仅涵盖 `PopupFluidMotion.kt` 与 `LiquidLensFlex.kt`）；其余弹簧与弹出双轴参数均属于 Agclio 自身交互适配。
- 统一循环原语：`repeatingFloat`、`repeatingPhase`、`statusPulseAlpha`，替代各页散落的 `rememberInfiniteTransition`；不可见、结束或减少动效时自动停止。

### 2. 基础交互动效（14 类）

| 编号 | 用途 | 公共入口与现有动效 |
| --- | --- | --- |
| M01 | 按压 | 三层按压体系（零重组、禁用 Material 水波纹）：① **列表/设置行与全局默认**：`DsPressIndication`（`LocalIndication`）与 `Modifier.dsRowPressHighlight`（`DsPressFeedback.kt`），0ms 瞬时圆角中性高亮（默认使用 `radii.sm`，外层控件可按自身轮廓裁切）（深色白色 `0.08` / 浅色黑色 `0.055`）、`170ms` 淡出，零缩放；② **纯字/纯图标操作**：`Modifier.dsOpacityPressFeedback`，0ms 瞬时压暗至 `TEXT_ICON_ALPHA = 0.36f` 并平滑恢复，零底色零缩放；③ **独立按钮/卡片/悬浮胶囊**：`DsTactileStretch`（`rememberDsTactileState` / `dsTactilePointer` / `dsTactileShell` / `dsTactileContent`）提供双曲线橡皮筋位移、壳层面积保持拉伸、内容层等比视差与触点柔光，单层控件用 `Modifier.pressScaleFeedback`（`CONTROL_SCALE = 0.985f`），液态玻璃层按压收敛为纯高光与实时折射反馈（`DsGlassInteraction` / `dsTouchGlow` / `liquidGlassPress`）。JELLY 专属独立浮层与确认卡的 `dsElasticPress` 使用经质量换算的 TouchEffect 按下/释放弹簧及固定半径、圆角裁剪触点柔光；列表/文字按压规则不变。菜单跟手滑选、长按预览和锚点展开用 `dsPressHighlightFill()`。触点柔光只使用黑白透明渐变。临时反馈不取强调色、主题表面色或选中底色，已确认的选择保留原配色。减少动效时停用位移和缩放。 |
| M02 | 选中与取消 | `selectionEnter/Exit`、`selectionSwap`、`dsAnimatedSelectionFill`；背景和勾选共用选中状态。 |
| M03 | 展开与折叠 | 行内折叠用 `DsExpandableContent` / `DsExpandableSettingsRow` 与 `AppMotion.disclosureRotation`（**仅限渐进披露子表单、滑杆与诊断日志，严禁用于折叠单选选择器**）；顶栏「+」展开大卡片用 `DsTopBarExpandButton` + `DsTopBarExpandCard`（`topBarExpandCardEnter/Exit`、`Modifier.dsCollapsibleGap`、`LocalDsScrollToTop` 自动回顶；非 `CRISP` 档位由同一可见性转场托管双轴果冻图层与按钮收回接力回弹 `Modifier.dsCollapseRebound`），可中断且不引发下方列表抖动。 |
| M04 | 胶囊与容器内容切换 | `capsuleContent`（同一胶囊内切换）、`morphSwap` 与 `DsMorphingContent` / `DsSegmentedContent` / `DsNestedPopupContent`（单次无回弹 `SizeTransform` 同步容器变形与内容切换）、`searchBarSwitch`、`tickerSlide` 与 `DsRollingText`（公共前后缀静止、仅变更中段纵向滚动，支持 `alternateText` 宽锁与减少动效静态回退）。 |
| M05 | 锚点菜单 | `DsAnchoredPopup` / `DsFluidPopupOverlayHost` / `DsAnchoredPopupMotion` / `DsAnchoredChoiceRow`；同窗共享 VSync 与 `LayerBackdrop`，围绕真实锚点展开并按 `PopupMotionStyle` 驱动双轴错相缩放（`popoverScaleX/Y`、`popoverAlpha`、`popoverClosedScale`）或 `JELLY` 单容器变形（`dsJellyContainerClip` + `dsJellyContentFadeThrough`）：展开宽先、收回高先，内容显隐跟随两轴中较小的进度，系统减少动效跳过变形；触发胶囊经 `dsCollapseRebound` / `dsJellyPopupRebound` 接力回弹，子页在 `onClosed` 后复位；业务三点菜单必须绑定实际图标的 `DsPopupTriggerState` / `dsFluidPopupTrigger`，需确认/另开面板的动作在同一菜单的 `onClosed` 后执行，不在退场时叠新卡。 |
| M06 | 紧凑浮层与底部面板 | `DsCompactPopoverMotion` / `DsFloatingPopover`（`popoverReveal` + `compactPopoverScaleX/Y`，`JELLY` 档在具锚点时复用 M05 同窗双轴单容器变形）；底部面板走 `AppMotion.Sheet`（`enterSpec`/`exitSpec`/`settleSpec`/`scrimAlpha`/`upwardOverdrag`）。关闭回调一次，保留锚点与 IME。 |
| M07 | 模态确认与内容弹窗 | `DsConfirmDialog` / `DsModalDialog`（`modalEnter/Exit` + `Springs.modalEnter`，按钮态色变走 `AppMotion.Optical.colorTransition`）；统一显隐，保留原生窗口生命周期。 |
| M08 | 顶部通知 | `DsNotificationCard` / `DsWindowNotificationOverlay`（`notificationEnter/Exit`）；从顶部进出，通知队列及无障碍时长不变。 |
| M09 | 页面切换 | `pageSwitch`；普通同级页面过渡。 |
| M10 | 页面推进与翻页 | `horizontalPush` / `AppMotion.Springs.pagePush`；临界阻尼物理推页，按前进或后退方向移动并继承手势速度。 |
| M11 | 预测返回 | `AppPageNavDisplay` / `predictivePopForStyle`（`BackTransitionStylePrefs` 统一锁定为 `BackTransitionStyle.RECEDE_CARD` 微缩退让），提交退场统一走 `AppMotion.Springs.predictiveBackCommit` / `Ios27Motion.dragBackReleaseSpring`；见[页面级预测返回](#页面级预测返回)。 |
| M12 | 侧栏进出 | `sidePanelEnter/Exit`；拖动时用真实手势进度。 |
| M13 | 侧栏及浮层遮罩 | `sidePanelScrimEnter/Exit`；与所属面板同步，退出结束再卸载。 |
| M14 | 多选操作栏 | `DsSelectionToolbar`（`selectionBarEnter/Exit`）；按选中状态升起或收起。 |

浮层结构见[操作浮层](components.md#操作浮层与底部操作面板)，Tooltip 见[统一交互反馈](#tooltip-与统一交互反馈已确认)，表单与确认见[基础控件](components.md#基础控件-v1设计定稿)。

### 3. 公共组件动效（6 类）

| 编号 | 用途 | 统一引用 | 规格来源 |
| --- | --- | --- | --- |
| M15 | 分段滑动选择 | `DsSlidingSelector` / `DsAdaptiveSlidingSelector` / `DsSlidingPillGlassOverlay` | [基础控件](components.md#基础控件-v1设计定稿)：双边缘位置弹簧与单一 `LiquidLensFlex` 速度/加速度形变（480Hz 子步积分，仅运动或尾弹刷新）；按压/拖动浮起液态玻璃折射，绘制层更新 |
| M16 | 列表变化 | `dsObjectItemMotion` / `AppMotion.Springs.listRowEnter`，稳定 key | 聊天普通列表项仅淡入；列表行展开使用临界阻尼 `Springs.listRowEnter`；新发气泡与补充指令卡用 `dsMessageSendEnter`（`AppMessageEnterMotion`，绘制层临界阻尼无过冲，静止保持 `graphicsLayer` 单位矩阵不卸载层）；Agent 状态行与流式思考用 `dsAgentStatusEnter`（预留布局高度、最多等待 `STATUS_RELAY_MAX_WAIT_MS = 120ms` 与气泡尾段重叠接力）。无入场或减少动效时不等待，不重复触发列表布局。发送、流式、输入栏及 IME 共用尾部锚点，手动拖动或定位历史时暂停跟随。 |
| M17 | 圆形未知加载 | `DsActivityIndicator` / `DsLoadingRow` | [圆形加载与未知时长任务](feedback.md#圆形加载与未知时长任务已确认)：Fluent 单弧伸缩旋转 |
| M18 | 未知时长进度 | `DsIndeterminateProgress`（委托 `DsLoadingRow`） | [圆形加载与未知时长任务](feedback.md#圆形加载与未知时长任务已确认)：不绘往复滑条，统一旋转加载指示 |
| M19 | 确定进度（横条、圆环） | `DsProgress` / `DsProgressRing`；上下文胶囊轮廓保留专用几何 | [进度规范](feedback.md#横向进度与确定进度圆环已确认)：平滑追随真实进度 |
| M20 | 骨架屏 | `dsSkeletonBrush` / `Modifier.dsSkeletonFill` / `DsSkeletonLine` | [骨架屏](feedback.md#骨架屏已确认)：同区域共享流光与时钟 |

### 4. 专用动效（8 类）及原生边界

| 编号 | 用途 | 归属与行为 |
| --- | --- | --- |
| S01 | Agent 实时状态流光 | `AgentWorkingSpinner` 与底部收缩液态玻璃胶囊共享 `agentLabelShimmer` 文字水平流光，不再使用呼吸光晕圆点。 |
| S02 | Agent 运行胶囊 | 由真实运行阶段驱动，不用动画模拟进度 |
| S03 | 输入框流光 | 聊天输入组件；保留主题与现有执行状态契约 |
| S04 | 滚动边缘回弹与过拉触发 | `BouncyOverscroll`（`overscrollReturn`）与 `DsOverscrollActionContainer`（边缘过拉环形进度 + `DsRollingText` + 阈值触感）；由真实滚动和物理参数驱动 |
| S05 | 聊天顶栏滑动胶囊 | `ChatTopBarGestureSwipeCapsule`；横滑切换 Agent，下拉打开运行面板。按钮底色随正文渐显、回收，面板稳定后才可点击；业务禁用态独立。减少动效时不播首次轻推引导。 |
| S06 | 消息右滑引用 | ChatGestures；真实拖动、阈值触感、弹性归位 |
| S07 | 消息侧边定位器 | 聊天手势导航；滚动时刻度与短条双向伸缩，拖动预览沿靠近刻度的顶角展开/收回（FAST 进入、MICRO 退出；固定宽度、FAST 高度过渡、文字即时更新）；松手按稳定节点立即跳转，不等动画 |
| S08 | 360° 跟手弹性拉伸 | `DsTactilePhysics`（`rubberBand2D` + `computeContinuousStretch`）与 `dsPopupOvershootStretch` 统一驱动锚点浮层、顶栏胶囊、卡片与弹窗的 360° 连续跟手拉伸，遵循体积守恒应变与对侧锚点，松手弹性回弹。同窗 JELLY 锚点菜单在公共绘制宿主内让卡壳、边缘、阴影与内容共享一次变换，选项用可见边界命中 |

普通开关、滑杆、单选、输入焦点、键盘、ModalBottomSheet、AlertDialog、SnackbarHost、下拉刷新、媒体/编辑器/终端保留原生交互和无障碍机制。崩溃页吉祥物保留专用绘制，使用 `AppMotion.Durations.CRASH_*`。

### 5. 引用与迁移

业务通过公共组件或 `AppMotion` 消费真实状态与手势；退出和回调保持同步，材质、阴影及内容共享进度。循环在不可见、退出或完成时停止；减少动效时使用静态、即时或平台降级方式。

M17–M20 的尺寸与周期见[反馈与加载](feedback.md#反馈加载折叠与状态)。

#### 浮层补充动效（已确认）

| 场景 | 定稿规格 |
| --- | --- |
| 顶部通知退出（A） | 使用 M08，保留通知队列 |
| Tooltip（B） | 复用 M05 的锚点缩放及淡入淡出，见[Tooltip](#tooltip-与统一交互反馈已确认) |
| 小型浮窗预测返回（A） | 系统手势进度驱动向实际触发锚点缩回，缩放 1→0.82、透明度 1→0；取消恢复原态，确认后仅关闭浮层，不重播退出动画 |
| 全屏图片预览预测返回（B） | 图片从当前显示区域随手势连续缩放、位移至真实来源缩略图，背景与工具栏同步淡出；取消恢复原始查看状态。无可见来源缩略图时使用已有 M11；普通全屏阅读和视频不改变现有交互契约 |

### 6. 管理与验收

- 动效从 `AppMotion` 引用，不新增局部硬编码；平台例外按[公共规则](governance.md#公共组件治理与验收范围)标注。
- 高刷与热路径：应用请求设备峰值屏幕刷新率；高频动画、滚动与按压状态读取必须延迟到 `draw` 或 `graphicsLayer` Lambda 内，禁止在 Composable 顶层逐帧触发重组。
- 变更不回退：修改既有 UI 页面（双语、文案、样式、局部修复）时采用最小 diff，严禁整块重写外层容器或移除/降级已有的 `AppMotion` 动效、过渡状态与触觉反馈（除非任务明确要求移除）。

### 页面级预测返回

- 常驻全屏页、设置根页和全屏聊天历史共享 `rememberAppPredictiveBackProgress`；前景随手势横移并绕中心等比缩放（1→0.965，不额外下移），历史按抽屉起始侧退出。全屏手势复用 `AppMotion.PageBackCurve`，松手速度由 `PageBackMotion` 统一映射；提交退场走 `AppMotion.Springs.predictiveBackCommit`（`IOS_PARALLAX` 预设走 `Ios27Motion.dragBackReleaseSpring`），取消沿用 `AppMotion.Springs.predictiveBackCancel`，系统确认后仅退出一次，旧手势不得影响新手势。
- 设置子页仍由 Navigation 3 决定确认和复位；普通侧栏拖动与 IDE 侧栏保留原生交互。减少动效时禁用预测缩放和位移，卡片、图片预览与浮层保留专用转场。
- 只测量参与预览的页面，读取绘制状态避免逐帧重组。

### 公共动效覆盖

全屏侧栏和遮罩同步退出后卸载；独立设置弹窗保留自己的返回、保存、取消与 IME。SnackbarHost 保留原生队列、超时及无障碍，只复用 M08 视觉。

### Tooltip 与统一交互反馈（已确认）

图标说明用公共 Tooltip，锚定触发点；不抢长按菜单、文本选择与拖拽，离开或操作后关闭。长说明进入详情或指南。

触觉只反馈真实位置或状态变化，同一次不重复；禁用项不反馈，完成提示尊重用户开关。危险动作不能用振动代替确认。
