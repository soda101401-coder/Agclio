# Agclio 独立 Linux：现行架构与验收契约

本文件是 Linux 主线现行入口。第一至第九阶段的完整开发记录、早期真机观察、社区源码位置、历史取舍和原始验收要求见 [阶段历史](linux-terminal-runtime-history.md)；其中早期“仅终端”“跨进程不支持共存”等表述不再是现行架构。原生补丁、版本与独立候选验收以 [PRoot acceptance](../native/proot/acceptance.md)、[当前锁](../native/proot/source-lock.json) 和 [历史锁](../native/proot/source-lock-legacy.json) 为准。Agent 业务能力以相应覆盖文档及最新实现为准，而不是早期 Linux 记录。

## 1. 现行职责与入口

| 层 | 职责 / 实际入口 |
| --- | --- |
| Android | LinuxEnvironmentManager：固定 OCI 镜像安装、校验、断点恢复及维护；LinuxMaintenanceTransaction、LinuxEnvironmentBackups：原子发布、回滚、备份恢复；SharedTools/ManagedCliProjection/SharedCliReuse：版本库存、绑定与复用；LinuxEnvironmentLease、LinuxPreparationGate：运行及维护准入；RuntimeHostService/Client/Protocol/Journal/Pty：服务所有权和 UI 重连；设置/终端页面：显式操作及诊断 |
| Rust Runtime | native/runtime-core：stdio-v1、pty-v1、terminal-v1、进程监管、信号、持久执行记录、OFD use.lock、外层回收凭据。AndroidHostRuntime/RustProcessRuntime/RustTerminalRuntime 是现有入口，不再增加通用执行器 |
| Rust Bridge | native/local-bridge：认证后的公共业务、原生 Agent 适配及连接；需调用 Guest 的操作通过已有运行计划、执行记录或 persistence_scope 持有相应租约。Go 迁移由公共服务/Agent 任务负责 |
| Guest 执行器 | PRoot / Crest：路径翻译、Guest 程序加载及 syscall 兼容，均非内核级安全沙箱；不负责模型调用、运行服务或软件包业务 |
| Agent CLI | 官方 CLI 自己执行工具、MCP、权限、任务及子 Agent；APP 提供已有环境和状态，不另造通用 Agent 执行层 |

独立 ARM64 Linux 不依赖 Termux 安装。现行五个发行版是 Ubuntu 24.04、Debian 13、Alpine 3.23 (musl)、Fedora 44、Rocky Linux 10；镜像摘要与兼容目录由实际 catalog 确定。安装目录 files/linux-runtimes/<distro>/rootfs；旧 Termux PRoot-Distro、Termux Native、Android Native、SSH、rooted chroot 的独立职责保持。无默认权限扩大、root 要求或自建 rootfs。

compileSdk 37.1、minSdk 37、targetSdk 28、NDK 28.2.13676358、ARM64 nativeLibraryDir 提取保持原配置；NDK 原生 API 与 targetSdk 行为策略分离。Crest 是 DEFAULT；KERNEL_EXEC 严格 PRoot；AUTO 仅在用户命令启动前固定探测并尝试 Crest→PRoot。Ubuntu + PRoot 是验收优先路线，不代表切换默认执行器。

自研 Runtime 与 Bridge 使用仓库根目录 Rust 工具链，Android 交叉编译复用 `scripts/build-rust-android.sh`。发行版 rootfs、共享工具及 CLI 安装不属于 APK 编译；PRoot/Crest 保留各自来源锁和 ABI 校验，打包前复用匹配产物，不以语言统一为由改变执行器或数据格式。

## 2. PRoot 产物及选择契约

| 来源 | 选择 | 允许用途 | 状态 |
| --- | --- | --- | --- |
| stable | 显式 -PprootProfile=stable，app/build/proot | 历史 debug 对照，不用于 ARM64 release | 固定 Termux deb |
| upstream | -PprootProfile=upstream | debug 对照 | 当前锁定源码，未构建/未验收 |
| enhanced | ARM64 默认；-PprootProfile=enhanced | 正式 release 与 debug | 0002/0003/0004/0006/0007/0008/0009/0010 + 0011 安全拒绝门禁；未构建/未验收 |

