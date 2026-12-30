# Agclio UI Design System V1

正式 UI 标准与一屏选型总表。公共能力在 `core-designsystem` 单点定义、全端引用（与 [架构原则](ARCHITECTURE.md#1-核心原则) 一致），独立场景保持专属设计。改 UI 前先读本页确定容器、组件与红线，再按需打开对应子文档，实际签名以源码为准。

## 1. 一屏决策：L0–L5 容器路由

所有新增与重构界面必须按 **信息量 × 交互复杂度 × 任务独立性** 落到唯一容器层级，禁止混用：

| 层级 | 量化门槛 | 唯一标准容器 | 硬禁止 |
| --- | --- | --- | --- |
| **L0 行内** | 开关、2–3 项平级视图/Tab、2 项面板模式头、状态/告警揭示、单层轻折叠（≤5 行只读预览或 1–3 个关联条件字段） | 行内控件 / `DsAdaptiveSlidingSelector` / `DsExpandableContent`（仅 1 层） | 禁嵌套折叠、禁折叠单选、禁折叠内放多字段表单/滚动列表、禁伪折叠（展开仅 1 行必须拍平）、禁卡套卡 |
| **L1 锚点浮层** | 2–5 项设置枚举单选、明确锚点的次级操作菜单、轻量级联子菜单 | `DsOptionRow` / `DsAnchoredChoiceMenu` / `DsAnchoredPopup` / `DsButtonAnchoredPopup` / `DsNestedPopupContent` / `DsFloatingPopover` | 禁放文本输入框或复杂表单；禁把设置枚举堆成一排滑块或卡片内预设小药丸 |
| **L2 居中弹窗** | 破坏性确认、纯告知决策、或 **≤1 个输入字段**的轻输入（重命名、单 URL、单密码） | `DsConfirmDialog` / `DsInputDialog`（底层壳 `DsModalDialog` 仅限居中轻模态） | 禁塞入 **≥2 个字段**或混合表单控件；禁把 `DsModalDialog` 拉成 80%+ 屏当搜索/列表/编辑页 |
| **L2 底部提示卡** | 值得注意的短事件通知、需保留当前上下文的短结果/故障（非强制决策） | `DsBottomNoticeCard`（详见 [通知三级阅读](ui/feedback.md#通知三级阅读)） | 禁变成管理页/长日志/搜索/表单；普通轻提示不滥弹；强制/危险确认仍走居中 L2 |
| **L3 半屏卡** | **≥2 个字段**表单、≥6 项/分组/需搜索单选、无锚点上下文详情、筛选/对象选择面板 | `DsSnapBottomSheet`（优先）/ `DsBottomSheet` / `SettingsSheet` / `DsSelectionSheet` | 禁为 1 句话或 2 项操作开整张 Sheet；禁在 Sheet 内放多余「关闭」按钮；禁在分组卡内套第二层卡 |
| **L4 半屏续接** | 同任务钻取子步骤 vs 从详情卡发起独立编辑任务 | 同任务：同卡内 `DsMorphingContent` 原地翻页；独立模态编辑：最多叠第 2 张 Sheet（须标 `// ui-native:`） | 严禁叠 3+ 张 Sheet |
| **L5 二级全屏页** | 独立长列表、多分组设置、完整搜索过滤、Diff/代码/JSON 全屏编辑、实时 PTY 终端 | `SettingsSubPage` / `DsSettingsSubPage` / `DsFullScreenDialog` | 禁把居中弹窗硬撑成全屏页 |

## 2. 场景 → 公共组件速查表

| 常见场景 | 唯一推荐入口 | 关键约束 / 细则 |
| --- | --- | --- |
| 设置分组与设置行 | `DsSettingsGroup` / `DsSettingsRow` / `DsGroupedListRow` / `DsSectionFooter` | 单张无描边整卡 + `DsInsetDivider`；静态说明放卡外 Footer |
| 开关与 2–3 项平级视图/Tab | `DsSwitch` / `DsAdaptiveSlidingSelector`（顶栏用 `DsTopBarSelector`） | 仅用于平级视图或 2 项面板模式头；禁止双排堆叠滑块 |
| 2–5 项设置枚举单选 / 服务预设 | `DsOptionRow`（带图标/色点用 `optionLeading`） | 整行触发 `DsAnchoredPopup`；高风险切换加 `DsConfirmDialog` |
| ≥6 项 / 分组 / 需搜索单选 | `DsSelectionSheet` | 条目 `≥10` 自动开启 `DsSearchField` 搜索栏 |
| 4+ 项平级分类 / 多维筛选（36dp） | `DsCategoryStrip` / `DsFilterPickerButton` | 正文顶部最多保留 1 层分类或筛选条；禁私有 `TagFilterChip` 与 `FlowRow` 墙 |
| 短表单字段 / 独立输入 / 搜索 | `DsFormGroup`+`DsFormFieldRow` / `DsTextField`+`DsPasswordField` / `DsSearchField`+`DsActionSearchField` | 无框实底凹槽；顶栏果冻搜索用 `DsJellySearchBarHost`；36dp 微工具栏用 `DsCompactSearchField` |
| 破坏性确认 / 危险操作行 | `DsConfirmDialog`（≤2 钮）/ `DsDangerRow` | 危险行置页尾进居中确认；禁底部 Sheet 做破坏性确认 |
| 顶栏、对象卡与多选列表 | `DsPageFrame(overlayHeader=true)` + `DsTopBar` / `DsTopBarIconButton` / `DsTopBarActionCapsule` / `DsObjectCard` / `DsObjectRow` + `DsSelectionToolbar` | 同侧 2–3 个高频顶栏动作合并进 `DsTopBarActionCapsule`；对象卡动作收进 `⋯` 菜单 |
| 状态摘要与 KPI 指标 | `DsStatusHeroCard` + `DsMetricTileRow` / `DsMetricTile` / `DsMetricBar` | 仅用于有真实运行态/配额的中心页；2×2 指标支持 `valueFirst = true` |
| 加载、进度、骨架、空态与通知 | `DsActivityIndicator` / `DsLoadingRow` / `DsBlockScanIndicator` / `DsProgress` / `DsProgressRing` / `dsSkeletonBrush` / `DsEmptyState` / `DsNotificationCard` | 顶部通知走 `DsToastCollector`；禁阻塞 Loading 弹窗 |
| 风险提示与动态横幅 | `DsInlineHint`（操作前无框）/ `DsHintBanner`（仅 `DANGER`/`WARNING`/`SUCCESS` 或带动作）/ `DsConnectionNotice` | 静态中性说明一律落卡外 `DsSectionFooter`，不塞 `DsHintBanner` |

## 3. 全局硬红线

1. **0–1 vs ≥2 字段红线**：居中弹窗（`DsConfirmDialog` / `DsInputDialog`）严格 ≤1 字段；≥2 字段或混合控件一律升格 L3 半屏 Sheet。
2. **零卡套卡与 4 级色阶**：表面色阶 `Page → Card → Block → Inset` 4 级封顶；`DsSettingsGroup` / `DsGroupedCard` 内禁套子卡；Sheet 自身为画布底且内部至多单层卡片；禁止业务手写 `if (inSheet)` 选底色。
3. **贴底内嵌禁玻璃**：仅悬浮在滚动内容上方、背后有穿透的叠层（悬浮钮/胶囊/弹卡/按压浮起件）使用玻璃材质；画布、分组卡、卡内实底按钮、`TEXT` 按钮、正文与终端严禁模糊或玻璃光环。
4. **控件与布局禁区**：全端 **0 FAB、0 侧滑删除、0 底部 SnackBar/Toast**；默认自动刷新，不放显式刷新按钮（确需手动刷新走顶栏隐式同步或按场景保留下拉刷新）；单行最多 4 槽位且仅 1 个主控件；移动 Sheet 顶栏 ≤3 个动作槽位；禁原生 M3 `TopAppBar*`/`Surface`/`Dialog`/`Popup`。
5. **动效与文案纪律**：空间几何动效一律用 `AppMotion.Springs`/`Sheet`（非空间光学用 `AppMotion.Optical`）；UI 与资源层禁 Emoji；主路径文案去协议黑话，不自行加「（实验）」后缀，静态文案走 Android 字符串资源。
6. **必要平台例外**：确需绕过通用约束（如 WebView/画布/PTY/IDE 使用 `DsPageFrame(overlayHeader = false)` 或 L4 第 2 张 Sheet），必须在调用处写 `// ui-native: 具体原因`。

## 4. 场景边界与按需规范索引

- **按用户任务分组，简单操作就地完成，同一功能单一主入口**。改动前先确认所属边界（详见 [分层收口原则](ui/governance.md#分层收口原则)）：
  - **高频可见主界面与特化面板**（聊天主舞台、编辑器、渲染器）：仅统一底层材质、动效与系统栏，未收到明确反馈不擅动布局与内部样式。
  - **通用管理区与边缘角落**（设置、文件、备份、插件、报错/诊断弹窗）：全量收口至公共组件与单层面板。
  - **独立终端区**（终端、PTY、命令输出）：保持深色画布与暗色系统栏，不套浅色设置卡。

| 按需阅读的场景 | 规范文档 |
| --- | --- |
| 颜色、4 级表面色阶、实色/磨砂/液态三档光学、阴影与边缘模糊 | [表面与材质](ui/material.md) |
| 圆角令牌、超椭圆、行高、对齐、Sheet 头部、分割线与列表边距 | [结构与排版](ui/geometry.md) |
| 矢量图标、色块前导图标、品牌与 ACP 图标、聊天动作图标 | [图标规范](ui/icons.md) |
| 动效 M01–M20 / S01–S08、弹簧曲线、流体弹窗、预测返回与触觉 | [交互与动效](ui/motion.md) |
| 公共控件细则、设置页 5 槽位、输入框/按钮/Sheet 完整规范 | [公共控件与场景组合](ui/components.md) |
| 通知三级阅读、加载/进度/骨架/空态、前端先行与有限预取 | [反馈、加载与状态](ui/feedback.md) |
| 页面壳、阅读器/文件管理/日志/引导面板与 UI 文案规范 | [应用容器、终端与专用场景](ui/shells.md) |
| 聊天主舞台、输入区、Agent 执行展示、Diff 与产物交付 | [聊天与 Agent 专用标准](ui/chat.md) |
| 分层收口边界、`// ui-native:` 例外与自动验收规则 | [公共组件管理与验收](ui/governance.md) |
| 实时任务通知的系统平台限制与比例 | [实时任务通知布局](agent-live-update-layout.md) |

## 5. 自动校验命令

```bash
python3 scripts/check_ui_design_system.py --base <基线提交>   # 提交前硬检查
python3 scripts/check_ui_design_system.py --check-docs        # 校验 UI 文档符号与锚点
python3 scripts/check_ui_design_system.py --catalog           # 实时反查公共组件与调用点
```
