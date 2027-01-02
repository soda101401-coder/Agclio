# 交互与动效

**动画优先**：原路由与半屏动效立即执行；目标页必要轻量读取并行进行，既不等待动效结束才启动，也不因后台数据完成更改已有的过渡布局。用 `DsRouteMotionHold` / `DsRouteMotionToken` 持稳同所有者只读投影，动效结束后更新实际差量，不改变原曲线、时序或触觉反馈。
[返回 UI 标准索引](../ui-design-system-v1.md)

## Agclio Motion System V1

20 类公共动效（M01–M20）与 8 类专用动效（S01–S08）按语义索引；具体几何及交互由对应子规范定义。

### 1. 全局动效令牌（空间物理弹簧 vs 非空间光学二分）

时间、缓动、弹簧及循环参数只查 `AppMotion`；页面从主题读取 `AgclioDesign.reducedMotion`（监听系统 `ANIMATOR_DURATION_SCALE`），不复制数字。

- **空间物理与非空间光学硬边界**：
  - **所有空间/几何动效（位移、缩放、形变、推页、列表展开、预测返回提交）必须使用 `AppMotion.Springs` 或 `AppMotion.Sheet`**，确保可中断、零跳变与速度继承。
  - **仅非空间光学过渡（透明度、颜色填充、主题渐切、玻璃亮度、触点柔光）使用 `AppMotion.Optical`**（`fadeIn`、`fadeOut`、`colorTransition`、`themeCrossFade`、`glassLuminance`）。
- **常用物理弹簧与光学原语**：
  - `AppMotion.Springs`：通用 `snappy` / `gentle`；临界阻尼无过冲核心（`Spring.DampingRatioNoBouncy`）：`pagePush`（`Ios27Motion.DragBackReleaseStiffness`，约 300ms 速度继承推页）、`listRowEnter`（`stiffness = 560f`）、`predictiveBackCommit`（`stiffness = 560f`）；按压 `pressFeedback` / `tactilePressIn` / `tactileRelease` / `tactileScrollCancel` / `jellyCardReleaseX/Y` / `tactileHighlightEnter/Exit` / `liquidGlassPress`；胶囊与果冻 `capsuleStretchX/Y/Velocity` / `jellyLead/Trail` / `searchCancelLink/Close` / `collapseReboundX/Y`；弹窗与返回 `modalEnter` / `predictiveBackSettle` / `predictiveBackCancel`；下拉与回弹 `chatPullWidth/Height/Badge` / `overscrollReturn` / `topBarHudSettle`；滚动底栏与折叠 `scrollCollapse` / `disclosureSize/Float` / `topBarExpandRotate` / `topBarExpandCardEnter/Exit`。
  - 液态玻璃控件弹簧 `AppMotion.LiquidGlassControls`（`switchLift` / `liftReturn` / `switchSettle` / `sliderLift`），以及徽章入出场 `Transitions.badgePopEnter/Exit`（`0.72f` 缩放 + `MICRO` 淡入淡出）。
