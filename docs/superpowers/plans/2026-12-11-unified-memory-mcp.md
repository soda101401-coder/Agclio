# 共享记忆 MCP：验收要点

- 复用同一个 `agclio-memory` 服务与现有写入权限；App 负责是否挂载，Agent 通过已支持的 MCP 接口调用，不为各模型另建存储。
- 仅向已授权的本机运行环境挂载。远程 Agent 不应收到本机地址或认证信息；用户自行配置的同名服务器不自动覆盖。AGY 的注册仍须以原生能力为准。
- 待验：设置允许读写后，Agent 能发现入口、保存后能在新会话召回；只读时不能写。核对每种实际接入，不把模型说“记住了”当作保存成功。

[原实施计划](https://github.com/soda101401-coder/Agclio/blob/bddb9894fa5619d5d3d1c51f977b6329e0f7243b/docs/superpowers/plans/2026-12-11-unified-memory-mcp.md)
