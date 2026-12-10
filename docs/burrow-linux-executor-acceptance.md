# Burrow Linux 执行器验收记录

## 锁定输入

- Burrow：`RickyTr99/burrow@a41d53cb6e45ae5050e0a3b3e2753b5a413a5cce`
- Termux PRoot：`c0b2d098469a64a88c0a7e240b1a1dc252988cdb`
- Agclio PRoot：`native/proot/source-lock.json` 的 `enhanced` profile；`0001-scoped-link2symlink-upstream-candidate.patch` 未激活。
- Burrow 产物：`lib/arm64-v8a/libburrow.so`，使用现有 `ElfRole::Loader` 校验，不作为 Android JNI 加载。

## 硬链接兼容性门禁

Burrow `src/l2s.c` 和锁定 PRoot 都使用 `.l2s.` 中间链与四位计数后缀，但它们不是仅凭名称就可登记为同一格式：

- Burrow 使用 rootfs `/.l2s`，失败时在源文件目录旁回退；PRoot 还支持由 `PROOT_L2S_DIR` 指定的 host backing directory，并用已打开的目录 fd 保护后续操作。
- Burrow 的空闲 suffix 搜索上限为 999；锁定 PRoot 的链、计数增长和冲突处理范围不同。
- Burrow 使用 seccomp/SIGSYS 处理 guest syscall；PRoot 的 `link2symlink` 在 supervisor 中翻译 syscall。两者需要真实运行夹具验证 `stat/readlink`、rename/unlink、成员 link 和并发计数更新。
- Agclio 的 scoped hardlink patch 仍是未接受候选，Burrow 不得读取或写入该候选的外部 managed backing。

生产选择器只允许 Burrow 启动 `CLEAR` 或自己拥有的 `BURROW` rootfs，不直接消费 PRoot/Crest 的非空 metadata，也不将其登记为 PRoot。用户可明确确认并停止目标环境后，复用既有 PRoot/Crest 硬链接中性化转换再选择 Burrow；转换支持 PRoot 的两级中间链接，先验证所有引用的 backing，再原子替换为普通文件。禁止迁移 managed/unknown metadata；非空 Burrow metadata 的反向切换和 PRoot/Burrow 的无转换双向兼容仍需隔离设备验收。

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

`.l2s` 位于 rootfs 内，是可替换层；`projects`、`/workspace` 和 Agent 持久数据则是跨 rootfs 变更保留的 bind 源。执行器对 bind 目录里的硬链接同样做 link2symlink 模拟，因此必须保证：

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
