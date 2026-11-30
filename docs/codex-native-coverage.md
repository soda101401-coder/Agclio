# Codex 原生集成：源码交付与验收边界

## 职责与依赖

- Android：操作入口、配置展示、授权交互、运行环境及组件管理。
- Rust Bridge：官方 app-server JSON-RPC 转发、订阅、审批关联、事件重放、实例代次及请求生命周期。
- Rust Runtime：进程执行、stdio、PTY、进程树回收。复用现有运行环境计划；Android/Linux 兼容工作独立。
- Codex CLI：模型调用、执行、沙箱、权限判定、任务及队列。禁止为已有官方能力另建 Agent 或工具执行机制。
- 保留 ACP/Paseo 等公共能力与旧远程 Go 服务兼容。旧接口不意味着本地 Go 依赖。

## 源码覆盖

| 能力 | 实现路径 | 交付边界 |
| --- | --- | --- |
| 登录、额度、模型、推理、计划 | 官方 account/model/turn RPC | 真实账号待验收 |
| 权限、审批与用户问答 | 原生权限配置、请求/回复、服务端回读 | 选择不等于生效；旧服务可能无回读 |
| 会话、历史、队列、分叉、回退 | 原生 thread/turn/queue RPC | 超时与断线恢复待验收 |
| MCP、Skills、Plugins、Hooks、Features | 原生列表、配置及管理 RPC | 依实际 CLI 能力启用；未知状态不等于成功 |
| Goals、后台终端、子 Agent 历史 | 原生目标、后台终端管理、经核验的子线程 | 子 Agent 独立控制未实现 |
| Rules | 配置层发现、只读文件及 execpolicy check | 不开放未经原子冲突保护的直接写入 |
| TUI | 官方 CLI，实验性共享 App Server | 默认不启用共享；无独占接管保证 |
| Cloud、远程控制 | 官方 CLI 云端任务、主机侧原生远程管理 | 官方配对客户端未实现 |
| 原生命令流及控制 | `CodexNativeCommand`：原生 processId、outputDelta、write、resize、terminate，固定 App Server 代次 | 显式调用，限时限量，不覆写权限；订阅 Attached 后再 run，流断开/序号跳跃表示未确认；不自动重放或重新执行；待 UI 与实际 CLI 验收 |
| 原生 Shell 诊断 | 官方 `command/exec` 缓冲模式，复用本地 Rust RPC 与实例代次 | 固定无写入探测，检查 cwd、管道、stdout/stderr 和退出码；不覆盖权限、不消耗模型推理；尚未接 UI 或真机验收 |
| Rust 事件与请求 | 有界队列、重放、审批快照、实例代次、超时分类 | 不自动重发结果未知的任务 |

## 验收顺序

当前为源码收口阶段，不声明已经通过构建、CI 或真机测试。待用户统一构建时：

1. 编译 Android 各模块及两个 Rust 组件；确认无新增本地 Go 依赖。
2. 在目标 Linux 环境与实际 CLI 版本下验证登录、模型、发送、工具审批、问答、停止、重启、历史恢复。
3. 验证服务代次切换、附件、队列、目标、配置及多步骤操作；测试旧端点不支持新 RPC 时的降级反馈。
4. 通过 `CodexBridgeClient.inspectNativeToolExecution` 在已选独立 Linux 上显式执行固定探测，确认退出码 23 及两个输出标记；分别记录原生拒绝、不支持、结果未知，不重试或修改权限。成功只证明该命令能运行，不证明完整沙箱隔离、Agent turn 内工具执行或流式 PTY。随后验证官方流式 `command/exec/outputDelta`、`write`、`resize`、`terminate` 及实际审批和拒绝行为。验证事件断线及积压、审批重放、RPC 超时、退出和进程回收，不以重发掩盖未知结果。
5. 验证公共 UI 规范及所有新增入口；单独验证实验共享 TUI，未通过前不默认打开。
6. 核对旧远程 Go 兼容与其他 Agent 不受影响。

未完成事项：所有前述实际运行验收；远程旧协议缺少本地代次保证；跨页面确认期间的状态变化仍须测试；子 Agent 控制、规则手动编辑、远程客户端和无中断 TUI 接管不列入当前交付。不要为追求接口数量继续扩展。官方协议参考 [App Server](https://developers.openai.com/codex/app-server) 和 [协议定义](https://github.com/openai/codex/tree/main/codex-rs/app-server-protocol)。另见 [迁移验收](rust-bridge-migration.md)。
