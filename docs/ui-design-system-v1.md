# Agclio UI Design System V1

设计定稿：五批公共 UI 及既有主题、导航、浮层规范。公共视觉在 core-ui-theme/core-designsystem，复合 Agent 和聊天内容在 core-ui-components，导航在 core-navigation，业务状态在现有功能和 Agent 模块。

- [全局动效标准与公共引用索引](ui-motion-system-v1.md)
- [浮层、菜单、预测返回](ui-action-surfaces.md)
- [第一批：设置、表单、确认](ui-foundation-controls.md)
- [第二批：顶栏、列表、多选、图标](ui-list-controls.md)
- [第三批：反馈、加载、折叠、执行过程](ui-feedback-and-execution.md)
- [第四、五批：专用交互、内容与应用容器](ui-specialized-and-app-containers.md)

## 公共组件引用索引

开发时先按场景定位公共入口，读取对应子规范与实际 Kotlin 签名，再传入真实业务状态、内容及回调。索引仅负责查找，视觉和交互定义以对应子规范为准；标为待补齐的能力须先在所属公共层完善，不能当作已存在的 API 或在业务页面复制实现。

| 场景 | 现有公共入口 / 待补齐能力 | 规范 |
| --- | --- | --- |
| 主题、布局、颜色、字体 | AntiGemDesign、ThemeTokens（core-ui-theme） | 本文全局令牌 |
| 动效、缓动、手势与减少动效 | AppMotion、各公共动效组件及专用宿主 | [全局动效标准](ui-motion-system-v1.md) |
| 卡片、设置、标题 | DsCard、DsGroupedCard、DsSettingsGroup、DsSettingsRow、DsSectionHeader | [基础控件](ui-foundation-controls.md) |
| 按钮与确认 | DsButton、DsActionPair、DsConfirmDialog、DsContentDialog | [基础控件](ui-foundation-controls.md) |
| 输入、搜索、密码 | DsTextField、DsStateTextField、DsSearchField、DsPasswordField | [基础控件](ui-foundation-controls.md) |
| 开关、选择、滑块 | DsSwitch、DsCheckbox、DsRadioButton、DsSlider、DsSlidingSelector | [基础控件](ui-foundation-controls.md) |
| 锚点菜单、底部浮层、材质 | DsAnchoredPopup、DsActionItem、DsAnchoredChoiceRow、DsActionSheet、DsBottomSheet、DsFloatingPopover | [操作浮层](ui-action-surfaces.md) |
| 图标、顶栏与列表 | DsIcon、DsRoundedIcons、DsIconButton、DsCircleIconButton、DsTopBar、DsObjectRow、DsCompactRow、DsSelectionToolbar | [列表与图标](ui-list-controls.md) |
| 分割线 | DsInsetDivider、DsHairlineDivider、DsLabeledDivider | [列表与图标](ui-list-controls.md) |
| 对象标签、工具栏、滚动条、拖拽 | 复用现有图标、菜单、AppMotion、dsObjectItemMotion；公共组合与通用滚动能力待核对补齐 | [列表与图标](ui-list-controls.md) |
| Tooltip、触觉与按压 | 现有 AppMotion、平台触觉、公共浮层；Tooltip 契约待补齐 | [操作浮层](ui-action-surfaces.md) |
| 通知、异常及连接 | AppToastHelper、DsToastNotice、DsHintBanner、DsConnectionNotice | [反馈与执行](ui-feedback-and-execution.md) |
| 状态、空状态及数字角标 | DsStatusPill、DsEmptyState；按已确认规格完善变体 | [反馈与执行](ui-feedback-and-execution.md) |
| 进度、加载、骨架屏 | DsProgress、DsIndeterminateTrack、DsActivityIndicator、DsLoadingRow、dsSkeletonBrush、DsSkeletonLine、DsPullToRefresh；确定圆环待补齐 | [反馈与执行](ui-feedback-and-execution.md) |
| 折叠与执行 | DsDisclosureHeader、DsExpandableContent、AgentExecutionGroup、AgentRequestFrame、TurnStatusPill | [反馈与执行](ui-feedback-and-execution.md)、[专用交互](ui-specialized-and-app-containers.md) |
| 品牌、正文与指标 | AgentBrandLogo、ModelBrandLogo、ProviderBrandLogo、MarkdownContent、CodeBlock、AssistantMessageFooter、DsMetricTile、DsMetricBar | [专用交互](ui-specialized-and-app-containers.md) |
| 附件、文件引用、链接、搜索高亮 | 复用现有文件路由与渲染，按公共组合契约补齐 | [专用交互](ui-specialized-and-app-containers.md) |
| 页面、安装更新、服务账号、权限引导、日志 | DsPageFrame、DsTopBar、DsGroupedCard、DsSettingsRow、公共反馈与操作组件；公共复合能力按现有实现核对后收口 | [应用级容器](ui-specialized-and-app-containers.md) |

