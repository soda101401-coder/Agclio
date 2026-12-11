# 交互与动效

[返回 UI 标准索引](../ui-design-system-v1.md)

## Agclio Motion System V1

20 类公共动效（M01–M20）与 8 类专用动效（S01–S08）按语义索引；具体几何及交互由对应子规范定义。

### 1. 全局动效令牌

唯一公共参数入口：core-designsystem 的 `AppMotion`，主题通过 `AntiGemDesign.reducedMotion` / `LocalReducedMotion` 提供系统减少动效状态。

| 时间令牌 | 毫秒 | 用途 |
| --- | --- | --- |
| INSTANT | 0 | 减少动效、即时状态 |
| MICRO | 110 | 轻反馈、快速退出 |
| FAST | 160 | 选中、淡入、收起 |
| NORMAL | 220 | 常规展开、切换 |
| EMPHASIZED | 300 | 侧栏、强调性过渡 |
| SLOW | 380 | 较慢的复杂过渡 |

AppMotion.Easings：Standard（0.2,0,0,1）、EmphasizedDecelerate（0.05,0.7,0.1,1）、EmphasizedAccelerate（0.3,0,0.8,0.15）。Springs：snappy（0.74/950）、gentle、pressFeedback（0.62/680）、jellyLead（0.68/980）、jellyTrail（0.72/480），数值为 damping/stiffness。跟手手势、物理回弹与循环保留各自契约。

AppMotion.Durations：刷新 800ms/圈，状态圆点 850ms/单程（完整呼吸 1700ms），版本标记 1600ms/圈，输入框流光 3200ms/圈、呼吸 2200ms/单程；运行胶囊弧线旋转 1000ms、呼吸 1600ms、完成变形 640ms（520−110+230ms）。

状态圆点和刷新使用 statusPulseAlpha/refreshRotation；M17、M18、S01 复用 repeatingPhase；M20 共享 dsSkeletonBrush，由绘制阶段读取动画状态。S02 由绘制/graphicsLayer 读取进度；S03 按尺寸和配置缓存画刷、逐帧更新矩阵及透明度。回弹复用 Springs.overscrollReturn。

M07 原生窗口与 Compose 使用 Standard 淡入退出、EmphasizedDecelerate 进入缩放。

### 2. 基础交互动效（14 类）

以下列出当前公共实现的参数和引用入口；尚需校准的动效不视为已通过真机确认。选中反馈包含颜色、勾选和出现/消失。

