# Agclio Motion System V1

本规范是全局动效分类、公共入口与迁移验收的统一索引，隶属 [UI Design System V1](ui-design-system-v1.md)。既有已确认的专项规格仍由对应子规范定义；本表负责定位，不建立第二套参数或组件。20 类公共动效（14 类基础、6 类组件）及 7 类专用动效按用途编号，入场/退出为同一类；数量是归类口径，不是实现完成数量。

## 1. 全局动效令牌

唯一公共参数入口：core-ui-theme 的 `AppMotion`，主题通过 `AntiGemDesign.reducedMotion` / `LocalReducedMotion` 提供系统减少动效状态。

| 时间令牌 | 毫秒 | 用途 |
| --- | --- | --- |
| INSTANT | 0 | 减少动效、即时状态 |
| MICRO | 110 | 轻反馈、快速退出 |
| FAST | 160 | 选中、淡入、收起 |
| NORMAL | 220 | 常规展开、切换 |
| EMPHASIZED | 300 | 侧栏、强调性过渡 |
| SLOW | 380 | 较慢的复杂过渡 |

缓动由 AppMotion.Easings 提供：Standard（0.2,0,0,1）、EmphasizedDecelerate（0.05,0.7,0.1,1）、EmphasizedAccelerate（0.3,0,0.8,0.15）。弹簧由 Springs.snappy、gentle、pressFeedback 提供；手势进度、物理回弹和连续循环按各自契约，不能套用固定时间替代跟手行为。循环加载的目标周期由[反馈与执行规范](ui-feedback-and-execution.md)定义，现有代码偏差见第 5 节。

## 2. 基础交互动效（14 类）

以下列出当前公共实现的参数和引用入口；尚需校准的动效不视为已通过真机确认。选中反馈包含颜色、勾选和出现/消失。

| 编号 | 用途 | 公共入口与现有动效 |
| --- | --- | --- |
| M01 | 按压 | pressScaleFeedback；默认 0.97 缩放，Springs.pressFeedback 恢复；普通点击也可使用公共背景反馈 |
| M02 | 选中与取消 | selectionEnter/Exit（FAST/MICRO）；公共选中色与勾选组件 |
| M03 | 展开与折叠 | DsExpandableContent / expand、collapse；展开 NORMAL、收起 FAST、透明度 FAST/MICRO；箭头 FAST |
| M04 | 胶囊内容切换 | capsuleContent；淡入 FAST、0.96 起始缩放、snappy、淡出 MICRO |
| M05 | 锚点菜单 | DsAnchoredPopup / popoverEnter、popoverExit；以真实锚点为中心从 0.82 缩放，淡入 FAST、淡出 MICRO；阴影与位移同步 |
| M06 | 紧凑浮层 | DsFloatingPopover 等现有公共宿主 / popoverReveal；8dp 位移，入 FAST、出 MICRO |
| M07 | 模态确认与内容弹窗 | DsConfirmDialog / DsContentDialog；目标轻微缩放及淡入淡出，modalEnter/Exit 为公共候选；实际原生 Dialog 窗口生命周期保留 |
| M08 | 顶部通知 | DsToastNotice / notificationEnter；从上方进入（高度 1/4），位移 NORMAL、淡入 FAST；退出生命周期待验证 |
| M09 | 页面切换 | pageSwitch；淡入 FAST、0.985 起始缩放 NORMAL、淡出 MICRO |
| M10 | 页面推进与翻页 | horizontalPush；方向随前进/后退，入 NORMAL、出 FAST，配合透明度 |
| M11 | 预测返回 | AppPageNavDisplay / predictivePop；系统手势驱动前景 1→0.92 并淡出，取消可逆 |
| M12 | 侧栏进出 | sidePanelEnter/Exit；整幅横向覆盖层入 EMPHASIZED、出 NORMAL；拖动侧栏由既有手势进度驱动 |
| M13 | 侧栏及浮层遮罩 | sidePanelScrimEnter/Exit；与所属侧栏进入退出同步，宿主保留至退出完成 |
| M14 | 多选操作栏 | DsSelectionToolbar / selectionBarEnter/Exit；半高度位移，入 NORMAL、出 FAST，配合透明度 |

浮层锚点、布局、材质、遮罩、关闭规则及 Tooltip 见[操作浮层](ui-action-surfaces.md)；表单、确认和按钮见[基础控件](ui-foundation-controls.md)。Tooltip 复用 M05/M06 的公共能力，当前公共契约待补齐，不另定义动画家族。

## 3. 公共组件动效（6 类）