基础视觉与状态控件归 core-designsystem，Agent、文件内容和跨业务复合展示按职责归 core-ui-components，导航归 core-navigation，业务与协议状态归各原有模块。公共组件先有可用实现，再迁移调用方；组件变更同步维护索引和对应规范。参数以实际公共 API 为准，不在索引复制全部签名。

## 全局设计令牌与布局

现有 core-ui-theme 的 DesignTokens.kt（AntiGemDesign）、MaterialTheme 及 AppMotion 是全局令牌的实现入口。下表为已确认的默认值与使用范围；各子规范中已明确的专用规格保留，不另建平行令牌体系。

| 范围 | 现有令牌 / 默认值 |
| --- | --- |
| 页面水平边距、卡片内距 | spacing.screenHorizontal、spacing.cardPadding：16dp |
| 常规控件间距 | spacing.sm / md：8 / 12dp |
| 独立区域间距 | spacing.xxl / sectionGap：24 / 28dp |
| 输入框 | radii.md：14dp |
| 大卡片及设置分组外侧 | radii.cardGroup：22dp |
| 锚点浮层 | radii.popover：24dp |
| 底部面板及确认弹窗 | radii.sheet：26dp |
| 聊天输入区 | radii.composer：28dp |
| 最小有效触控区域 | sizes.touchTarget：48dp；视觉尺寸可依组件契约更紧凑 |
| 边框 | borders.hairline / thin / focus / strong：0.75 / 1 / 1.5 / 2dp |
| 阴影层级 | elevation.flat / card / raised / floating / modal：0 / 1 / 3 / 6 / 12dp |
| 文字 | typography.pageTitle / sectionTitle / rowTitle / rowSubtitle：22 / 13.5 / 16 / 13sp；正文使用 MaterialTheme 排版 |
| 等宽文本 | typography.codeBlock / codeInline / monoBadge；保留原生终端与编辑器字体配置 |

页面按标题、正文、辅助信息和操作建立清晰层级；字重、行高与字体缩放从已有 typography 读取，正文与辅助文字使用适配实际背景的主题前景，不以降低可读性换取紧凑。颜色、材质、阴影、边框及交互状态统一消费现有主题及语义令牌，特殊规格在所属公共组件内集中定义。布局按可用空间与内容实测宽度响应，窄屏、大字体及横屏优先自然换行、调整排列与滚动，保留必要操作和触控范围；系统 Insets 由唯一宿主管理。动画按[全局动效标准](ui-motion-system-v1.md)定位公共入口，统一消费 AppMotion 与减少动效设置，保留原生交互契约。

## UI 文案与功能指南（全量迁移统一规则）

页面服务于用户的实际操作。文案依据功能、当前状态和决策所需信息组织，统一视觉与文案在同一次业务模块迁移中完成。

### 页面信息层级

- 普通设置：直接显示名称、当前值和操作控件。主题、字号、配色等含义明确的选项以自身名称表达，不配重复解释、帮助图标或指南。
- 复杂功能：主页面集中展示运行状态、组件、配置入口及操作。安装前置条件、实际选项差异、失败原因和下一步随当前状态展示。
- 功能指南：仅在复杂运行环境、工具链、接入协议等确实需要学习或配置知识的功能中设置独立的“使用指南”入口。通过已有页面导航、顶栏和正文组件实现；按该功能的实际使用流程集中组织说明。日常管理页面保持紧凑。
- 风险与授权：影响本次决策的权限范围、长期授权、外部传输、凭据、隐私、覆盖、删除及不可逆后果在相应操作前显式展示。详细背景可进入指南，关键后果随操作显示。
- 异常与恢复：明确失败对象、已知原因及下一步；原始日志通过已有详情入口查看。
- 原生 CLI：保留各 Agent 自身能力、页面字段与执行机制；品牌 Logo 直接使用现有 AgentBrandLogo，安装/更新统一使用真实状态驱动的进度与可展开日志，未知进度不显示百分比。

### 原版内置功能说明治理

先核对功能是否保留及其当前实现，再逐段判断原有说明的实际价值。保留仍适用的前置条件、配置方法、技术机制、兼容性限制、命令及故障排查；压缩重复叙述；删除同义解释、营销介绍、无实用价值的示例、过时操作路径和已删除功能的说明。指南是经过筛选和重组的实用资料，不是把原版长文整体移到新页面。