| 编号 | 用途 | 公共入口与现有动效 |
| --- | --- | --- |
| M01 | 按压 | 主题通过 `LocalIndication` 注入 `DsPressIndication`，以均匀遮罩替代扩散式水波纹，严格跟随宿主裁剪轮廓、不溢出。统一使用 `AppMotion.Press`：`HIGHLIGHT_ALPHA_DARK/LIGHT` 0.08/0.06，复合玻璃胶囊 `CAPSULE_HIGHLIGHT_ALPHA` 0.055；`Durations.PRESS_HIGHLIGHT_IN/OUT` 为 50/150ms（FastOutSlowInEasing，松手与取消均淡出）。悬浮控制层（输入栏悬浮添加/发送/停止/模型胶囊、工作区及抽屉悬浮操作胶囊、主操作按钮）通过 `pressScaleFeedback` 微缩至 `CONTROL_SCALE=0.95`、透明度至 `CONTROL_ALPHA=0.88`；内容列表、设置行及消息静态辅助图标仅高亮、不缩放；明确需要交互感的大面积可点卡片微缩至 `SURFACE_SCALE=0.98` 并高亮。松手复用 `Springs.pressFeedback`，减少动效时取消回弹；业务不独立调用 `ripple()` 或重复实现高亮、缩放及透明度动画。 |
| M02 | 选中与取消 | selectionEnter/Exit（FAST/MICRO）；公共选中色与勾选组件；dsAnimatedSelectionFill 统一选中背景过渡（FAST），菜单、对象列表、选择行、预设卡与模型选择行共享 |
| M03 | 展开与折叠 | DsExpandableContent / expand、collapse；展开使用可中断弹簧（damping 0.86 / stiffness 650）、收起 FAST、透明度 FAST/MICRO；公共设置行、折叠标题与 Agent 工具调用卡的箭头统一使用 AppMotion.disclosureRotation（0→90°、FAST） |
| M04 | 胶囊内容切换 | capsuleContent；淡入 FAST、0.96 起始缩放、snappy、淡出 MICRO |
| M05 | 锚点菜单 | DsAnchoredPopup / DsAnchoredPopupMotion / popoverEnter、popoverExit；历史菜单与工作区浮层共享过渡组件，保留各自定位及退出宿主；以真实锚点为中心从 0.82 缩放，淡入 FAST、淡出 MICRO；阴影与位移同步 |
| M06 | 紧凑浮层 | DsCompactPopoverMotion / DsFloatingPopover / popoverReveal；附件菜单、模型快捷卡共享 8dp 显隐过渡与单次关闭回调，入 FAST、出 MICRO；保留各自锚点及 IME 策略 |
| M07 | 模态确认与内容弹窗 | DsConfirmDialog / DsContentDialog；modalEnter 采用 0.92→1 物理弹簧浮起（damping 0.76 / stiffness 700）与 FAST 淡入，modalExit 保持 MICRO 干脆收起；原生窗口由 DsModalDialog、DsConfirmDialog 与 DsContentDialog 复用对应 M07 窗口资源，保留原生 Dialog 生命周期 |
| M08 | 顶部通知 | DsToastNotice / notificationEnter、notificationExit；从上方进入（高度 1/4），位移 NORMAL、淡入 FAST；向上退出同等位移并淡出 FAST（160ms） |
| M09 | 页面切换 | pageSwitch；淡入 FAST、0.985 起始缩放 NORMAL、淡出 MICRO |
| M10 | 页面推进与翻页 | horizontalPush；方向随前进/后退，入 NORMAL、出 FAST，配合透明度 |
| M11 | 预测返回 | AppPageNavDisplay / predictivePop；系统手势驱动不透明前景 1→0.90 并向手势方向位移，底页静止，设备四角裁剪，取消可逆 |
| M12 | 侧栏进出 | sidePanelEnter/Exit；整幅横向覆盖层入 EMPHASIZED、出 NORMAL；拖动侧栏由既有手势进度驱动 |
| M13 | 侧栏及浮层遮罩 | sidePanelScrimEnter/Exit；与所属侧栏进入退出同步，宿主保留至退出完成 |
| M14 | 多选操作栏 | DsSelectionToolbar / selectionBarEnter/Exit；半高度位移，入 NORMAL、出 FAST，配合透明度 |