- **零重组物理修饰符与全局两档（普通 / 果冻）**：`Modifier.pressScaleFeedback`、`Modifier.dsCollapseRebound` 与 `Modifier.dsJellyPopupRebound` 均采用 `Modifier.Node` 绘制层变换（零重组）。「设置 → 外观 → 弹窗与卡片动效」（`ThemeManager.popupMotionStyle`）提供 **普通（`BOUNCY`）** 与 **果冻（`JELLY`，默认）** 两档（系统减少动效优先）：普通档走轻弹与克制卡片拉伸，果冻档启用非模态锚定菜单单容器变形、单胶囊搜索变形与增强卡片拉伸回弹。可点击对象卡与选择卡（`DsGroupedCard(tactile = true)`）经 `tactileCardPreset` 映射至 `DsTactilePreset`（`BOUNCY` 用 `CARD`、`JELLY` 用 `JELLY_CARD`），由 `DsTactileStretch` 驱动壳/内容分离弹性拉伸、速度继承回弹与滚动接管零过冲取消（`tactileScrollCancel`）。
- **流体弹窗同窗统一宿主（`DsFluidPopupOverlayHost`）与果冻 Container Transform V2**：所有锚点流体弹窗统一挂入 Activity 根部同窗覆盖层 `DsFluidPopupOverlayHost`，共享同一 Android Window、Choreographer VSync 与 `LayerBackdrop`。`JELLY` 档由 `dsJellyContainerClip` 与 `dsJellyContentFadeThrough` 在绘制层驱动——外壳按双轴弹簧在触发器与完整卡片间裁切圆角矩形（覆盖 9 锚点 `PopupContainerBounds`，过冲期间保持裁剪、静止后释放）；内部正文保持自然宽度不压扁，仅以 `graphicsLayer` 轻缩放（`0.95→1`）与透明度（`jellyFadeThroughContentAlpha`）做 Fade-Through，零离屏模糊分配。`DsJellySearchBarHost` 在 `JELLY` 档且未开减少动效时启用，以 `searchCancelLink` / `searchCancelClose` 弹簧伸缩单胶囊壳；无顶栏源时用自身中心胶囊；关闭时输入立即失效，锚点经 `DsPopupTriggerState` 接力回弹，`onClosed` 完成收尾。
- **浮层三种源形态与字形接力**：M05 的 `dsPopupMenuTrigger` 记录真实点击行或按钮位置与图层，并以 `DsPopupTriggerState.dragSelection` 携带按住滑选（移动超阈值前不抢滚动）。带材质按钮按真实壳落回；无底色文字/行（`BARE`）按真实内容边界外扩光学轮廓；无视觉源轻菜单用 `DETACHED` 收成无字胶囊消隐。正文围绕流体主壳中心等比缩放，收回 100ms 内平滑退场，源层 400ms 内提前回显（几何 450/500ms、中断反转延续当前几何与光学值）。
- **第三方声明与统一循环原语**：第三方动效算法声明维护在 [third_party/NOTICES.md](../../third_party/NOTICES.md)（`PopupFluidMotion.kt` 与 `LiquidLensFlex.kt`）。统一循环原语为 `repeatingFloat`、`repeatingPhase`、`statusPulseAlpha`，不可见、结束或减少动效时自动停止。

### 2. 基础交互动效（14 类）