优先核查 REA、REA 工具分组、Android 开发环境、Android 自动化、MCP、Linux 运行环境、远程服务器及 Skills/插件。仅为确有复杂使用流程的保留功能建立指南；相同知识集中在其所属功能指南，其他入口引用对应位置。主页面不重复常显安装教程和示例提示词。安装或配置未完成时，按当前步骤提供必要提示；完成后优先显示状态和管理操作。普通选项的说明只有在影响选择且标题或选项不足以表达时才保留。

例如 REA 主页面展示安装状态、组件管理、工具分组、Agent 接入、ADB 和诊断，指南收录经核实的接入方式、工具暴露模式及上下文开销、终端命令；删除容器的后果在确认弹窗内说明。Android 开发环境主页面展示工具链、框架、安装/构建状态和测试操作，指南收录有效的 adev 命令、项目路径约束及使用方法；示例项目提示词按实用价值筛选。主题只显示“主题”及当前值。Paseo Daemon 的自动启动行为差异在相关选项处简洁表达，复杂机制按需进入详情。

### 实施要求

使用准确简洁的自然语言，统一 Agent、工作区、运行环境、权限、额度等术语。以当前代码、协议、资源与调用链校验说明；保留真实约束，不延续未经验证的承诺。静态文案使用现有 Android 字符串资源，维护相应语言版本和格式参数；确认无引用后清理废弃键。保留 contentDescription、无障碍提示、输入错误、系统弹窗所需字符串和日志诊断。Agent 内部系统提示词、工具描述、协议字段、执行输出及用户内容属于各自业务层。

功能指南复用公共页面容器与导航，不另建全局帮助系统。迁移者按模块同步完成内容筛选、指南组织和旧说明清理；交付时注明尚未确认的语义、重要风险及必要例外。公共资源与导航入口由总控协调，避免并行覆盖。已确定删除的功能随入口与资源一并清理。

## 一次性迁移清单

先从最新 main 整合设计提交，核对保留功能和待删除功能；不为已决定移除的浏览器、小应用、遥测功能继续改 UI，实际删除范围由项目负责人确认。以现有实现与实际入口为准。

| 范围 | 必查入口 |
| --- | --- |
| app / core-navigation | MainActivity、FloatingChatActivity、CrashActivity、系统 Insets/返回、路由状态恢复 |
| feature-chat | ChatTopBar、ChatComposerArea、ChatTimeline、ChatDialogsHost、ChatHistoryDrawer、各 Agent overlay、工作区选择、附件与状态 |
| feature-settings | SettingsRows/SettingsDesign 重复职责；全部保留 Provider 的登录、模型、MCP、权限、提问、额度、安装、诊断、主题 |
| core-ui-components | Markdown/代码/公式/图表、结构化执行成果、回复操作、媒体预览、统计、共享/导出、权限、首次引导 |
| feature-files / feature-ide | 文件管理、文件树、工作区、Git/Diff、编辑器、日志、导入与分享 |
| core-terminal-view / feature-run / feature-notes | 原生终端外围、快捷键与标签、运行控制、笔记 |
| core-designsystem / core-ui-theme | 公共控件、主题、焦点、回弹、浮窗、动效；收口旧重复代码 |

迁移原则：业务默认直接引用公共组件，已有控件不在功能页面重复实现；缺失能力优先补充对应公共层的内容插槽、语义状态或尺寸规格。特殊平台窗口、终端、媒体、协议原生渲染等保留必要的原生调用，并在新增调用处以 `// ui-native: 具体原因` 标记。先验证公共组件与依赖编译，再按实际入口替换；不重写业务、渲染或原生协议。扫描直接 AlertDialog/ModalBottomSheet/DropdownMenu/TextField/Button/局部动画/固定颜色和圆角，逐项分类为替换、平台原生、专用渲染或已删除。保留有理由的例外并记录，而非机械禁止所有原语。删除确认无引用的旧实现。现有静态检查支持全量候选审计以及基线差异门禁：新增非公共组件调用与应用 UI/资源中的 Emoji 触发失败，后端文本候选需要人工核查；颜色及动效仍按语义审查。CI 运行增量检查，既有残留继续逐项迁移，不能把基线豁免视为验收。建立静态检查和实际回归；覆盖深浅色、横竖屏、大字体、TalkBack、减少动效、IME/系统返回、运行中切换、权限审批、失败重试以及原生 CLI。未编译、未迁移、未真机验收不能标为已完成。

当前设计规范已经确认，公共组件与预览是候选实现，迁移及构建由约定外部环境完成。
