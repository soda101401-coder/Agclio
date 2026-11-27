# 外围设置 UI 接入交接（临时）

UI 设计真源：当前 UI 分支的公共组件与 docs/ui-design-system-v1.md、ui-foundation-controls.md、ui-feedback-and-execution.md；保留已验收的现有界面。

外围业务基线：1684951b2a77d5bbd7db96fc919bad448c2bcbd2（feature/cli-components，后续以最新远端为准）。
独立 UI 修正提交：a49d9196c47214f8b316ab94e233e201330dd4e4（fix/peripheral-settings-ui）。
该提交仅改变五个设置文件，不修改业务、公共组件或导航契约；已静态核对差异，未构建。

- SharedToolsScreen：统一页面/浮层间距、折叠动画、加载状态和错误反馈，保留版本选择、许可授权、取消、缓存清理等操作。
- SharedMcpSubPage：复用公共分隔线、错误重试，保留原生 MCP 分配及冲突状态。
- AgentSkillsPanel：共享分配状态不再显示为移除，复用分隔线。
- PaseoSettingsScreen：本地服务安装复用公共图标及未知进度加载反馈。
- CategoryScreens：外围扩展入口使用公共间距和说明组件。

当前 UI 分支没有共享工具、共享 MCP、共享技能及 Paseo 安装相关完整后端接口/字符串/导航。不要直接把依赖缺失的页面复制到本分支。总控先整合外围业务依赖，再按五文件实际语义应用上述 UI 修正（可 cherry-pick；冲突以当前公共 UI 为准）。保留新增功能的所有入口。不要整页覆盖最新 UI，也不要恢复 319f757 的旧运行环境 UI 重构。

剩余验收：运行环境选择接入由核心 Agent 提供真实接口，UI Agent 使用现有公共设置行和选择面板显示实际可选环境；共享工具文案随最终 Crest/PRoot/SDK 支持能力核对，复杂指南复用公共导航；共享技能原有文案与旧局部样式纳入现有 UI 巡检。仅交付源码和静态检查，禁止自行 Gradle 构建、APK 打包、安装及发布。统一整合后由构建负责人验收。完成整合后删除本临时交接文件。