| 编号 | 用途 | 统一引用 | 规格来源 |
| --- | --- | --- | --- |
| M15 | 分段滑动选择 | DsSlidingSelector | [基础控件](ui-foundation-controls.md)：点击/拖动、吸附、回弹；指示块与材质同步 |
| M16 | 列表插入、删除、位置变化 | dsObjectItemMotion、稳定 key | [列表](ui-list-controls.md)：位置回弹、删除淡出；排序保留业务手势 |
| M17 | 圆形未知加载 | DsActivityIndicator / DsLoadingRow | [圆形加载](ui-feedback-and-execution.md#圆形加载已确认)：Fluent 单弧伸缩旋转 |
| M18 | 横向未知进度 | DsIndeterminateTrack | [进度规范](ui-feedback-and-execution.md#横向进度与确定进度圆环已确认)：往复式活动指示 |
| M19 | 确定进度（横条、圆环） | DsProgress；公共确定圆环待补齐 | [进度规范](ui-feedback-and-execution.md#横向进度与确定进度圆环已确认)：平滑追随真实进度 |
| M20 | 骨架屏 | dsSkeletonBrush / DsSkeletonLine | [骨架屏](ui-feedback-and-execution.md#骨架屏已确认)：同区域共享流光与时钟 |

## 4. 专用动效（7 类）及原生边界

| 编号 | 用途 | 归属与行为 |
| --- | --- | --- |
| S01 | Agent 回复星形动画 | 聊天执行卡；保留确认的专用渲染 |
| S02 | Agent 运行胶囊 | TurnStatusPill / AgentRunSnapshot；呼吸弧线、完成勾选变形，由真实阶段驱动 |
| S03 | 输入框流光 | 聊天输入组件；保留主题与现有执行状态契约 |
| S04 | 滚动边缘回弹 | BouncyOverscroll；由真实滚动和物理参数驱动 |
| S05 | 悬浮导航拖动与吸附 | FloatingSwitcherWidget；跟手移动、吸附与取消 |
| S06 | 消息右滑引用 | ChatGestures；真实拖动、阈值触感、弹性归位 |
| S07 | 消息侧边定位器 | 聊天手势导航；滚动显隐、拖动预览、稳定节点跳转 |

专用规格见[执行展示](ui-feedback-and-execution.md)、[聊天手势](ui-action-surfaces.md)和[应用级容器](ui-specialized-and-app-containers.md)。普通开关、滑杆、单选、输入焦点、键盘、ModalBottomSheet、AlertDialog、SnackbarHost、下拉刷新、媒体/编辑器/终端原生交互保留平台手势、状态和无障碍机制；同类外围视觉仍引用公共组件。系统返回手势由导航宿主管理，不用独立动画模拟。触觉规则遵循[操作浮层](ui-action-surfaces.md)，不作为动画类别计数。

## 5. 引用与迁移

业务优先直接引用表中公共组件；只有组合场景需要时才直接调用 AppMotion，不复制 easing、duration、动画状态机或绘制逻辑。缺失公共能力在所属模块补齐。动画由实际业务状态或手势驱动；视觉退出和业务回调按宿主契约同步，不能重复执行操作。不可见、退出或已完成的循环动画停止；减少动效时即时切换、静态指示或由原生平台降级，保留状态语义及操作能力。阴影、材质和内容随同一进度变化，不独立错位。深浅色复用同一动效。

### 当前已核实的待整改项

核查基线：`8479eb5ab9d1d8430f717056ec7348c1c97b5e4f`。下表记录实现差异，不更改已确认的专项标准。

| 项目 | 已确认目标 | 核查到的实现 |
| --- | --- | --- |
| M17 圆形加载 | 1750ms、四种尺寸、普通加载延迟 150ms | 公共实现已调整为 1750ms、默认 20dp 与 150ms 延迟；既有自定义尺寸、不可见生命周期和实机待核验 |
| M18 横向未知进度 | 约 1750ms 往复式 | DsIndeterminateTrack 已实现 1750ms 往返圆端条，减少动效静态；待构建与实机核验 |
| M19 确定圆环 | 统一公共绘制 | DsProgressRing 已提供公共绘制，聊天额度圆环已引用；其余调用与实机待核验 |
| M20 骨架屏 | 1400ms | SKELETON_CYCLE 为 1100ms |
| M07/M08/M11/M13 | 完整退出、预测返回与遮罩生命周期 | 原生窗口、通知退出、主工作区及相关浮层需继续实机核验 |

## 6. 验收

按公共组件、真实调用方、真机三个层级验收。检查深浅主题、标准/玻璃材质、横竖屏、大字体、TalkBack、减少动效、后台切换；快速重复触发、手势取消/反向、IME、系统返回、遮罩与退出、回调唯一性、循环停止。静态脚本的动效命中为审查候选，依据公共引用和专用/原生职责判断，不机械禁止原生动画。完成状态须区分规范确认、公共实现、业务迁移、构建、真机验收。此文档整理不代表代码已经修正或实机验收完成。
