# Go Bridge 迁移验收

最终以移除本地 APK 的 Go 执行依赖为准。旧版远程 Go 服务仍可使用现有协议。每个阶段须用现有前端、真实 CLI 和独立测试验证，再从本地 Go 路由移除已迁移的调用。

| 阶段 | 职责与目前状态 | 验收 |
| --- | --- | --- |
| 1 | Rust Runtime Core 负责 PTY、stdio、子进程回收，Rust Bridge 负责本地服务生命周期和事件传输。Codex 核心路径已有 Android 预览入口。 | 禁止启动本地 Go 后验证启动状态、RPC、事件恢复、CLI 异常退出与重启。 |
| 2 | Codex 历史用量、上传附件、Cloud 及 CLI 安装更新已接入独立路径。Cloud 复用官方 CLI 和已绑定的 Rust 进程监管。带两份 ARM64 Rust 二进制的构建可在已安装独立 Linux 被选中时使用此路径。参考 `pkg/codex` 与 `pkg/handlers`，复用现有组件索引和文件系统映射。 | 用预览 APK 完成官方授权，从前端发送并结束真实任务，验证审批、附件及重启后历史。 |
| 3 | 逐个接通 OpenCode、Claude Code 和 AGY，复用同一进程监管、连接与错误契约。AGY 由并行任务负责，在单独验收后接入。 | 每个 Agent 独立验证已安装组件、账号、任务及进程回收。 |
| 4 | 收口仍由 Go 提供的文件、Git、检查点、会话和其他共享服务。用路由清单和实际调用方核对覆盖，清理本地启动和打包依赖。 | 在本地构建中移除 Go 产物，回归启用的 Agent 和公共功能后再切换默认启动路径。 |

OpenCode Mobile 的 `engine/phone` 提供独立 Rust 守护进程，按模块管理启动、持久状态、调度和上游客户端。`startup.rs` 使用父进程管道监测所有者，并有独立生命周期测试。Agclio 复用自己的 Runtime Core 与运行环境规划，按职责迁移 Go 接口。参考 [OpenCode Mobile 的 Rust 引擎](https://github.com/Eslamasabry/opencode-mobile-next/tree/master/engine/phone)。

## 宿主与 Codex 绑定迁移（待验收）

Rust APK 在本地模式下由 LocalServerManager 持有 Android 宿主进程，不等待环境安装、Agent 选择或账号登录。Codex 使用同一个已认证宿主连接，通过 `POST /api/local/codex/bind` 传入现有 RuntimeEnvironment 生成的启动计划，通过 `POST /api/local/codex/stop` 释放子进程；RPC、事件、附件和历史元数据继续使用原协议。子进程退出、启动失败和环境切换不应退出宿主；启动和停止串行，重绑定使用新事件代次。宿主的状态与旧服务状态分别记录，最终须收口至公共状态接口。

本次没有迁移组件下载、其他 Agent 和公共服务路由，也没有去除旧本地 Bridge 的打包与启动。现有旧服务仍在为未迁移调用方工作，不代表 Go-free APK 已完成。新增 CI 以模拟 CLI 验证宿主存活、失败、退出、停止和重新绑定；Android 编译及真实账户、真实任务和设备环境切换须另行验证。
