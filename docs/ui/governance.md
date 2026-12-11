# 公共组件管理与验收

[返回 UI 标准索引](../ui-design-system-v1.md)

模块职责：core-designsystem 负责基础控件与主题；core-ui-components 负责 Agent、文件及跨业务复合展示；core-navigation 负责导航；core-ui-resources 负责资源与多语言；core-terminal-view 负责原生终端；业务与协议状态归原有模块。资源依赖由使用方显式声明，公共视觉层不传递资源编译接口。

core-navigation 独立管理 Navigation 3、AppRoute/NavKey、类型安全序列化及手势宿主；APP 和 Settings 直接依赖，通用视觉消费者不继承路由 ABI 或序列化插件。预测返回复用公共 AppMotion 和页面形状。

## 公共组件管理与预览

主题令牌和公共组件是视觉实现的唯一来源。新增或修改 UI 先查现有实现，复用或扩展等价公共能力；布局测量与渲染使用同一规格。无等价入口时保留现有实现，待确认后再统一；专用规格和已确认设计不可因数值相近而强行替换。业务页面不复制视觉、状态或动效逻辑，删除确认无引用的旧实现。

规范只在所属章节定义一次，跨场景引用；迁移进度与验收记录留在对应任务或提交。

组件目录由源码生成：`python3 scripts/check_ui_design_system.py --catalog` 查看组件、引用及 Preview；`--review` 查看迁移候选，`--motion` 查看动效引用，`--base <commit>` 检查新增违规。统计是词法扫描，重载、间接调用与删除判断须核对源码和编译；后端文本候选须人工核查。预览复用公共模块的 debug Compose Preview 及现有截图验证能力，覆盖实际状态、深浅主题和配色；不新增生产注册表或预览专用实现。

## 适用边界：强标准覆盖区 vs. 独立特化区

按交互职责划分三类场景。通用管理区执行公共标准；终端按独立规范统一管理；特化区保留专用布局与交互。各区均复用适用的公共能力：

### 1. 强标准覆盖区（单一数据源，改一处全端同步）
- **设置与配置体系**：`feature-settings/` 全部设置、账号/Provider、MCP、插件、权限、备份、运行环境及集成配置。
- **通用弹窗、底部面板与选择器**：模型、项目、附件、推理、权限、克隆、统计、新建项目、文件详情、分享、更新日志等。
- **工作区/Git/运行常规界面**：FileExplorer、RunScreen、GitSourceControlView 的导航、切换条、按钮、列表与弹窗外框。
- 使用公共 Ds* 与 AntiGemDesign 默认规格；专项变体在公共层集中定义。

### 2. 独立终端标准区（单独一套终端壳标准，不混入静态设置卡）
以下终端、PTY 与命令执行输出界面统一复用终端视觉基准（`terminalBg` / `terminalFg`、等宽排版、顶栏状态胶囊、底栏快捷按键/操作条及 `DsLogPanel`），不套用常规设置卡片模板：
- **主终端与命令执行**：`core-terminal-view`（`LocalTerminalDialog`）、`TerminalActivity`、`IdeExecutionRunner`、`ChatCommandRunDialog`、`LocalServerOutputDialog`。
- **后台 PTY 面板**：`OpenCodeNativePtyPanel`、`AgyHubTerminalsSheet`、`CodexBackgroundTerminalsSheet`。

### 3. 独立特化区（单独维护，不套通用列表/设置标准）
以下界面拥有专属的手势物理、空间层级、高密度排版或领域渲染协议，**不属于通用设置/列表标准**；仅复用底层的主题语义色、基础图标、字体与动效基准，不因“与通用页面不同”而被强行标准化：
- **聊天主舞台**：feature-chat 的聊天、输入胶囊、流式消息、历史/产物侧栏、结构化执行、运行胶囊及专属手势。
- **专业渲染**：编辑器、Diff、Markdown、代码、公式、交互 WebView 和原生交付物预览。
- **媒体**：视频、音频、浮层播放及全屏图片。
- **主题预览**：ChatPaletteControls、AppearanceSettingsScreen 的专用可视化控件。

## 公共组件治理与验收范围

以现有实现与实际入口核对公共组件覆盖，保留已确认的设计和功能；退役页面不再纳入 UI 迁移范围。

| 范围 | 必查入口 |
| --- | --- |
| app / core-navigation | MainActivity、CrashActivity、系统 Insets/返回、路由状态恢复 |
| feature-chat | ChatTopBar、ChatComposerArea、ChatTimeline、ChatDialogsHost、ChatHistoryDrawer、各 Agent overlay、工作区选择、附件与状态 |
| feature-settings | 公共设置组件与全部 Provider 的登录、模型、MCP、权限、提问、额度、安装、主题 |
| core-ui-components | Markdown/代码/公式/图表、结构化执行成果、回复操作、媒体预览、统计、共享/导出、权限、首次引导 |
| feature-workspace / feature-ide | 文件管理、文件树、工作区、Git/Diff、编辑器、日志、导入与分享 |
| core-terminal-view / feature-workspace | 原生终端外围、快捷键与标签、运行控制 |
| core-designsystem | 公共控件、主题、焦点、回弹、浮窗、动效；收口旧重复代码 |

治理与验收：修改前阅读对应设计子规范并检查既有公共组件，优先复用；新增 UI 提交前执行 `python3 scripts/check_ui_design_system.py --base <基线提交>`。按适用边界分类直接原语、局部动画、固定颜色/圆角及复合组件，区别公共替换、必要平台调用、专用渲染和已删除入口；新增原生例外标记 `// ui-native: 具体原因`。

静态检查门禁包含新增非公共组件、应用 UI/资源 Emoji、局部硬编码动效参数；其他命中是审查候选，依据实际职责判断。公共组件及调用方的编译和回归由专责人员负责，覆盖深浅色、材质、横竖屏、RTL、大字体、TalkBack、减少动效、IME/系统返回、运行中切换、权限、失败重试及原生 CLI。开发人员执行静态检查并提交主线；未进行编译和真机验收的项目如实说明。
