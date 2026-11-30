# OpenCode Rust 配置迁移（阶段二）

基于 dfb2e5e。仅独立 glibc Linux 原生 OpenCode：Rust host 新增认证 `/api/local/opencode/config`，Android 通过现有宿主、运行环境锁及 Linux 租约调用。原环境 `/root/.antigem_bridge/opencode/{custom_providers.json,mcp_servers.json,opencode.json}` 格式保留，不导入至其他环境；未修改原生用户配置。Rust 串行读写，拒绝损坏 JSON、目录重定向与未管理 overlay 条目冲突，使用私有临时文件、fsync、原子替换及 redo 记录恢复三文件更新。启动先恢复记录和准备 overlay；设置保存后仅重载当前绑定，不启动新服务，不自动重发失败变更。旧远程 Go 原路由保留；本地 config-only 模式拒绝旧 CRUD，只保留状态和模型探测。MCP 仍由 OpenCode 原生 client 执行。

提供商 CRUD 移植原 v2 package/settings/models/capabilities/compatibility、密钥留存/清除和 ID 生成，旧 overlay 其他字段及其他未管理 provider/MCP 保留。尚未移植 Go models.dev 动态 catalog ID 保留集合及模型探测/能力识别，现阶段仍走旧只读兼容入口；不声明全功能等价。旧版已经运行的 Go binary 不会热更新，安装新 APK 后需验证其配置写入已停用。Guest rootfs 的 canonical 检查非原子，仍需设备验证权限及实际映射。未构建、未运行测试、未合并 main。已添加 Rust 源码用例覆盖旧数据/密钥保留、非法 JSON 拒绝覆盖。后续补模型能力发现、原生 MCP OAuth 与公共附件调用。

## 阶段三：模型发现迁移

本地模型列表和能力探测由 Rust 接管：OpenAI/Anthropic `/models`、端点显式能力字段、Ollama 有界并发 `/api/show`、models.dev 缓存与模型 ID 归一化/多数决策/额度众数，保留原来的来源标记。旧目录及缓存文件继续读取；创建 provider 也避开缓存目录中的内置 ID。保留的 key 只允许用于原 base URL 与认证类型，禁用 HTTP 重定向，不回传密钥或远端错误正文。Android 复用同一配置接口，模型探测不重载服务。config-only Go 仅保留 status，远程和非独立 Linux 路径保留旧行为。HTTP 探测发生于 Rust 宿主网络，代理与 TLS 行为可能不同于旧 guest Go；未知能力按旧逻辑保留缺省值，未做真机对照。未构建、未运行测试、未合并 main。
