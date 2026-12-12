# 公共组件管理与验收

[UI 标准索引](../ui-design-system-v1.md) · [模块职责](../ARCHITECTURE.md#ui-管理)

## 分层收口原则（改动前必看）

修改或审计 UI 前，先明确改动属于四层中的哪一层（表面与材质 / 结构与排版 / 交互与动效 / 场景装配）以及页面所属场景，**禁止把所有界面按同一套模板强行统一**：

| 场景类型 | 典型范围 | 允许统一的范围 | 明确边界 |
| --- | --- | --- | --- |
| **高频可见主界面与特化面板** | 聊天主舞台、消息气泡、输入栏、快捷面板、加号弹出面板、代码编辑器、Markdown/STEM/A2UI/音视频渲染器 | **只统一底层**：容器材质（表面色、圆角/描边/阴影令牌）、动效（`AppMotion`、按压反馈、减弱动效）与系统栏/小白条/IME 避让 | **未收到明确问题反馈时，不得擅自修改其布局、信息密度与专属内部样式**；外层套公共弹窗/浮层壳（`DsFloatingPopover` / `DsAnchoredPopup` / `DsBottomSheet` / `DsFullScreenDialog`），内部保留独立定义 |
| **通用管理区与低频深层角落** | 二三四级设置子页、Agent 配置、文件/备份/服务/插件/定时任务管理，以及冲突、报错、日志、分享、恢复、诊断、崩溃等边缘弹窗 | **全量收口**：统一卡片壳（`DsGroupedCard` / `DsSettingsGroup`）、按钮层级（`DsActionPair` / `DsJoinedActionPair` / `DsDangerRow`）、破坏性二次确认（`DsConfirmDialog`）、底部抽屉与系统栏边距 | 主动排查并清零平时不易注意到的隐藏角落、嵌套卡片、双重边距、未确认破坏性操作与绘制期性能/重组问题 |
| **独立终端区** | 本地终端、PTY 附着页、命令输出 | 统一暗色终端材质、暗色系统栏反色（`terminalSystemBars` / `ApplyDialogSystemBars`）与动效令牌 | 保持终端专用深色画布，不套浅色通用设置卡片 |

## 公共组件管理与预览

改公共行为去 `core-designsystem` 组件或令牌单点收口；业务只传内容、真实状态和回调，不在业务模块复制局部卡片包装或私自覆盖底层边框、阴影与动效曲线。测量、绘制共用规格。查入口用 `python3 scripts/check_ui_design_system.py --catalog`，预览复用现有实现。

## 适用边界

按[场景管理](../ui-design-system-v1.md#场景管理)选规范。Navigation 3 和路由归 `core-navigation`，不进通用视觉层。

## 公共组件治理与验收范围

提交前执行 `python3 scripts/check_ui_design_system.py --base <基线提交>`。必要平台例外在调用处写 `// ui-native: 具体原因`。编译、构建及人工验收分工见[开发规范](../CONTRIBUTING.md)。