| 编号 | 用途 | 公共入口与现有动效 |
| --- | --- | --- |
| M01 | 按压 | 三层按压体系（零重组、禁 Material 水波纹）：① **列表/设置行与全局默认**：`DsPressIndication`（`LocalIndication`）与 `Modifier.dsRowPressHighlight`（`DsPressFeedback.kt`），0ms 瞬时圆角中性高亮（默认 `radii.sm`，深白 `0.08` / 浅黑 `0.055`）、`170ms` 淡出，零缩放；② **纯字/纯图标操作**：`Modifier.dsOpacityPressFeedback`，0ms 压暗至 `TEXT_ICON_ALPHA = 0.36f` 并平滑恢复，零底色零缩放；③ **独立按钮/卡片/悬浮胶囊**：`DsTactileStretch`（`rememberDsTactileState` / `dsTactilePointer` / `dsTactileShell` / `dsTactileContent`）提供橡皮筋位移、面积保持拉伸、内容视差与触点柔光；单层控件用 `Modifier.pressScaleFeedback`（`CONTROL_SCALE = 0.985f`）；液态玻璃层按压收敛为纯高光与实时折射（`DsGlassInteraction` / `liquidGlassPress`）。`JELLY` 独立浮层与确认卡用 `dsElasticPress`。菜单滑选与长按预览用 `dsPressHighlightFill()`；触点柔光仅用黑白透明渐变，不取强调色；减少动效停用位移和缩放。 |
| M02 | 选中与取消 | `selectionEnter/Exit`、`selectionSwap`、`dsAnimatedSelectionFill`；背景和勾选共用选中状态。 |
| M03 | 展开与折叠 | 行内折叠用 `DsExpandableContent` 与 `AppMotion.disclosureRotation`（严禁用于折叠单选，边界见 [公共控件](components.md#基础控件-v1)）；顶栏「+」展开大卡片用 `DsTopBarExpandButton` + `DsTopBarExpandCard`（`topBarExpandCardEnter/Exit`、`Modifier.dsCollapsibleGap`、`LocalDsScrollToTop` 回顶；`BOUNCY`/`JELLY` 档托管双轴果冻图层与 `Modifier.dsCollapseRebound` 回弹）；侧边栏项目文件夹仅对「对话数 ≥ 2 且当前折叠」在底部露 1–2 层 `6dp` 薄边，展开时最近 3 条对话交错弹簧散开。 |
| M04 | 胶囊与容器内容切换 | `capsuleContent`、`morphSwap` / `scaleMorphSwap` 与 `DsMorphingContent` / `DsSegmentedContent`（支持 `SLIDE_MORPH` 与 `SCALE_MORPH` 两档无回弹 `SizeTransform` 同步变形切换）、`DsNestedPopupContent`、`Modifier.dsRadialGridEnter`（中心向外径向网格入场）；`searchBarSwitch`；`tickerSlide` 与 `DsRollingText`（公共前后缀静止、仅变更中段纵向滚动，支持 `alternateText` 宽锁与减少动效静态回退）。 |
| M05 | 锚点菜单 | `DsAnchoredPopup` / `DsFluidPopupOverlayHost` / `DsAnchoredPopupMotion` / `DsAnchoredChoiceRow`；同窗共享 VSync 与 `LayerBackdrop`，按 `PopupMotionStyle` 驱动双轴错相缩放（`popoverScaleX/Y`、`popoverAlpha`、`popoverClosedScale`）或 `JELLY` 单容器变形；触发胶囊经 `dsCollapseRebound` / `dsJellyPopupRebound` 回弹；同一真实触发控件（包括 Dot 顶栏、输入区、聊天气泡及文件卡片）的锚点贯穿打开至退出落点；DOT 消息菜单正文等比 `1→1.02` 浮升，顶层菜单按 `FOCUS_OPTICAL_ENTER` 时长先淡退，正文按公共 Sheet 弹簧返回，只有普通文本克隆实际测量与真实正文吻合时才隐藏源正文，长文本、语音、Markdown、流式消息保留源正文，不在关闭时改为弹窗自身中心；仅本来无物理触发源的浮层可采用自身中心锚点。子页在 `onClosed` 后复位；三点菜单绑定 `DsPopupTriggerState` / `dsFluidPopupTrigger`，需另开面板的动作在 `onClosed` 后执行。 |
| M06 | 紧凑浮层与底部面板 | `DsCompactPopoverMotion` / `DsFloatingPopover`（`popoverReveal` + `compactPopoverScaleX/Y`）；底部面板走 `AppMotion.Sheet`（`enterSpec`/`exitSpec`/`settleSpec`/`scrimAlpha`/`upwardOverdrag`），关闭回调一次，保留锚点与 IME。 |
| M07 | 模态确认与内容弹窗 | `DsConfirmDialog` / `DsModalDialog`（`modalEnter/Exit` + `Springs.modalEnter`，按钮色变走 `AppMotion.Optical.colorTransition`）；保留原生窗口生命周期。 |
| M08 | 顶部通知 | `DsNotificationCard` / `DsWindowNotificationOverlay`（`notificationEnter/Exit`）；从顶部进出，通知队列及无障碍时长不变。 |
| M09 | 页面切换 | `pageSwitch`；普通同级页面过渡。 |
| M10 | 页面推进与翻页 | `horizontalPush` / `AppMotion.Springs.pagePush`；临界阻尼物理推页，继承手势速度。非导航栈内完整页使用 `DsPagePushContent`：每个移动目的页携带自己的 `DsPageFrame`（不透明画布与材质源），在共同视口裁切；旧页不能透叠到新页，也不再接收当前页的返回事件。 |
| M11 | 预测返回 | `AppPageNavDisplay` / `predictivePopForStyle`（`BackTransitionStylePrefs` 锁 `BackTransitionStyle.RECEDE_CARD` 微缩退让），提交退场走 `AppMotion.Springs.predictiveBackCommit` / `Ios27Motion.dragBackReleaseSpring`；见 [页面级预测返回](#页面级预测返回)。 |
| M12 | 侧栏进出 | `sidePanelEnter/Exit`；拖动时用真实手势进度。 |
| M13 | 侧栏及浮层遮罩 | `sidePanelScrimEnter/Exit`；与所属面板同步，退出结束再卸载。 |
| M14 | 多选操作栏 | `DsSelectionToolbar`（`selectionBarEnter/Exit`）；进入多选态时禁止硬切整条 ActionMode，悬浮圆钮原地旋切（`← ↔ ×`），中心标题原地弹簧展开为「已选 N 项」毛玻璃胶囊，底栏原位变形为批量操作栏，退出原路回弹。 |

浮层结构见 [操作浮层](components.md#操作浮层与底部操作面板)，Tooltip 见 [Tooltip 与统一交互反馈](#tooltip-与统一交互反馈)，表单与确认见 [基础控件](components.md#基础控件-v1)。

### 3. 公共组件动效（6 类）

| 编号 | 用途 | 统一引用 | 规格来源 |
| --- | --- | --- | --- |
| M15 | 分段滑动选择 | `DsSlidingSelector` / `DsAdaptiveSlidingSelector` / `DsSlidingPillGlassOverlay` | [基础控件](components.md#基础控件-v1)：双边缘位置弹簧 + `LiquidLensFlex`（480Hz 子步积分），按压/拖动浮起折射，绘制层更新 |
| M16 | 列表变化 | `dsObjectItemMotion` / `AppMotion.Springs.listRowEnter`（稳定 key） | 聊天普通项淡入；行展开用 `Springs.listRowEnter`；新发气泡与补充指令卡用 `dsMessageSendEnter`（`AppMessageEnterMotion`）；Agent 状态行与流式思考用 `dsAgentStatusEnter`（预留高度、最多等 `STATUS_RELAY_MAX_WAIT_MS = 120ms` 重叠接力）。发送、流式、输入栏与 IME 共用尾部锚点 |
| M17 | 圆形未知加载 | `DsActivityIndicator` / `DsLoadingRow` / `DsBlockScanIndicator` | [圆形加载与未知时长任务](feedback.md#圆形加载与未知时长任务)：单弧伸缩旋转 / 3 柱块扫描 |
| M18 | 未知时长进度 | 统一收敛至 `DsLoadingRow` / `DsActivityIndicator` | [圆形加载与未知时长任务](feedback.md#圆形加载与未知时长任务)：不绘往复滑条，统一旋转加载指示 |
| M19 | 确定进度（横条、圆环） | `DsProgress` / `DsProgressRing` / `DsTransferProgress` | [进度规范](feedback.md#横向进度与确定进度圆环)：平滑追随真实进度 |
| M20 | 骨架屏 | `dsSkeletonBrush` / `Modifier.dsSkeletonFill` / `DsSkeletonLine` | [骨架屏](feedback.md#骨架屏)：同区域共享流光与时钟 |

### 4. 专用动效（8 类）及原生边界

| 编号 | 用途 | 归属与行为 |
| --- | --- | --- |
| S01 | Agent 实时状态流光 | `AgentWorkingSpinner` 与底部收缩液态玻璃胶囊共享 `agentLabelShimmer` 水平流光，禁用呼吸光晕圆点 |
| S02 | Agent 运行胶囊 | 由真实运行阶段驱动，不用动画模拟进度 |
| S03 | 输入框流光 | 聊天输入组件；保留主题与执行状态契约 |
| S04 | 滚动边缘回弹与过拉触发 | `BouncyOverscroll`（`overscrollReturn`）与 `DsOverscrollActionContainer`（滚至边界继续拖拽浮出进度环与 `DsRollingText`，跨过 100% 阈值触感轻弹、松手执行，适用于聊天新建对话与 Diff/阅读器上拉切下一文件） |
| S05 | 聊天顶栏滑动胶囊 | `ChatTopBarGestureSwipeCapsule`；横滑切换 Agent，下拉打开运行面板；减少动效不播首次轻推引导 |
| S06 | 消息右滑引用 | `ChatGestures`；真实拖动、阈值触感、弹性归位 |
| S07 | 消息侧边定位器 | 聊天手势导航；滚动时刻度与短条双向伸缩，拖动预览沿顶角展开（`FAST` 进入、`MICRO` 退出），松手按稳定节点立即跳转 |
| S08 | 360° 跟手弹性拉伸 | `DsTactilePhysics`（`rubberBand2D` + `computeContinuousStretch`）与 `dsPopupOvershootStretch` 驱动锚点浮层、顶栏胶囊、卡片与弹窗 360° 连续拉伸与松手回弹 |

普通开关、滑杆、单选、输入焦点、键盘、`ModalBottomSheet`、`AlertDialog`、`SnackbarHost`、下拉刷新、媒体/编辑器/终端保留原生交互与无障碍机制。崩溃页吉祥物保留专用绘制（`AppMotion.Durations.CRASH_BOB_HALF_CYCLE` / `CRASH_STAR_CYCLE` / `CRASH_BLINK_CYCLE` / `CRASH_DROP_CYCLE`）。

### 5. 浮层补充动效与预测返回

M17–M20 尺寸与周期见 [反馈与加载](feedback.md#反馈加载折叠与状态)；循环在不可见、退出或完成时自动停止，减少动效自动降级。

| 场景 | 定稿规格 |
| --- | --- |
| 顶部通知退出 | 使用 M08，`SnackbarHost` 保留原生队列、超时与无障碍 |
| Tooltip | 复用 M05 锚点缩放及淡入淡出，见 [Tooltip 与统一交互反馈](#tooltip-与统一交互反馈) |
| 小型浮窗预测返回 | 系统手势进度驱动向触发锚点缩回（缩放 `1→0.82`、透明度 `1→0`）；取消恢复原态，确认后不重播退出动画 |
| 全屏图片预览预测返回 | 随手势连续缩放位移至真实来源缩略图，背景与工具栏同步淡出；无可见缩略图回退 M11 |

### 页面级预测返回

- 常驻全屏页、设置根页与全屏聊天历史共享 `rememberAppPredictiveBackProgress`；前景随手势横移并绕中心等比缩放（`1→0.965`），历史按抽屉起始侧退出。手势复用 `AppMotion.PageBackCurve`，松手速度由 `PageBackMotion` 映射；提交退场走 `AppMotion.Springs.predictiveBackCommit`（`IOS_PARALLAX` 走 `Ios27Motion.dragBackReleaseSpring`），取消走 `AppMotion.Springs.predictiveBackCancel`，系统确认后仅退出一次。
- 设置子页由 Navigation 3 决定确认和复位；普通侧栏与 IDE 侧栏保留原生交互；减少动效时禁用预测缩放和位移。只测量参与预览的页面，绘制状态放 `draw`/`graphicsLayer` 内读取避免逐帧重组。

### 焦层分层入场、主信息区形态切卡与中心径向展开（M04 扩展规范）

用于全屏焦层打开、核心信息区切卡/步骤流转，以及贴纸/空镜/头像/色板等高密度视觉矩阵，**不改动任何着色器、模糊或 `DsLiquidGlass` 材质渲染**：

- **全屏焦层分层入场（A 类，`rememberDsFocusOverlayState` + `DsFullScreenDialog(focusOverlayMotion = …)` + `Modifier.dsFocusOverlayLayer`）**：通过 `DsFocusOverlayLayer`（`BACKDROP` / `TOP_BAR` / `BODY` / `BOTTOM_DOCK`）统一驱动，全量在 `graphicsLayer` 内读取（零重组）。底层原页面保持静止（不缩放、不位移）；暗场/纯净背景原地快淡入（`AppMotion.Durations.FOCUS_OPTICAL_ENTER = 115ms`）；前景顶栏（`+64dp`）、主体区（`+78dp` + `0.91f→1f` 微缩放）、底栏（延迟 `45ms`、`+92dp`）由临界阻尼物理弹簧 `AppMotion.Springs.focusLayerFloat`（`DampingRatioNoBouncy, stiffness = 220f`）无回弹缓停；点击关闭调用 `focusMotion.dismiss(onDismiss)` 执行 `AppMotion.Durations.FOCUS_EXIT_DURATION = 165ms` 不对称干脆退场（由同一窗口所有者保证关闭回调最多一次；系统预测返回手势直通关闭，不重复播放 A 类退场；仅 A 类窗口禁用原 M07 窗口动画和额外系统暗场，其他窗口不变）。已接入全屏图片、共享聊天只读查看器、浏览器接管页（正文通过同步位图快照层承接 A 类入退场，`AndroidView(WebView)` 本体不挂 `graphicsLayer` 透明度/缩放，定稳后无缝切回真页）、文本选择/Markdown 文档/产物/归档/代码与 Git Diff 查看器、截图标注、聊天搜索、轨迹/Review、功能指南与内置提示词等纯 Compose 全屏焦层，各层独立，不对整页与其子层叠加 alpha；包含可能挂载原生/互动内容的子树保持原生视图本体静止，不额外解析消息。
- **主信息区轻盈形态切卡（B2，`DsMorphSwapStyle.SCALE_MORPH`）**：复用 `DsMorphingContent` / `DsSegmentedContent` + `AppMotion.Transitions.scaleMorphSwap`。入场以 `FOCUS_OPTICAL_ENTER` 光学淡入叠加 `AppMotion.Springs.centerContentMorph`（`0.92f→1f` 临界阻尼缩放）与 `AppMotion.Springs.centerContentOffset` 短距上浮（`+height/18`，限幅 `12..42px`），退出走 `STAGE_EXIT_FADE` + `0.96f` 轻缩，退场内容保留视觉但不再接收用户交互，并保持单次 `SizeTransform(clip = true)`。适用于引导页步骤切换、视频工作室文稿/分镜切换、草稿本地/云端切换、统计看板维度切换、一次性配对码显隐等低中频核心信息区。
- **中心向外径向展开（B1，`Modifier.dsRadialGridEnter` + `rememberDsRadialWaveTracker`）**：按网格单元到中心点的欧氏距离计算错峰延迟（每环 `RADIAL_RING_STEP_MS = 42ms`，硬上限 `RADIAL_MAX_STAGGER_MS = 180ms`），由 `AppMotion.Springs.radialCellReveal` 驱动并在 `graphicsLayer` Lambda 内读取 `alpha` 与 `0.62f→1f` 缩放（零重组、不阻塞点击）；单次入场最多对开头 16 个单元启用，头像懒网格仅对初始入场窗口内实际挂载的单元启用，已启动的单元不强行截断；色板依据真实容器宽度计算列数，`AgclioDesign.reducedMotion` 开启时立即静态直出。适用于视频贴纸/空镜网格、DOT 头像网格、外观强调色板、浏览器多标签概览与热力图矩阵。
- **同屏切换不重复加载与不重播铁律**：① 凡存在同屏多分类/多 Tab 切换或可滚动网格，使用 `rememberDsRadialWaveTracker()` + `rememberDsRadialWaveEnabled`，只记录当前真实非空分类首次进入及挂载格的入场资格，快速切走或减少动效也不重播；回到已看分类、滚回顶部、搜索结果更新不重播，真正关闭后再次打开新窗口可播；② `DsMorphingContent`（`SCALE_MORPH`）只包裹真正变化的内容子槽位，严禁包裹静态外框、标题/分段控件或带初始化数据拉取 `LaunchedEffect` 的宿主，确保同屏切换只做轻量过渡、绝不重复加载或整卡重绘。
- **严格禁止落点红线**：
  1. 严禁包裹任何 `AndroidView(WebView)`（如 `MermaidFullscreenDialog`、`RunScreen` / `DesignPreviewPanel` 的 Web/Flutter 预览、`VideoTrendBrowserSheet` 浏览器分支）、原生代码编辑器（`CodeEditorView`）、嵌入式终端（`LocalTerminalContent`）及视频实时解码预览画布/封面实时 `previewBitmap`。
  2. 严禁用于高频聊天消息流气泡、`/` 斜杠指令逐字过滤、普通设置多级推入（`AppPageNavDisplay`）、滑块实时拖拽行，以及 `AppearanceMaterialSection` 材质切换区。

### 6. 热路径与验收

- 动效从 `AppMotion` 引用，不新增局部硬编码；平台例外按 [治理规范](governance.md#公共组件治理与验收范围) 标注。
- 应用请求设备峰值刷新率；高频动画、滚动与按压状态读取必须延迟到 `draw` 或 `graphicsLayer` Lambda 内，禁止在 Composable 顶层逐帧触发重组；键盘避让与路由过渡可用 `DsKeyboardInsetHold` / `dsHeldImePadding` 与 `DsRouteMotionHold`。 聊天底部与消息留白共享布局阶段的有效 IME/导航栏边界；只在内容高度实际变化时更新测量。跟随最新消息时，在列表测量前用本帧可用高度与上次布局的尾项末端比较，仅在新边界将覆盖尾项时提前请求锚定。键盘收起、短对话仍能放下、拖动或惯性滑动期间不因键盘变化请求滚动。
- 聊天自动网页预览的候选路径在后台解析消息时计算，滚动重入不重复扫描回复正文。滑动中只判断当前预览是否仍与视口相交，停稳后再共享可见范围并按需准备相邻项。

### Tooltip 与统一交互反馈

图标说明用公共 Tooltip，锚定触发点；不抢长按菜单、文本选择与拖拽，离开或操作后关闭，长说明进详情或指南。触觉只反馈真实位置或状态变化，同一次不重复；禁用项不反馈，完成提示尊重用户开关，危险动作不用振动代替确认。