浮层结构见[操作浮层](components.md#操作浮层与底部操作面板)，Tooltip 见[统一交互反馈](#tooltip-与统一交互反馈已确认)，表单与确认见[基础控件](components.md#基础控件-v1设计定稿)。

### 3. 公共组件动效（6 类）

| 编号 | 用途 | 统一引用 | 规格来源 |
| --- | --- | --- | --- |
| M15 | 分段滑动选择 | DsSlidingSelector | [基础控件](components.md#基础控件-v1设计定稿)：点击/拖动、Springs.jellyLead/jellyTrail 双边缘液态果冻物理、体积守恒纵向微压扁与 VelocityTracker 速度接力；指示块与材质同步 |
| M16 | 列表插入、删除、位置变化 | dsObjectItemMotion、稳定 key | [列表](components.md#顶栏列表与多选)：位置回弹、删除淡出；聊天流式列表使用 appearanceOnly，仅入场淡入，避免工作行与回复重叠；发送以可渲染消息为切换依据，会话内滚动状态保持稳定，发送、流式内容及输入栏/IME 尺寸变化共用尾部锚点定位，用户拖动或定位历史时暂停跟随；排序保留业务手势 |
| M17 | 圆形未知加载 | DsActivityIndicator / DsLoadingRow | [圆形加载](feedback.md#圆形加载已确认)：Fluent 单弧伸缩旋转 |
| M18 | 横向未知进度 | DsIndeterminateTrack | [进度规范](feedback.md#横向进度与确定进度圆环已确认)：往复式活动指示 |
| M19 | 确定进度（横条、圆环） | DsProgress / DsProgressRing；上下文胶囊轮廓保留专用几何 | [进度规范](feedback.md#横向进度与确定进度圆环已确认)：平滑追随真实进度 |
| M20 | 骨架屏 | dsSkeletonBrush / DsSkeletonLine | [骨架屏](feedback.md#骨架屏已确认)：同区域共享流光与时钟 |

### 4. 专用动效（8 类）及原生边界

| 编号 | 用途 | 归属与行为 |
| --- | --- | --- |
| S01 | Agent 思考与执行呼吸圆点 | `AgentWorkingGlyph`；16dp、1900ms 呼吸及扩散光晕循环 |
| S02 | Agent 运行胶囊 | TurnStatusPill / AgentRunSnapshot；呼吸弧线、完成勾选变形，由真实阶段驱动；专用缓动由 AppMotion.Easings.RunArcBreathing / RunCompletionPop 管理 |
| S03 | 输入框流光 | 聊天输入组件；保留主题与现有执行状态契约 |
| S04 | 滚动边缘回弹 | BouncyOverscroll；由真实滚动和物理参数驱动 |
| S05 | 悬浮导航拖动与吸附 | FloatingSwitcherWidget；跟手移动、吸附与取消 |
| S06 | 消息右滑引用 | ChatGestures；真实拖动、阈值触感、弹性归位 |
| S07 | 消息侧边定位器 | 聊天手势导航；滚动显隐、拖动预览（固定宽度、顶部锚定、FAST 高度过渡、文字即时更新）、稳定节点跳转 |
| S08 | 聊天顶部环境光 | `rememberDsAmbientGlow` / `AppMotion.Durations.TOP_AMBIENT_GLOW_CYCLE`；品牌主光与暖灰辅光双椭圆弥散，AGSL 连续衰减及静态微量抖色，18 秒往复；空白页和执行中流动，阅读时停在当前相位，减少动效时静态；不改变顶栏布局与手势联动 |

普通开关、滑杆、单选、输入焦点、键盘、ModalBottomSheet、AlertDialog、SnackbarHost、下拉刷新、媒体/编辑器/终端保留原生交互和无障碍机制。崩溃页吉祥物保留专用绘制，使用 AppMotion.Durations.CRASH_*。

### 5. 引用与迁移

业务通过公共组件或 AppMotion 消费真实状态与手势；退出和回调保持同步，材质、阴影及内容共享进度。循环在不可见、退出或完成时停止；减少动效时使用静态、即时或平台降级方式。

M17–M20 的专用尺寸、周期见[反馈与加载](feedback.md#反馈加载折叠与状态)；验收重点包括自定义尺寸、不可见生命周期，以及 M07/M08/M11/M13 的窗口、退出、预测返回与遮罩。
#### 浮层补充动效（已确认）

| 场景 | 定稿规格 |
| --- | --- |
| 顶部通知退出（A） | 使用 M08，保留通知队列 |
| Tooltip（B） | 复用 M05 的锚点缩放及淡入淡出，见[Tooltip](#tooltip-与统一交互反馈已确认) |
| 小型浮窗预测返回（A） | 系统手势进度驱动向实际触发锚点缩回，缩放 1→0.82、透明度 1→0；取消恢复原态，确认后仅关闭浮层，不重播退出动画 |
| 全屏图片预览预测返回（B） | 图片从当前显示区域随手势连续缩放、位移至真实来源缩略图，背景与工具栏同步淡出；取消恢复原始查看状态。无可见来源缩略图时使用已有 M11；普通全屏阅读和视频不改变现有交互契约 |
### 6. 管理与验收

调整全局节奏修改 AppMotion，专项行为修改公共组件或宿主。动效审计沿用[公共组件管理与预览](governance.md#公共组件管理与预览)，新增局部数字 tween、CubicBezierEasing 和数字 spring 参数受差异门禁约束，已注明原生契约的调用除外。公共动效预览使用 FeedbackControlsPreview、InteractionPreview、DsSlidingSelectorPreview。重点验证快速重复触发、手势取消/反向、IME、系统返回、遮罩、回调唯一性与循环停止。

### 页面级预测返回

页面级 M11 使用实体卡片缩放与位移，前景保持完全不透明、由 100% 缩小至 90%，底页保持原位和原尺寸，不做淡入淡出或主动下沉。

常驻页面和设置根页复用 `rememberAppPredictiveBackProgress`：横向预览最大为 (宽度 / 20 − 8dp)，不小于零；纵向仅响应实际触点变化（110dp 响应尺度，最大取 24dp 与可用高度 / 20 − 8dp 的较小非负值），共用减速进度曲线，手势进度可逆，停手时不自动推进，反向拖回边缘后仍保留同一预览。

系统确认后卡片继续沿手势方向离开（宽度 112%），取消时原路复位；收尾使用刚度 500 的无过冲弹簧和限制为每秒 1.6 进度单位的近期速度。系统独立决定确认或取消，不设置应用级返回阈值。公共宿主失效或新手势开始时撤销旧手势的预览所有权，旧收尾不得再更新页面或提交返回。

设置子页的 Navigation 3 1.0.1 共用 300ms 基准、90% 缩放、减速曲线和按窗口密度换算的 8dp 边距；整个可寻址过渡仅限预览位移，框架负责确认后移除前景以及取消复位。该版本不能在同一 seek 过渡中独立提供确认后的全幅退出动画或纵向触点跟随。

页面裁剪统一使用 core-designsystem 的 rememberDevicePageShape，由主题宿主按当前窗口共享监听及缓存，读取 WindowInsets 的四个物理圆角（像素），保持左右实际位置并随页面缩放；窗口布局或配置变化时更新（相同 Insets 不重建形状），系统明确无圆角时保留直角，仅未取得 Insets 时使用公共 sheet 圆角。Navigation 3 在每个目的页面缩放前裁剪，常驻页面仅在预测手势中裁剪。

手势进度直接写入 Float 状态，由前景 graphicsLayer 读取；主工作区仅订阅是否正在预览的派生布尔值，不逐帧重组页面；仅确认与取消使用动画驱动。常驻宿主保持下一返回目标预先测量，在固定尺寸下仅跳过其他不可见且非预览页面的子树测量，聊天会话显示状态轮询与运行详情计时仅在前台页面可见时执行；后台任务、会话数据和通知不受影响。

设置分区首先接入，标题与正文同层过渡，继续沿用原有 `SettingsSection.parent` 返回语义；减少动态效果时禁用预测缩放和位移。主工作区和设置根页使用 core-navigation 的 `rememberAppPredictiveBackProgress` 与同一 M11 缩放令牌；主工作区仅预览上一常驻页面，确认后才提交返回，设置根页确认后不重复播放覆盖层退出动画。

聊天与 IDE 的 Material 3 侧栏使用同一个 `drawerState` 接入原生预测返回。Manifest 显式启用系统预测返回，不改变 targetSdk。会话历史、独立全屏窗口及其他浮层的手势优先级与预览仍需逐项验证。

真机检查：左右边缘拖动、停留与反向撤销、快速确认、连续返回、页面标题同步、父级滚动状态、系统返回键、减少动效、弹窗优先级。

### 公共动效覆盖

右侧全屏覆盖层与产物侧栏使用 sidePanelEnter/Exit，遮罩和侧栏同时退出后卸载。SettingsSubPage 保留独立全屏 Dialog 窗口；与 AppPageNavDisplay 整合须核对导航栈、保存/取消、IME、长任务。SnackbarHost 保留队列、超时和无障碍时长，视觉进出采用 M08。其余见[全局动效](#agclio-motion-system-v1)。

### Tooltip 与统一交互反馈（已确认）

无文字图标的简短操作说明采用公共 Tooltip：紧凑圆角实体浮层、主题可读前景、轻微阴影、不带尖角，靠近触发对象并按可用空间调整位置。长按、鼠标悬停及键盘焦点按平台能力触发；离开、取消或执行操作后关闭。存在长按菜单、文本选择或拖拽时优先保留原有业务手势，Tooltip 不抢占其所有权。复用 M05 的锚点缩放和淡入淡出，在公共层统一补齐 Tooltip 契约；说明较复杂时使用既有详情或指南入口。

按压反馈遵循 M01。长按、拖拽拾取与跨越有效位置、滑动选择器实际切换选项时使用系统轻触觉反馈，同一次状态变化不重复振动；任务完成仅在重要任务及用户已启用的反馈设置下触发。危险操作不额外以振动代替明确确认。禁用状态无按压动效及触觉反馈。统一遵循系统触觉设置、减少动效及既有通知反馈开关，复用公共交互能力，不在业务页面定义独立振动参数。
