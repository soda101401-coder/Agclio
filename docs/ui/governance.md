# 公共组件管理与验收

[UI 标准索引](../ui-design-system-v1.md) · [模块职责](../ARCHITECTURE.md#6-ui-管理)

## 分层收口原则

修改或审计 UI 前，先明确改动属于四层中的哪一层（表面与材质 / 结构与排版 / 交互与动效 / 场景装配）以及页面所属场景，**禁止把所有界面按同一套模板强行统一**：

| 场景类型 | 典型范围 | 允许统一的范围 | 明确边界 |
| --- | --- | --- | --- |
| **高频可见主界面与特化面板** | 聊天主舞台、消息气泡、输入栏、快捷面板、加号弹出面板、代码编辑器、Markdown/STEM/A2UI/音视频渲染器 | **只统一底层**：容器材质（表面色、圆角/描边/阴影令牌）、动效（`AppMotion`、按压反馈、减弱动效）与系统栏/小白条/IME 避让 | **未收到明确问题反馈时，不得擅自修改其布局、信息密度与专属内部样式**；外层套公共弹窗/浮层壳（`DsFloatingPopover` / `DsAnchoredPopup` / `DsButtonAnchoredPopup` / `DsBottomSheet` / `DsFullScreenDialog`），内部保留独立定义 |
| **通用管理区与低频深层角落** | 二三四级设置子页、Agent 配置、文件/备份/服务/插件/定时任务管理，以及冲突、报错、日志、分享、恢复、诊断、崩溃等边缘弹窗 | **全量收口**：统一卡片壳（`DsGroupedCard` / `DsSettingsGroup`）、单层面板防嵌套、按钮层级（`DsActionPair` / `DsJoinedActionPair` / `DsDangerRow`）、破坏性二次确认（`DsConfirmDialog`）、底部抽屉与系统栏边距 | 主动排查并清零隐藏角落的**卡套卡嵌套**、顶部按钮堆砌、双重边距、未确认破坏性操作与绘制期重组问题 |
| **独立终端区** | 本地终端、PTY 附着页、命令输出 | 统一暗色终端材质（[材质](material.md#表面角色与色度) `DarkWorkspaceTheme`）、暗色系统栏反色（`terminalSystemBars` / `ApplyDialogSystemBars`）与动效令牌 | 保持终端专用深色画布，不套浅色通用设置卡片 |

## 规则单点归属

具体选型与参数只在对应规范定义一次，本页不重复抄录：

- **容器选型（L0–L5）与全局硬红线**：见 [UI 标准索引](../ui-design-system-v1.md#1-一屏决策l0l5-容器路由)。
- **单选收口、36dp 分类筛选、输入框/表单、折叠克制与 Sheet 细则**：见 [公共控件与场景组合](components.md)。
- **顶栏渐进模糊、玻璃准入与 4 级表面色阶**：见 [表面与材质](material.md) 与 [应用容器](shells.md#应用级容器)。
- **卡片外 Footer 与 `DsHintBanner` 边界**：见 [反馈、加载与状态](feedback.md#交互与展示边界)。
- **文案克制与去极客化原则**：见 [UI 文案与功能指南](shells.md#ui-文案与功能指南)。
- **高频动效原语（M01–M20 / S01–S08）**：见 [交互与动效](motion.md)。

## 原生例外标注（`// ui-native:`）

仅在下列必要平台/交互边界允许偏离通用规则，且**必须在调用处同行或上一行写明 `// ui-native: 具体原因`**：

1. **非叠层顶栏**：全屏页面内容为 WebView、画布、PTY 终端或 IDE 编辑器等交互表面，叠层顶栏会遮挡首行交互区域时，允许使用 `DsPageFrame(overlayHeader = false)` 配合 `DsTopBar`。
2. **L4 独立二次半屏**：从详情半屏发起独立模态编辑任务时，允许最多叠加第 2 张 Sheet（全端任何场景不得出现 ≥3 层 Sheet）。
3. **其他平台原生控件例外**：系统授权弹窗、原生媒体/终端键盘或文本选择等平台机制。

## 公共组件维护与边界

- 改公共行为在 `core-designsystem` 单点收口，**并在同一轮提交中同步更新 `docs/ui/*` 对应规范**；业务只传内容、真实状态与回调，不在业务模块复制局部卡片包装或覆盖底层边框、阴影与动效曲线。
- Navigation 3 与路由归 `core-navigation`，不进通用视觉层；查实时组件入口与调用点用 `python3 scripts/check_ui_design_system.py --catalog`，不在文档中硬编码业务调用文件名清单。

## 公共组件治理与验收范围

提交前执行 `python3 scripts/check_ui_design_system.py --base <基线提交>`（另支持 `--check-docs` 校验 UI 文档符号与锚点、`--catalog` 导出公共入口目录、`--motion` 动效专项、`--review` 附带复核提示、`--self-test` 校验脚本自身）。编译、构建及人工验收分工见 [开发规范](../CONTRIBUTING.md)。

- **自动硬拦截项（FAIL）**：业务层新增原生 M3 控件 / `Surface` / `Dialog` / `Popup`、已废弃的 `DsContentDialog`、设置页堆按钮（`settings:button-pile`）、底部 Sheet 多余关闭按钮（`sheet:close-button`）、不透明顶栏遮帘（`topbar:opaque-scrim`）、无例外标注的非叠层顶栏（`topbar:non-overlay-frame`）、单选折叠套壳（`choice:accordion-selector`）、设置页新增手写 Radio 单选（`choice:settings-radio`）、同容器堆叠双滑块（`choice:stacked-sliders`）、确认弹窗塞入多字段表单（`confirm:form-content`）、Sheet 内无序嵌套 Sheet（`sheet:nested-sheet`）、嵌套折叠（`expandable:nested`）、局部硬编码动效（`motion:local-spec`）以及 UI/资源层 Emoji（`emoji:ui/resource`）。
- **人工复核提示项（REVIEW）**：组合卡片重复包装与卡套卡嵌套（`review:composite:*`）、手写语义色（`review:semantic-color`）、`FlowRow + DsPresetChip` 单选复核（`review:choice-preset-chip`）、自定义动效曲线（`review:motion`）与后端提示 Emoji（`emoji:backend`）。