当前 stable 的脚本固定 PRoot 5.1.107.102、talloc 2.5.0、libandroid-shmem 0.7 的 deb 摘要。候选 PRoot 固定 [c0b2d09](https://github.com/termux/proot/tree/c0b2d098469a64a88c0a7e240b1a1dc252988cdb)，Git tree 8dfb71fc5ee3129c3d80adaa9693ec8dc6ef0ba7；source-lock.json 同时锁定依赖来源、API 35、NDK 及补丁。Crest 固定 [1ccad61](https://github.com/Crest-IDE/Crest-Chroot/tree/1ccad611c9c5156e3cdefcb3e2a569a01672fe47)。

四文件契约始终为 libagclio_proot.so、libagclio_proot_loader.so、libagclio_proot_talloc.so、libagclio_proot_shmem.so；各自角色、SONAME、DT_NEEDED 和 16KB 对齐由已有 verify_elf.py 检查。stable 使用 packages.tsv/SHA256SUMS；source 使用 provenance.json/SHA256SUMS、许可证、完整对应源码材料（bundle/sources）。不得混入另一来源的文件。

**本次正式构建采用 enhanced，不再限制为隔离预览。** 正式 ARM64 release 的 Gradle 合并前校验要求当前锁定 source bundle，必须显式提供仓库外绝对 prootCandidateDir 与该次构建记录的 prootProvenanceSha256。发布工作流使用现有 build-proot-source.py 生成新目录并传入摘要；本地 build_all_apks.sh 按实际源码输入摘要复用仓库外缓存，并以构建时独立记录的 provenance 摘要重新校验，缓存缺失才调用同一个 builder。指定已构建外部目录也须重新校验。不得混入或回退 deb。正式变体不再禁用，不需要 isolatedRuntimePreview=true；应用 ID、签名、默认执行器和 SDK 配置保持既有约定。外部输入在打包期间必须不可变，正式脚本在 APK 生成后验证实际四文件及所有 PRoot provenance/license assets，保留对应源码归档。

手动验证命令（只在产物已存在并获准执行时使用）：

```sh
python3 scripts/verify-proot-bundle.py /absolute/candidate --profile enhanced --provenance-sha256 <独立记录的SHA256> --apk /absolute/release.apk
python3 native/runtime-core/verify_apk_native.py /absolute/release.apk --ndk /absolute/ndk --api 35
```

将第二条的比较 API 按实际编译链分别使用 API 28（Rust）、35（source PRoot）或本地 NDK 确实存在的目标 API，记录不可用，不能冒充 API 37 stub。第一条验证四 ELF、源码 archive/tree、锁、补丁顺序、构建器/verifier、材料与许可证摘要以及 APK 实际 native bytes、provenance 和 license assets。第二条扫描整包 JNI/Guest ELF，默认禁止本地 Go Bridge 资产并要求 Cloud helper；历史 APK 检查可显式指定 --legacy-go / --without-cloud，正式脚本不得使用这些开关。比较强弱符号、版本和 NDK 公共 stub；运行时动态加载、私有库与 linker namespace 仍要实机验证。

源码准备、实际构建、静态一致性、真机验收是不同状态。用户明确授权 enhanced 进入本次正式构建，不代表已完成设备验收或成为已验证稳定产物。静态检查仍返回 consistent-not-accepted；将真实设备矩阵与精确四文件、provenance、APK 摘要独立绑定。正式工作流附对应源材料和许可证归档，实际分发前仍需审核 LGPL 动态替换及 GPL 对应源码履约；本阶段不发布。

### 补丁组合与 Guest Loader

| 补丁 | 作用 / 激活 | 组合边界 |
| --- | --- | --- |
| 0001 | scoped link2symlink + AGCLIO_L2S_ROOT + 独立 canonical backing | hardlink-review / enhanced-hardlink 实验；仍须完整元数据、事务、并发和恢复门禁，不进正式 enhanced |
| 0002 | 初始 Guest 退出状态 | always；和 0010 都触及 event.c，但修改范围不同；需组合验收 |
| 0003 | faccessat2 / renameat2 flags | always；enter.c/seccomp.c |
| 0004 | linkable O_TMPFILE 回退 | AGCLIO_NO_LINKABLE_TMPFILE 显式启用 |
| 0005 | socket 地址长度 | 上游已覆盖主要 pathname 行为，历史 socket-review；排除 enhanced |
| 0006 | Guest chmod 实际 errno | AGCLIO_STRICT_CHMOD，非 USERLAND |
| 0007 | ashmem/memfd 回退 | --ashmem-memfd optional |
| 0008 | openat2 严格语义 | AGCLIO_STRICT_OPENAT2，默认保留上游 IN_ROOT/fd tracking |
| 0009 | absolute execveat | always |
| 0010 | native child event 传播 | always；tracee.c/h 和 event.c |
| 0011 | Guest Loader 几何安全拒绝及准确页尾/BSS | always；src/execve/enter.c，初始程序及 PT_INTERP |

逐个复核当前锁的 patch hunk 文件/范围；0003/0004/0008/0009 共用 enter.c 但修改不同区域，0003/0008 共用 seccomp.c 但不同区域，0002/0010 的 event.c hunk 不重叠。文本范围不是组合语义证明；现有 builder 按锁顺序 git apply --check/apply，未执行。历史 52d65a4 补丁及锁保持不变。上游已含 namespace/FD mounts、第二次 pivot_root、long socket/rename、lost-child-event、signal status 等实现，不机械重移植。新增 0011 修改 src/execve/enter.c，与 0003/0004/0008/0009 的 src/syscall/enter.c 不同文件；不改 0010 或 0002 的退出处理。0011 已锁定摘要，实际 patch apply/编译和组合验收仍 not-run。

16KB 宿主不保证 4KB Guest。上游 PRoot 仍采用顺序 MAP_FIXED，未找到可直接复用的完整映射兼容修复；参照 Crest/fake-chroot-ng 的拒绝条件，0011 在 execve 重写前对程序及 PT_INTERP 检查真实页大小、PT_LOAD 文件/内存范围、非空文件段 offset/vaddr 同余、页尾向上取整、零文件 BSS 与重叠页。仅允许同文件 backing 和相同权限且无清零的重叠；其它不安全几何、无非空映射、无法建立 ELF base 或不可写部分 BSS 明确报 ENOEXEC（含原因、页大小和 Guest 路径）。这是保守防护，不是通用 4KB→16KB loader；合法但需不同映射权限/共享边界的 ELF 也可能被拒绝，需实际 Ubuntu 和 CLI 验收。后续 Guest 动态链接器加载 DSO 不经过这一 execve 检查。Crest/fake-chroot-ng anonymous loader 复制实际文件字节并按宿主页合并段权限（共享 text/data 页可能需要 RWX），file-backed 明确拒绝不共页偏移，顺序映射仍需验证重叠；Crest AT_PAGESZ 使用实际宿主页。动态解释器后续 DSO、TLS、mmap/mprotect、SELinux 执行策略和 libc 假设必须独立验收。保留 targetSdk 28，不默认启用 scoped hardlinks、不引入第三执行器。

## 3. 公共执行与生命周期

| 调用路径 | 所有权及约束 |
| --- | --- |
| 主进程 Agent stdio / Linux 命令 | RuntimeEnvironment.Owned.startOwned → use lease → plan → arm stdio ticket → Rust supervisor → 匹配 outer cleanup |
| 普通 Linux 终端 / Native CLI TUI | LocalTerminalManager 在 IO 规划并移交 PreparedLinuxPty 连续 use lease；渲染器 arming/owned PTY；未认领计划只释放 lease |
| 后台 command / persistent PTY | RuntimeHostClient → generation/request ID → RuntimeHostService → Owned.startOwned 或 pty-v1；独立服务持有 lease、缓冲、停止及回收。Linux PTY 使用请求 cwd 经过 projectPathForRuntime 转换，不再固定 HOME |
| 执行器及 Node 预检 | LinuxCompatibility → 固定探测（无用户 argv） → 同一 Rust supervisor；Guest 探测持有 lease/ticket，cleanup 未确认即终止备选；宿主与 Guest 证据分别记录 |
| 组件投影/旧 CLI 复用 | SharedTools、ManagedCliProjection、SharedCliReuse 在现有 use lease + preparation gate 下复用；跨发行版旧资源读持有 source use lease；无自动下载，不复制账户和任意 npm 树 |
| Rust Bridge / OpenCode / Hub / Claude handoff | 复用已有独立执行计划、外层执行记录及租约；Hub/Claude guest handoff 有专用 ticket/归属校验，公共持久化直接读写使用同一 maintenance/use 契约；不重复改 Provider RPC |
| 环境维护 / 备份 / 恢复 | exclusive owner/use + DNS writer gate，拒绝活动或未确认票据；维护 journal/staged publish；冷备份与恢复沿用同一准入 |
| DNS 与系统资源 | DNS writer gate + 用户配置所有权；系统进程/端口/路径/资源读取使用明确环境与已有业务实现；软件包 mutation 使用现有 service 和原生包锁 |

租约目录 noBackupFilesDir/linux-environment-leases-v1，Android POSIX fcntl owner/use 共享，维护两者排他；票据完整写入、持锁、原子发布后才 arm。原生 Runtime 从交接到 descendant reaping 持共享 OFD use.lock；记录的独立 flock 不是环境维护锁。transport 退出、PID 消失、Binder 死亡或进程退出码本身不构成回收证明。必须匹配 native record、外层 cleanup、inactive lease 和状态/退出码；不确定保留 ticket，不自动重跑。主进程 Agent 与服务 PTY 可共享同一 distro，维护互斥。准备锁只覆盖短期启动规划/探测/组件写入，先有环境 use lease，后进 preparation gate；不跨异步 callback 保持；不能用短锁替代执行票据。任意外部/非协作进程不在该契约内。

RuntimeHostService 在 :runtime 运行，generation 和请求去重、START_NOT_STICKY、先 foreground promotion、active count/WakeLock、显式 stop 及 journal 保持原实现；Binder 死亡为不确定，不自动重放；普通 UI 退出/终端页面关闭仅 detach，显式关闭停止指定任务。软件包事务不因普通取消/stop-all 被强杀。PTY 当前有 bounded history/offset 机制，完整屏幕恢复不能由输出缓冲推断；沿用并行任务的新缓冲实现。Termux/SSH/专用 stdio 仍保留各自所有权。

执行器缓存现在额外绑定 APK/sourceDir/splitSourceDirs 文件身份、包名和 targetSdk，同时保留 kernel/ABI/page size、执行器四文件、Rust supervisor、真实 rootfs loader/libc 和 Node 组件身份。跨进程缓存仅短时排序 hint，不跳过当前进程探测。运行对象绑定已有维护事务环境 dev:ino，reset/restore 后旧绑定明确拒绝、由调用者建立新 runtime；不是自动换执行器。系统概览显示 PRoot stable/source profile、manifest/provenance SHA256 和当前四文件摘要对照，不用摘要匹配冒充验收通过。硬链接元数据非 CLEAR 拒绝，scope acceptance 仍未开启。

## 4. 功能及兼容边界

安装/修复/重置/删除/恢复使用同一事务与租约；OCI 下载按准确 range/摘要重验，原子发布。备份为私有 agclio-linux v1，显式 SAF 导入/导出、完整 digest readback、同发行版确认及冷恢复；不扩大格式，不自动迁移外部 rootfs 或 l2s，不包含 public components/虚拟挂载，凭据属于 Guest HOME 敏感数据。DNS 自动/手动策略仅更新 app-owned resolver；严格 Private DNS 不泄漏原始 resolver，系统级转发待专项。

LinuxSystemManagement/Storage/NetworkDiagnostics 提供系统概览、进程、端口、存储/目录、查询和 APT/dpkg 管理。非 APT 路径只暴露已有支持，不假设完整包管理。错误反馈保留实际阶段、errno、原始异常与 linker 输出；权限不足不等于 SELinux，ENOENT 不等于缺 loader，静态几何不等于真实可运行。

共享组件 app-owned 选定版本：Crest 只读挂载；PRoot glibc 使用私有版本投影，不能把 SDK/只读挂载降级为可写共享；musl 不注入 glibc。CLI 原生启动/登录由各自 Agent 实现，按实际环境和 ABI/libc，不复制登录凭据。OpenCode serve/ACP/TUI 明确要求 PRoot；既有 Bridge read-only mount 要求 Crest；AGY/Claude/Codex/Paseo 保留各自已有执行方式，不因为本阶段改变协议或登录路径。具体覆盖见 [Rust Bridge 迁移](rust-bridge-migration.md)、[Codex](codex-native-coverage.md)、[Claude](claude-rust-feature-coverage.md)、[AGY](agy-cli-feature-coverage.md)、[OpenCode](opencode-rust-config-migration.md)。正式 APK 使用 Rust Runtime 和 Rust Local Bridge，本地 Go Bridge 已从生产构建和打包移除。正式产物检查会扫描 APK 资产以验证退役路径。用户安装的 Go 工具和远程协议兼容由各自的使用场景管理。

## 5. 统一验收矩阵（全部 not-run）

每个实际设备/产物/执行器/模式/发行版独立记录 pass、fail、unavailable、not-run；不可用不当作通过。记录 APK hash/签名及四文件哈希、provenance、API/target/NDK/ABI、kernel/page size、rootfs image/receipt、CLI 版本、真实 stdout/stderr、errno/exit status、host 副作用和 native cleanup 凭据。旧阶段的历史实测不代表当前整合版本通过。

| 范围 | 必须验收 | 复用现有检查/fixture | 状态 |
| --- | --- | --- | --- |
| 构建与 APK | ARM64 APK、Runtime、Bridge、Crest、stable/upstream/enhanced PRoot、JNI、APK payload、license | build scripts、verify_elf.py、verify-proot-bundle.py、verify_apk_native.py | not-run |
| 设备平台 | Android 17 ARM64 4KB/16KB、原生执行/依赖、Guest 4KB/16KB executable+DSO | RuntimeElfGeometryTest、guest-page-probe.c/guest-page-fixture.c | not-run |
| Linux | Ubuntu + PRoot 优先，Crest 两模式、Termux、Native、其他 distro；安装/启动/shell/权限/真实 hardlink 与 metadata 保护/进程 IPC/apt/dpkg/新包运行 | guest-filesystem-probe.c、guest-process-probe.c、guest-ipc-probe.c、guest-proc-probe.c、guest-hardlink-*；PRoot acceptance.md | not-run |
| 网络/维护 | DNS/Wi-Fi/mobile/VPN/Private DNS、下载恢复、修复/重置/删除、备份/恢复/SAF、路径权限、端口/资源查询 | guest-network-probe.sh、LinuxGuestDnsFilesTest、LinuxNetworkSnapshotTest、LinuxImageRangeTest、LinuxMaintenanceTransactionTest、LinuxEnvironmentBackupTest、LinuxBackupTarTest、LinuxSystemManagementTest | not-run |
| 生命周期 | stdio+普通/hosted PTY 共存、预检失败、启动 cwd、前后台、Binder/service/UI death、重连/停止、票据、进程树回收、维护互斥、rootfs 替换旧绑定拒绝 | RuntimeHostContractTest、RuntimeHostServiceTest、RuntimeHostPtyReconnectTest、RuntimeHostPtyHistoryTest、LinuxPreparationGateTest、LinuxEnvironmentAdmissionTest、LinuxExecutorSelectionTest、LinuxProbeHintTest | not-run |
| Agent | Codex/Claude/AGY/OpenCode/Paseo 实际官方 CLI 登录、会话、工具、MCP、终端、组件版本及切换 | RuntimeToolCompatibilityTest + 既有 Agent 原生协议/启动验收；不以 presence 或模拟 JSON probe 代替实际调用 | not-run |

执行顺序：先整合构建及产物验收，再 Android 17 ARM64 从已装正式版原地覆盖升级，保留现有 Ubuntu + enhanced PRoot、其他 rootfs、HOME/包数据库/项目/凭据及组件版本；检查旧 Go 受管进程清理、旧 ticket 及维护 journal、Rust 服务错误提示；其后 Crest、Termux、Native、Debian/Alpine/Fedora/Rocky，历史 stable/upstream 对照在独立环境中进行；两种 page size 与两种 Crest 模式必须分别记录，PRoot 普通/兼容模式分别记录。未获得统一构建授权前不执行这些命令、fixture、测试或 CI。

## 6. 遗留分类与第十阶段记录

| 类别 | 事项 |
| --- | --- |
| 正式启用前的证据门槛 | 当前整合 APK 编译、Go 全局退役、Codex Cloud 缺 Cargo.lock（需真实解析并审查，不能伪造）、原生加载/符号/namespace、升级及 Ubuntu PRoot 基本使用、实际包安装及完整监管回收；0011 真实编译/设备验收，16KB 不安全映射拒绝不等于全兼容 |
| 可选增强 | scoped link2symlink（非 CLEAR rootfs 继续拒绝；完整事务、并发恢复和跨绑定验收前不启用）、Private DNS 通用系统转发、完整终端屏幕恢复、外部 Rootfs 通用导入、非 APT 完整管理 |
| 专项或设备依赖 | Crest 原生 IPC/进程/动态加载等尚未覆盖的能力；高 targetSdk 独立受控实验、厂商后台/Doze/Phantom、SAF provider；不改变正式配置 |

第十阶段原始交付：bbee890、915a82c、18c1b98、e111b5f、cf4de38；隔离预览限定已由本次正式构建决定替代。正式收口：ee982e3 Go 资产禁止及 Cloud 检查；ef096ea 正式 enhanced 打包；dd58b09 Loader 安全拒绝补丁；e5c8d96 完整 ARM64 release 输入与对应源归档。保留历史和其他 Agent 并行实现。当前仍需 Go 组移除实际旧生产路径、Cloud 组提交可复核 Cargo.lock；未构建、编译、运行测试、打包、发布或触发 CI。正式构建配置以此后实际整合提交为准；不能以清除数据或重装 rootfs 解决升级问题。
