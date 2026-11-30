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
