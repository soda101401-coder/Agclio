# Burrow Linux 执行器验收记录

## 锁定输入

- Burrow：`RickyTr99/burrow@a41d53cb6e45ae5050e0a3b3e2753b5a413a5cce`
- Termux PRoot：`c0b2d098469a64a88c0a7e240b1a1dc252988cdb`
- Agclio PRoot：`native/proot/source-lock.json` 的 `enhanced` profile；`0001-scoped-link2symlink-upstream-candidate.patch` 未激活。
- Burrow 产物：`lib/arm64-v8a/libburrow.so`，使用现有 `ElfRole::Loader` 校验，不作为 Android JNI 加载。

## 硬链接兼容性门禁

Burrow `src/l2s.c` 和锁定 PRoot 都使用 `.l2s.` 中间链与四位计数后缀，但它们不是仅凭名称就可登记为同一格式：

- Agclio 的 Burrow 在 rootfs 的 `/.l2s` 中创建新链。同一可写项目挂载内的普通文件允许使用该存储，其他外部绑定只尝试原生硬链接；PRoot 还支持由 `PROOT_L2S_DIR` 指定的 host backing directory，并用已打开的目录 fd 保护后续操作。
- Agclio 的 Burrow 后缀和计数上限为 9999；锁定 PRoot 的链、计数增长和冲突处理范围不同。
- Burrow 使用 seccomp/SIGSYS 处理 guest syscall；PRoot 的 `link2symlink` 在 supervisor 中翻译 syscall。两者需要真实运行夹具验证 `stat/readlink`、rename/unlink、成员 link 和并发计数更新。
- Agclio 的 scoped hardlink patch 仍是未接受候选，Burrow 不得读取或写入该候选的外部 managed backing。

生产选择器只允许 Burrow 启动 `CLEAR` 或自己拥有的 `BURROW` rootfs，不直接消费 PRoot/Crest 的非空 metadata，也不将其登记为 PRoot。用户可明确确认并停止目标环境后，复用既有 PRoot/Crest 硬链接中性化转换再选择 Burrow；转换支持 PRoot 的两级中间链接，先验证所有引用的 backing，再原子替换为普通文件。禁止迁移 managed/unknown metadata；非空 Burrow metadata 的反向切换和 PRoot/Burrow 的无转换双向兼容仍需隔离设备验收。

## 增量补丁验收

在锁定版本上按清单顺序应用补丁。下列检查需使用新 APK 的 `assets/burrow/source.txt` 确认补丁哈希，旧版本结果仅供对照。

| 补丁 | 重点 | 验收方法 |
| --- | --- | --- |
| 0006 | 硬链接更新、描述符身份 | 在创建链接前打开文件，随后用 dup、dup2、F_DUPFD_CLOEXEC 和 AT_EMPTY_PATH 检查计数。验证无效 unlink、同组 rename、NOREPLACE 和 EXCHANGE 后内容和计数。高位 FD 需可分配 256 及以上的描述符。 |
| 0007 | 绑定路径与只读语义 | 同时测顶层绑定与多级绑定，覆盖相对路径、目录 FD、嵌套只读目录、符号链接和 `..`。检查打开已存在的只读文件不会在文件被并发删除后重建它。 |
| 0008 | SysV 共享内存 | 在 IPC_RMID 后仍有映射时重新附加，最后一次分离后 IPC_STAT 与 shmat 必须拒绝旧 ID。再验证 fork、异常退出和超过 60 秒仍有映射时的清理。 |
| 0009 | 运行时错误处理 | 用不可扩展的统计文件确认统计初始化失败时 guest 仍可运行。核对套接字地址截断和信号量超时。 |
| 0010 | 相邻共享内存映射 | 同一段连续挂载两次，先卸载低地址，高地址仍可读且能独立卸载。另测 mprotect 拆分后的单次挂载能完整卸载。 |
| 0011 | openat2 与绑定目录 linkat | 在无嵌套挂载的目录 FD 下检查 BENEATH 内部相对链接、越界拒绝、IN_ROOT、NO_SYMLINKS、NO_MAGICLINKS 和 open_how 长度。绑定内目标已存在应为 EEXIST，源缺失应为 ENOENT。 |
| 0012 | openat2 打开模拟硬链接 | `openat2-hardlink` 检查双成员和删除别名后的单成员，核对 inode、计数、内容和 O_PATH 类型。真实符号链接仍受 NO_SYMLINKS 限制，独占创建保留 EEXIST。 |
| 0013 | 项目目录硬链接 | 在可写项目挂载下建空测试目录作为 bind 参数。检查共享写入、第三个链接、重命名、删除和计数。宿主侧核对项目内无 `.l2s.*` 文件，切换执行器前还原可读文件。 |

0012 仅处理 rootfs 路径末尾由 Burrow 管理的普通文件。内核按原始范围固定末项，执行器核对私有存储目录、两级链接格式和文件 inode 后再打开。外部绑定、仅缓存查找和目录请求不使用这条路径。旧环境迁移导致 inode 与存储名不一致时，受限打开会拒绝该链。

