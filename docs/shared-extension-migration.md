# 公共扩展迁移记录

## MCP 目录

Android 保留现有 SharedMcpManager 和各 Agent 原生配置投影，Rust 宿主通过 `/api/local/shared-mcp/catalog` 管理原 noBackupFilesDir/shared-mcp.json，启动时由 Android 显式指定文件；旧 AtomicFile 恢复后读取，不迁移到第二个目录。GET 返回 catalog 与 revision，POST 使用 revision 比较并原子替换，冲突时必须重新读取。原配置 ID、分配及现有字段不变。Rust 不执行 MCP 或连接第三方服务。远程及无 Rust 产物的 APK 保留原本地目录读取写入；已选择 Rust 的请求出错不得自动切换写入者。当前凭据仍保留原文件格式（未完成独立安全存储）。

## 剩余服务依赖（待后续核对实际环境与调用）

- Skills: AgentSkillsClient / AgentSkillsPanel / ChatViewModel -> /api/agent-skills/{inspect,install,update,remove,assign,agy-plugin} 及根列表；Go 使用 AGCLIO_COMPONENTS_DIR/skills 或 ~/.agclio/skills，按原生 Agent HOME 和配置环境变量投影，保留 .antigem-source.json。Rust 旧列表不等价，不切换生产调用。
- AGY Hub: AgyBridgeService 及原生 Hub 客户端 -> /api/status、/ws、账户、模型、额度、会话等。保留本地 Go 兼容及远程 Go；独立迁移任务负责原生 RPC。
- RustBridgeRelay: 预览代理保留独立上游；其 /api/status、/api/server/info、/ws、Agent 专属路由尚未由统一连接管理替代。
- 公共项目/文件/Git/Memory/Checkpoint 与其他 Agent 路由由各自并行任务收口。不得通过公共目录迁移宣称全部 Go 依赖已清除。
- Android LocalServerManager 继续持有独立 Rust 宿主及 legacy 状态；后续需统一连接代次和环境绑定，保留真实健康结果，未完成前不清理 Go 打包或启动。
- 禁止构建；本次仅增加源码及未执行的回归用例。

## 独立 Linux Skills 过渡

仅在已安装独立 Linux 且无 Go Bridge 时启用 guest-skills-catalog-v1。Android 按选定环境获取租约，并检查宿主身份和运行环境；Rust 读取现有 guest /root/.agclio/skills、各 Agent 原生技能目录、来源记录及 Claude 旧插件 manifest。绝不从 Android HOME 猜测 guest 目录。分配使用原共享链接约定，禁止覆盖或移除未管理的原生目录，不建立新库。其他环境仍走原 Go。无法安全解析的原生链接或不同 guest HOME 明确报告错误，而非显示空安装状态。

GitHub inspect/install/update/remove 和 AGY plugin installer 尚未迁移到 Android 下载任务及官方 Agent 入口，无 Go 模式明确报告未迁移；Termux、Ubuntu 和远程 Go 保留原完整实现。Rules 的 Agent 原生管理继续保留，不建立重复规则目录。新增用例仅源码，未执行。
