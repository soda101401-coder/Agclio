# Agclio UI Design System V1

设计定稿：五批公共 UI 及既有主题、导航、浮层规范。公共视觉在 core-ui-theme/core-designsystem，复合 Agent 和聊天内容在 core-ui-components，导航在 core-navigation，业务状态在现有功能和 Agent 模块。

- [浮层、菜单、预测返回](ui-action-surfaces.md)
- [第一批：设置、表单、确认](ui-foundation-controls.md)
- [第二批：顶栏、列表、多选、图标](ui-list-controls.md)
- [第三批：反馈、加载、折叠、执行过程](ui-feedback-and-execution.md)
- [第四、五批：专用交互、内容与应用容器](ui-specialized-and-app-containers.md)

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

迁移原则：先验证公共组件与依赖编译，再按实际入口替换；不重写业务、渲染或原生协议。扫描直接 AlertDialog/ModalBottomSheet/DropdownMenu/TextField/Button/局部动画/固定颜色和圆角，逐项分类为替换、平台原生、专用渲染或已删除。保留有理由的例外并记录，而非机械禁止所有原语。删除确认无引用的旧实现。建立静态检查和实际回归；覆盖深浅色、横竖屏、大字体、TalkBack、减少动效、IME/系统返回、运行中切换、权限审批、失败重试以及原生 CLI。未编译、未迁移、未真机验收不能标为已完成。

当前设计规范已经确认，公共组件与预览是候选实现，迁移及构建由约定外部环境完成。
