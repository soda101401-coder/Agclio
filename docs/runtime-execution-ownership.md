# 公共执行所有权（2A）交接契约

适用 Android Rust Host、Runtime Core、Termux 与独立 Linux。公共执行层负责准入、进程树监管、持久执行证据和共享工作区恢复互斥；Memory、History、Checkpoint 数据格式、业务事务、UI 路由由对应业务组负责。

## APP 公共宿主

APP 的前台宿主服务在收到普通启动命令后调用 `LocalServerManager.initializeRustHost`。该入口使用 APK 内置的 Android Rust 原生产物，发布运行状态前验证公共 Bridge 的健康响应。远程连接继续使用独立的远端连接流程。环境安装完成后的回调负责启动已选择的 Agent。显式启动本地服务时，公共 Bridge 先完成健康检查，再处理旧服务兼容清理和 Agent 启动。


## 默认环境与现有实例

默认环境由新执行计划读取。已连接的 Codex、OpenCode、Claude 和 AGY Hub 请求以宿主及实例代次为准。Codex 和 OpenCode 目前各有一个本地服务槽位。新建会话先检查槽位所绑定的环境，发生冲突时保留已有服务，并报告需显式重启对应服务。Rust 校验 Codex 停止请求携带的代次，拒绝作用于后续实例的迟到请求。ACP 恢复从会话记录定位原环境，原环境无法解析时提示失败。

## 执行准入

- Android 普通本地执行调用 RuntimeEnvironment.start(RuntimeLaunchRequest)，通过 RuntimeExecutions 返回执行句柄。Termux 与 Android 原生共享 termux 租约目录；独立 Linux 使用各自 agclio-* 目录。禁止直接使用不受管的后台化启动代替前台进程所有权。
- LinuxEnvironmentLease.use / useTermux：共享 owner.lock 与 use.lock。Rust Runtime Core 通过 environment-use marker 持有同一 use.lock 的 OFD 读锁；不允许降级为仅进程组监管。
- stdio-v1/pty-v1 先建立原生记录并完成握手，持久发布 execution ticket 后才写入启动帧。直接原生 Agent 宿主及终端记录遵循同样的先记录、后启动约束。
- RuntimeStdioProcess.persistedId 与 RuntimeExecutionHandle.persistedId 表示实际原生执行记录，不能用随机 UI ID 代替。退出状态、停止请求或 HTTP 完成不等于清理证明。
- LinuxEnvironmentLease.confirmed / Use.finishFromRecord：核验精确记录 ID、transport、终态、退出码、外层清理确认及不活跃 lease。125 或不可确认清理保留票据。原生 session-seal-unstarted-v1 可在排他维护下封存尚未注册且没有部分状态的记录；封存后迟到启动不得再认领该 ID。 终端记录自动回收同样要求 cleanupConfirmed、leaseInactive、有效 transport、退出码及 revision；LOST 或其他未获清理证明的记录永久保留供恢复诊断。

## 共享项目恢复

- Android 调用 LinuxEnvironmentLease.prepareSharedRestore(context)（IO 线程）可准备所有环境目录及回收已确认闲置的执行票据。这只是预检，不是恢复授权；不强停活动执行、不删除未知票据。
- Rust 服务通过 persistence_scope::acquire_restore(lease_root, selected, app_files) 获得 RAII guard，或使用既有 with_scope(..., restore=true, ...) 持有整个业务工作线程期间的 guard。Termux 与 Linux 同样适用。必须持有至实际文件修改和 Git 子进程清理结束。
- 排他锁顺序：全局 no_backup/linux-environment-admission-v1.lock → 按环境 ID 排序的 owner.lock/use.lock；新租约目录发布与全局锁互斥。现有维护标记及未确认票据阻止恢复。
- Rust 非恢复公共项目执行可调用 acquire_shared_project_use()；普通 Git、IDE、共享项目文件管理、HOME 跨范围传输、压缩/解压及上传已在实际写入路径持有该 guard。阻塞与流式任务在工作线程内持有，直到真实操作结束，不因 HTTP future 被取消就提前释放。普通 Git 还把同一 admission inode 交给 Runtime Core；Runtime Core 在握手前取得第二个 OFD 读锁，并在 fork worker、清理 Git 子进程及回收后代完成前持续持有。超时先请求监督器优雅退出，不再在清理未确认时 SIGKILL 外层监督器。短同步操作持有至返回，流式上传在临时文件发布或清理前保留准入。Checkpoint Git 复用其外层恢复 guard，禁止在排他持有期间嵌套取得共享锁。
- Android-hosted restore 对同 UID 可见进程做额外空闲检查，仅排除已核验的 Android 应用进程、当前 Rust Host 及其真实 Runtime Core 祖先。无法验证的本地进程阻止恢复，不自动杀死或认领它们。通过 /proc stat 识别已停止执行的僵尸/死亡进程，并校验进程启动时间，避免把 PID 复用或空 cmdline 误认作退出。Android 对 app_process 或 Runtime Core 的 cmdline 施加限制时，使用可验证的 /proc/<pid>/exe 作为身份补充；两者都无法验证时仍然 fail closed。

## 持久终端及后台服务

- Termux 持久 tmux server 由 RuntimeHostService 启动 tmux -D，客户端 -N 不得自动创建后台 server；旧 socket 对应的有效会话仍可重连。客户端退出只解除客户端准入，不代表服务端进程树退出。
- Runtime Core 的 tmux-recover-socket-v1 仅在排他准入下调用；固定 app 私有 socket 必须是同 UID、同 inode、确实拒绝连接且没有可见的 tmux 进程，才清除残留 socket。活跃/未知 socket 不清除。
- Paseo Termux 与独立 Linux 均使用官方 daemon run 前台模式，保持原有实例发现、配置和认证；已有独立运行的旧 daemon 不强行接管。
- 参考：https://github.com/tmux/tmux/blob/master/tmux.1 、https://paseo.sh/docs/cli 。

## 剩余限制与验收

- 本轮只提交源码和回归 fixture，未构建、未运行测试或真机验证；Android /proc 可见性、OFD 锁支持、tmux 包版本、Paseo 前台启动、跨进程 FGS 生命周期均需构建后验收。
- 已运行但无法取得原生清理证明的旧票据保持阻塞；旧版脱离 Runtime 监管的进程需要用户正常停止，不能仅凭 socket 消失认定旧后台任务结束。Android 进程可见性不是任意外部进程的完备证明。
- 远程服务保留独立协议契约。其他业务组需使用上述准入契约，完成本地业务路由及旧 Go 所有权交接；不以公共执行层提交替代业务退役验收。
