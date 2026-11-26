# Paseo 设置与执行链路修复设计

## 意图

让 AntiGem 用户可以从“设置与偏好”完整配置 Paseo Daemon，并用同一份配置完成真实 WebSocket 握手、工作区/Provider/模型/Profile 同步和 Agent 执行。现有自动发现保留为默认路径，但不再是唯一入口。

## 目标

- 增加与 Codex、Claude Code、OpenCode 同级的 Paseo 设置页，并让聊天齿轮直接打开该页。
- 支持自动发现和手动 WebSocket 连接；支持官方 Local Credential、Daemon 密码和明确的本地无认证模式。
- 以真实 WebSocket hello、工作区、Agent、Provider/模型/Profile 请求作为连接测试依据，并分别呈现离线、不可达、认证失败、协议不兼容和工作区为空。
- 让保存的连接配置贯穿 `PaseoDaemonClient`、`PaseoChatBackend`、`ChatViewModel` 和聊天 UI；创建 Agent 时使用用户选择的 `provider/model/profile`。
- 提供用户主动触发的执行验证，验证会创建真实 Agent 并显示工具/日志/最终时间线。

## 非目标与约束

- 不恢复旧版独立 Paseo 团队 UI，不引入 Jarvis。
- 不改 AGY、Codex、Claude Code、OpenCode、Termux、Bridge 或发布机制。
- 不修改用户已有 Daemon 配置；手动模式不检查 `.verified-install` 或 AntiGem 专用目录。
- 不记录密码、Local Credential 或 Keystore 明文；无认证只能在用户明确选择且目标为本机时启用。

## 方案

1. 增量扩展现有 Kotlin WebSocket 客户端（采用）：新增 Paseo 配置/安全凭据存储、诊断状态和设置页；复用现有聊天时间线与生命周期。改动最小，能保持 Android 现有依赖边界。
2. 嵌入 Paseo 官方 TypeScript client/server：协议覆盖面大，但会引入新的运行时/打包边界，超出本轮约束。
3. 仅在 UI 外包自动发现：无法满足手动连接、认证和真实执行验收，排除。

## 设计决定

- `PaseoConnectionPreferences` 保存模式、地址、认证类型、数据目录和连接密码；不额外引入密码加密层。
- `PaseoLocalDaemonAccess` 负责自动发现和 Local Credential；手动连接直接使用用户地址，不经过安装目录或 pid 锁限制。手动 Local Credential 从用户指定数据目录读取，读不到时显式失败。
- `PaseoDaemonClient` 接受配置对象，hello 使用官方 `localCredential`、`password` 或用户明确启用的无认证；新增 server info、workspaces、providers、models、profiles 查询和可分类诊断。
- `PaseoChatBackend` 暴露连接诊断、Provider/模型/Profile/工作区状态；草稿和子 Agent 继承明确选择，不再回退到 `claude`。
- 设置页只做配置、测试连接、重新连接和主动执行验证；测试连接不创建任务。执行验证显式创建 Agent，进入现有时间线并继续使用权限、停止、恢复和重连能力。

## 验收重点

测试必须覆盖：配置持久化不泄露敏感值、手动模式绕过专用安装目录、认证失败不降级、握手和目录查询成功才算连接成功、空工作区被单独报告、Provider/模型/Profile 选择进入 create 请求、执行验证不被“在线”状态冒充。

## 启动生命周期结论

AntiGem 默认启动链只负责自己的 Termux/IDE Bridge，不把 Paseo Daemon 无条件塞进 `LocalServerManager` 或 `AntiGemService`。Paseo 仍由 `PaseoChatBackend` 在首次使用/同步时按需发现或启动；后续若增加“由 AntiGem 管理”开关，应记录本次启动的 `PASEO_HOME` 与实例身份，退出时默认不停止已有 Daemon，只有用户明确授权且实例仍匹配时才调用官方停止命令。