受限打开固定目录 FD，由内核按原始路径解析。无法用一次内核查找表达的虚拟挂载、部分绝对路径或系统禁止读取自身参数时返回 ENOSYS，供调用方回退。0013 在同一可写 `/opt/agclio/projects` 或 `/workspace` 挂载内，原生 linkat 返回 EACCES 或 EPERM 时，复用 rootfs 私有存储和锁。父目录按挂载根固定，拒绝经过符号链接的父目录。普通单链接文件通过 RENAME_EXCHANGE 原子替换为成员，后续链接共享 inode。其他挂载保留 EXDEV 回退。项目文件在宿主侧可见为指向私有存储的符号链接，依赖下述维护流程。

0006 使用实际描述符路径识别可能的模拟硬链接，普通单链接文件的 fstat 也可能增加一次读取。验收时单列 fstat 成本。模拟链更新仍是多次文件操作，需在隔离环境注入空间不足、锁不可用和异常终止，检查悬空成员、孤立 backing 和计数。0008 依赖 Linux 映射持有打开文件描述及其共享锁，沿用延迟回收，未实现精确的 shm_nattch 统计。

## 隔离夹具

在独立 rootfs、独立 Agent profile 和独立外部 bind 目录运行，禁止使用正式账户、聊天、附件或登录目录：

```sh
sh core-platform/src/test/resources/linux/guest-hardlink-probe.sh /tmp/agclio-burrow-bind
core-platform/src/test/resources/linux/guest-hardlink-boundary /tmp/agclio-burrow-root /tmp/agclio-burrow-bind
```

对每个执行器分别记录：

1. 创建、读取、`stat`/link count、删除、重命名、已有成员再次 link。
2. 八个子进程同时创建/删除同一组的独立名称，并检查 count、内容和 backing 是否残留。
3. PRoot 写→Burrow 读、Burrow 写→PRoot 读、重启后双向切换；比较 rootfs digest、`.l2s` 目标链和独立 host `lstat`。
4. rootfs↔bind 的 `linkat`/`renameat` 必须返回 `EXDEV` 或明确拒绝，外部 bind 目录不出现 `.l2s` backing，rootfs 外持久化目录不被污染。

当前 APK/目标设备证据尚未完成时，夹具结果只能作为主机/隔离测试结果，不能写成 Android 兼容性通过。

## 持久化绑定目录的 `.l2s` 不变式

`.l2s` 位于 rootfs 内，是可替换层；`projects`、`/workspace` 和 Agent 持久数据则是跨 rootfs 变更保留的 bind 源。旧环境和其他执行器可能已经在 bind 目录中留下指向 rootfs 的模拟链接，仍须维护以下约束。

- rootfs 备份、恢复、更新、重置、卸载和执行器切换前，先把持久化目录中的 `.l2s` 链接按 backing 还原为普通文件；backing 已消失的成员保持原样并在环境检查中报告为损坏，不静默改写。
- `/workspace` 可以是任意 host 目录，无法从固定路径推断。每次启动把本次 bind 的 host 源登记到 `filesDir/linux-executors/<environment>.binds`，rootfs 变更前的还原扫描使用该登记表；登记失败只降级为固定目录，不阻断启动。
- 还原必须在独占维护租约内执行：运行中的 guest 可能仍持有这些文件的描述符，启动路径不主动改写链接。
- 备份继续跳过 `.l2s` 本身；还原依赖上述还原步骤，而不是把 store 打进 rootfs 备份。

对应实现：`LinuxSystemBindings.scanPersistentLinks` / `dematerializePersistentLinks`，`LinuxEnvironmentManager.recoverPersistentLinks` / `rememberBindRoots`。设备验收需覆盖：bind 目录含硬链接 → 执行器 link2symlink → 更换 rootfs → 持久化文件仍可读；以及删除 `.l2s` 后环境检查报告受损而不是继续启动。

## Burrow 限制和 Android 核查

上游源码/README 记录：`O_TMPFILE` 返回 `EOPNOTSUPP`，带 resolve flags 的 `openat2` 返回 `ENOSYS`；只读 mount 和 tmpfs 大小不强制；没有 PID/user namespace；PTY 与进程监管仍由 Agclio 现有 Rust runtime-core/RuntimeHost 链路负责。

必须分别记录以下实测结果：

- `readelf -lW libburrow.so`：AArch64、freestanding、所有 PT_LOAD 至少 16 KB 对齐；APK 内 SHA-256 与 bundle 一致。
- Android guest ELF 加载、seccomp/SIGSYS、PTY resize、Ctrl-C、SIGTERM、后台子进程退出和 execution receipt。
- Android 16 KB page-size 设备及 Android 17 目标设备上的启动结果。静态 ELF 校验、Linux 主机执行或 APK 成功打包都不等于真机兼容性通过。
- APT/DPKG 的完整事务及 hardlink payload、Git checkout、Node.js、Python、Rust 构建和主要 Agent CLI；每项区分通过、失败、缺少组件和上游已知限制。

参考：

- [Burrow locked source](https://github.com/RickyTr99/burrow/tree/a41d53cb6e45ae5050e0a3b3e2753b5a413a5cce)
- [Android 16 KB page-size guidance](https://developer.android.com/guide/practices/page-sizes)
- [Android 17 CDD](https://source.android.com/docs/compatibility/17/android-17-cdd)
