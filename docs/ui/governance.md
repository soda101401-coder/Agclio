# 公共组件管理与验收

[返回 UI 标准索引](../ui-design-system-v1.md)

模块职责见 [架构规范](../ARCHITECTURE.md#ui-管理)。资源依赖由使用方显式声明；core-navigation 独立维护 Navigation 3、AppRoute/NavKey、序列化与手势宿主，不向通用视觉层传播路由 ABI；预测返回复用公共 AppMotion 与页面形状。

## 公共组件管理与预览

- 公共令牌及组件是唯一视觉实现；业务传递内容、状态和回调，测量与渲染共享规格。查现有入口，优先复用或扩展；无等价能力时保留专用实现，确认后再统一；不因数值相近强行合并专用规格，删除已确认无引用的旧实现。规范只在所属文件定义，迁移进度留任务或提交。
- 用 `python3 scripts/check_ui_design_system.py --catalog` 查询组件、引用和 Preview；`--review` 查询迁移候选，`--motion` 查询动效。
- 复用公共 Compose Preview 和截图验证，覆盖实际状态、深浅主题及配色；不新增生产注册表或预览专用实现。词法扫描不是编译，重载、间接引用、删除及后端文本候选需人工核对。

## 适用边界

| 区域 | 管理范围 |
| --- | --- |
| 通用管理区 | 设置与 Provider、MCP、扩展、权限、备份、环境；通用弹窗、选择器、文件/Git/运行页面的按钮、列表及外壳。直接引用 Ds*、AntiGemDesign，专项变体在公共层定义。 |
| 独立终端区 | core-terminal-view、TerminalActivity、IdeExecutionRunner、ChatCommandRunDialog、LocalServerOutputDialog、OpenCodeNativePtyPanel、AgyHubTerminalsSheet、CodexBackgroundTerminalsSheet 等后台 PTY 面板。共享 terminalBg/terminalFg、等宽排版、状态胶囊、快捷键栏及 DsLogPanel。 |
| 独立特化区 | 聊天、编辑器、Diff、Markdown、公式、WebView、交付物预览、媒体及主题预览。保留专用布局、渲染、手势，只复用适用的基础令牌与组件。 |

## 公共组件治理与验收范围

| 改动范围 | 必查入口 |
| --- | --- |
| app / core-navigation | MainActivity、CrashActivity、Insets、返回与路由状态 |
| feature-chat | 顶栏、输入、消息、弹窗、历史、Agent 浮层、工作区、附件与状态 |
| feature-settings | 登录、模型、MCP、权限、提问、额度、安装与主题 |
| core-ui-components | 正文、公式、图表、执行记录、回复操作、媒体、统计、分享、引导 |
| feature-workspace / feature-ide / core-terminal-view | 文件、Git/Diff、编辑、日志、终端、快捷键与运行控制 |
| core-designsystem | 公共控件、主题、焦点、浮层、回弹与动效 |

提交前运行 `python3 scripts/check_ui_design_system.py --base <基线提交>`。直接原语、局部动画、固定颜色/圆角、复合组件按职责审查；必要平台调用标记 `// ui-native: 具体原因`。门禁覆盖新增非公共组件、UI/资源 Emoji、局部硬编码动效，其余按实际语义判断。

开发人员只做静态检查和提交主线；编译及真机回归由专责人员执行，覆盖深浅色、材质、横竖屏、RTL、大字体、TalkBack、减少动效、IME/返回、运行切换、授权、失败重试及原生 CLI；未验收项如实记录。
