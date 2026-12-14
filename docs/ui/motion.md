# 交互与动效

[返回 UI 标准索引](../ui-design-system-v1.md)

## Agclio Motion System V1

20 类公共动效（M01–M20）与 7 类专用动效（S01–S07）按语义索引；具体几何及交互由对应子规范定义。

### 1. 全局动效令牌

时间、缓动、弹簧及循环参数只查 `AppMotion`；页面从主题读取 `AgclioDesign.reducedMotion`，不复制数字。跟手、回弹及循环沿用所属公共组件的契约。

- 常用原语：`standardTween`、`AppMotion.Springs`（通用 `snappy`/`gentle`、按压 `pressFeedback`/`tactileHighlightEnter/Exit`/`liquidGlassPress`、胶囊与果冻 `capsuleStretchX/Y/Velocity`/`jellyLead/Trail`、下拉与回弹 `chatPullWidth/Height/Badge`/`overscrollReturn`、折叠 `disclosureSize/Float`）。
- 统一循环原语：`repeatingFloat`、`repeatingPhase`、`statusPulseAlpha`，替代各页散落的 `rememberInfiniteTransition`；不可见、结束或减少动效时自动停止。

### 2. 基础交互动效（14 类）

| 编号 | 用途 | 公共入口与现有动效 |
| --- | --- | --- |
| M01 | 按压 | `DsPressIndication` / `AppMotion.Press` / `Modifier.pressScaleFeedback`（`Modifier.Node` 级无重组反馈）：高光裁在轮廓内，可叠加触点柔光，不用水波纹。静态行不缩放；悬浮胶囊及滑选指示可轻弹，减少动效时停用位移和缩放。 |
| M02 | 选中与取消 | `selectionEnter/Exit`、`selectionSwap`、`dsAnimatedSelectionFill`；背景和勾选共用选中状态。 |
| M03 | 展开与折叠 | `DsExpandableContent` 与 `AppMotion.disclosureRotation`；可中断，不丢用户展开状态。 |
| M04 | 胶囊与容器内容切换 | `capsuleContent`（同一胶囊内切换）、`morphSwap`（分段 Tab / 底部面板 / 浮层同步容器变形与内容切换）、`searchBarSwitch`、`tickerSlide`。 |
| M05 | 锚点菜单 | `DsAnchoredPopupMotion`；围绕真实锚点缩放，同步阴影和位移。 |
| M06 | 紧凑浮层与底部面板 | `DsCompactPopoverMotion` / `DsFloatingPopover`（`popoverScale/Alpha`、`popoverReveal`）；底部面板走 `AppMotion.Sheet`（`enterSpec`/`exitSpec`/`settleSpec`/`scrimAlpha`/`upwardOverdrag`）。关闭回调一次，保留锚点与 IME。 |
| M07 | 模态确认与内容弹窗 | `DsConfirmDialog` / `DsContentDialog` / `DsModalDialog`；统一显隐，保留原生窗口生命周期。 |
| M08 | 顶部通知 | `DsToastNotice`；从顶部进出，通知队列及无障碍时长不变。 |
| M09 | 页面切换 | `pageSwitch`；普通同级页面过渡。 |
| M10 | 页面推进与翻页 | `horizontalPush` / `pagePush`；按前进或后退方向移动。 |
| M11 | 预测返回 | `AppPageNavDisplay` / `predictivePopForStyle`（配合 `BackTransitionStyle`）；见[页面级预测返回](#页面级预测返回)。 |
| M12 | 侧栏进出 | `sidePanelEnter/Exit`；拖动时用真实手势进度。 |
| M13 | 侧栏及浮层遮罩 | `sidePanelScrimEnter/Exit`；与所属面板同步，退出结束再卸载。 |
| M14 | 多选操作栏 | `DsSelectionToolbar`；按选中状态升起或收起。 |

浮层结构见[操作浮层](components.md#操作浮层与底部操作面板)，Tooltip 见[统一交互反馈](#tooltip-与统一交互反馈已确认)，表单与确认见[基础控件](components.md#基础控件-v1设计定稿)。

### 3. 公共组件动效（6 类）

| 编号 | 用途 | 统一引用 | 规格来源 |
| --- | --- | --- | --- |
| M15 | 分段滑动选择 | DsSlidingSelector | [基础控件](components.md#基础控件-v1设计定稿)：双边缘果冻物理，点击/拖动、指示块与材质同步 |
| M16 | 列表变化 | `dsObjectItemMotion`，稳定 key | 聊天仅淡入；以可渲染消息切换，发送、流式、输入栏及 IME 共用尾部锚点。手动拖动或定位历史时暂停跟随。 |
| M17 | 圆形未知加载 | DsActivityIndicator / DsLoadingRow | [圆形加载](feedback.md#圆形加载已确认)：Fluent 单弧伸缩旋转 |
| M18 | 横向未知进度 | DsIndeterminateTrack | [进度规范](feedback.md#横向进度与确定进度圆环已确认)：往复式活动指示 |
| M19 | 确定进度（横条、圆环） | DsProgress / DsProgressRing；上下文胶囊轮廓保留专用几何 | [进度规范](feedback.md#横向进度与确定进度圆环已确认)：平滑追随真实进度 |
| M20 | 骨架屏 | dsSkeletonBrush / DsSkeletonLine | [骨架屏](feedback.md#骨架屏已确认)：同区域共享流光与时钟 |

### 4. 专用动效（7 类）及原生边界

| 编号 | 用途 | 归属与行为 |
| --- | --- | --- |
| S01 | Agent 思考与执行呼吸圆点 | `AgentWorkingGlyph`；呼吸与扩散，结束或减少动效时静态。 |
| S02 | Agent 运行胶囊 | 由真实运行阶段驱动，不用动画模拟进度 |
| S03 | 输入框流光 | 聊天输入组件；保留主题与现有执行状态契约 |
| S04 | 滚动边缘回弹 | BouncyOverscroll；由真实滚动和物理参数驱动 |
| S05 | 聊天顶栏滑动胶囊 | `ChatTopBarGestureSwipeCapsule`；横滑切换 Agent，下拉打开运行面板。减少动效时不播首次轻推引导。 |
| S06 | 消息右滑引用 | ChatGestures；真实拖动、阈值触感、弹性归位 |
| S07 | 消息侧边定位器 | 聊天手势导航；滚动显隐、拖动预览（固定宽度、顶部锚定、FAST 高度过渡、文字即时更新）、稳定节点跳转 |

普通开关、滑杆、单选、输入焦点、键盘、ModalBottomSheet、AlertDialog、SnackbarHost、下拉刷新、媒体/编辑器/终端保留原生交互和无障碍机制。崩溃页吉祥物保留专用绘制，使用 AppMotion.Durations.CRASH_*。

### 5. 引用与迁移

业务通过公共组件或 AppMotion 消费真实状态与手势；退出和回调保持同步，材质、阴影及内容共享进度。循环在不可见、退出或完成时停止；减少动效时使用静态、即时或平台降级方式。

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

- 前景不透明并跟手缩放、位移；底页不动，裁剪按设备四角。停手不自动推进，反向可撤销；系统决定确认/取消，旧手势不得影响新手势。
- 支持多风格切换（`BackTransitionStyle`：`IOS_PARALLAX` 视差滑出、`RECEDE_CARD` 微缩退让、`VERTICAL_SHEET` 下拉收起，由 `BackTransitionStylePrefs` 持久化），手势曲线与落位统一使用 `AppMotion` 的 `predictiveBackProgress`/`Scale`/`TranslationX`/`PreviewOffset` 及 `predictiveBackSettle`/`Cancel`。
- 常驻页面共享 `rememberAppPredictiveBackProgress`。Navigation 3 设置子页由框架处理确认和复位，不另播退出；聊天与 IDE 侧栏保留原生预测返回。减少动效时禁用缩放/位移。
- 只测量参与预览的页面，读取绘制状态避免逐帧重组。

### 公共动效覆盖

全屏侧栏和遮罩同步退出后卸载；独立设置弹窗保留自己的返回、保存、取消与 IME。SnackbarHost 保留原生队列、超时及无障碍，只复用 M08 视觉。

### Tooltip 与统一交互反馈（已确认）

图标说明用公共 Tooltip，锚定触发点；不抢长按菜单、文本选择与拖拽，离开或操作后关闭。长说明进入详情或指南。

触觉只反馈真实位置或状态变化，同一次不重复；禁用项不反馈，完成提示尊重用户开关。危险动作不能用振动代替确认。
