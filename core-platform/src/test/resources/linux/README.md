# Agclio 真机统一验收（沿用 2026-12 应用内测试）

唯一 guest 入口：`core-platform/src/test/resources/linux/guest-executor-suite.sh`。
原来 `guest-bench.sh` 的命令、指标、单位、计时不变；原 12 月数据仍在
`docs/benchmarks/linux-executors/2026-12/`，不要把它当作新 APK 的结果。
新增的 C 边界 fixture 来自独立 Agclio-Executor 主线
`94f05d06943de69d4407b019fd18319a18d93c43`（ARM64 53202336955、53205032794）；
只把固定 /tmp、/workspace、/bin 写入路径改为本套件自己创建的临时目录。
这是一套测试资源，不是另一款 APK，也不进入产品启动路径。

## 外测用户如何跑

1. 安装本次正式/预览 Agclio APK；在应用里**创建专门测试的空白 Linux 环境**和临时测试工作区。
   选择要测的执行器和相同的 Linux 镜像。不要在已有用户项目、DSH 数据目录、
   历史会话或已有另一执行器硬链接元数据的环境中强行切换。
2. 维护者随 APK 单独提供上述 linux 测试资源目录的 ZIP（完整目录，解压即可）。
   维护者可直接从已合入版本导出，不需编译、不含 APK 或私库凭证：

   `git archive --format=zip -o agclio-guest-suite.zip HEAD core-platform/src/test/resources/linux`

   普通测试者无需 clone 私库；用手机文件管理/应用内文件功能解压到测试工作区，
   进入解压后 `core-platform/src/test/resources/linux` 目录，从真正的 Agclio Linux 终端
   `cd` 到解压目录。无需 ADB、Rust、Android Studio 或个人模型账号。
   先从应用设置里的 Linux 诊断页运行现有工具探测；记录当前镜像及已选择的后端。
3. 在那个真正的终端运行：

```sh
sh guest-executor-suite.sh --executor agclio_rt --profile smoke --json-out ./smoke.json
sh guest-executor-suite.sh --executor agclio_rt --profile core --json-out ./core.json
sh guest-executor-suite.sh --executor agclio_rt --profile extended --json-out ./extended.json
```

只需按需要运行一个 profile。默认 core。替换文件名和 executor 标签运行 Crest、Burrow、
Root，旧退役 PRoot 只在确有原件的对照环境使用；没有的就 NOT_AVAILABLE。
`agclio_rt_baseline` 仅用于真实旧版本，不能用标签伪造。已有 `--skip-bench` 保留。
`--bind-dir` 必须指向在 **实际 APP 挂载的专用空白测试工作区中另行创建的绝对路径空目录**，
不要指向应用的实际项目根。程序只进入自己创建的子目录。没传时，挂载测试按 skipped，
不以 /tmp 替代。可选 `--agent-data-dir` 仅沿用原 DSH_HOME 下新建、空白并有明确授权的
.agclio-probe-* 测试目录（若不确定不要传）。`--ro-dir` 只传已有测试只读挂载。
任何测试默认无网络；原 `--direct-dns-approved` 仅在你明确愿意跑网络测试时才传。
CLI --version / --help 用隔离 HOME、XDG、清空凭证环境；不调用模型、不会请求用户登录，
但第三方程序自身行为不是本套件的网络隔离保证。如果担心第三方启动联网，断网复跑。
不要导入真实账户凭证。测试不会自动安装缺的工具。

导出指定 JSON（例如 core.json）即可。它只包含固定 case ID、状态、允许的数值/版本/SHA
和受控 fixture 结果；不导出命令完整输出、账号配置、环境变量或用户文件路径。
原测试内部临时日志会被清理。如果需要排错，另让维护者核对**仅该测试运行**的脱敏日志，
不要分享完整私有 HOME、logcat、授权文件或账号凭证。退出码非零意味着存在失败项，
不代表所有用例没有运行。保留 JSON 中原始状态：

- pass = 真执行且断言通过；fail = 断言或真实命令失败。
- unsupported = 有明确底层拒绝/此 fixture 的不可用证据；不可偷换为 pass。
- missing = 缺工具/资料（NOT_AVAILABLE）；skipped = 未运行/不适用。
- 没有宿主实际执行身份收据时，executor_verified / mounts_verified 必须保持 false（NOT_VERIFIED）。

## 分层覆盖

| profile | 真实检查 |
|---|---|
| smoke | 已安装 CLI 版本/help；真实 Git 本地提交/克隆、Node 文件/子进程双向 stdio；不跑历史重测 |
| core | 原文件系统、IPC、auxv、proc、fork/线程/信号、项目/Agent-data 硬链接、只读挂载、openat2、旧 benchmark；另加 pnpm 纯本地 file 依赖离线安装、无脚本自制 deb 打包/解包及仅独占 scratch root/admin/log 路径实际 dpkg 安装；apt 只做 simulate + no-download，明确不是实际系统安装 |
| extended | core + 原始 M4/M5、13项 common_compat（FD/flags/openat2/硬链接/删除顺序/Unicode/Unix socket/SysV）、execveat 真实 fd/errno，scoped/full exec 输入 EFAULT 对照，64轮同 PID dense/sparse RW PSS/RSS、Node 旧 RX、RT 失败/共享mm/信号边界、timer/robust/rseq/altstack、真实 O_TMPFILE fd inode/碰撞/跨域 |

缺 cc / timeout / 包管理器就记录 missing；不会为了测试安装其它工具。
rootfs 原生 SysV、hardlink、tmpfile 可能被 Android 内核/文件系统/SELinux 拒绝。
M4/M5 自身原有 skipped 子项仍是 skipped，聚合 PASS 不等于所有 ABI 都支持。
同 PID dense 是人工压力，sparse 是更接近日常累积的基线；不要将 dense 的 RSS/PSS
等同于平常 CLI 内存。RW measurement pass 只代表收集成功，请看 old_stack_markers 及 PSS/RSS。
原生 Linux 与非 Root Android 结果分开；4 KiB 和 16 KiB 页完全分组，4K通过不代表16K兼容。

## 真 APP 端到端验收（shell不能替代）

每次记录 APK版本/源码提交（现有“复制构建诊断”）、实际 Android 版本/API/ABI、型号、
page size、Linux镜像/候选 / old二进制SHA、热状态/温度/电量开始结束、人为操作顺序和环境编号。
App诊断显示的执行器**偏好不是实际执行收据**；真实 STDIO 绑定见 RuntimeEnvironment.startOwned
选择 actualExecutor 并 lease.arm，运行/结束/清理收据由 RustTerminalRuntime 的
私有 runtime-pty / runtime-stdio/<执行ID>/status.json 管理。普通外测者无须访问这些私有文件，
只需报告诊断后端/时间/测试编号；维护者可在已有授权的测试环境关联真实 lease、执行ID和
结束收据（仅导出脱敏字段）。没有证据就标 NOT_VERIFIED。不要将 shell 的 guest PSS/RSS
冒称 APP 宿主 PSS/RSS。宿主内存用维护者已有 Android 诊断记录，外测拿不到就标 NOT_AVAILABLE。

用现有产品界面手动检查（无需假模型、账户或收费请求）：

- 新建 Linux 环境安装，取消/失败/重试后状态是否真实；重启 APP，已安装环境重用；
  选择/切换执行器后真实运行身份是否匹配，旧工作区硬链接元数据安全。
- 真实终端输入、退出、Ctrl-C/Ctrl-D、启动长任务时再开另一窗口，取消长任务并确认
  只清理该会话自己的进程；后台/重开APP、切换回旧会话，旧输出和退出状态恢复。
- 本地 CLI 从未启用/已安装/不可执行/未登录各状态；冷启动、warm reuse、关闭后恢复，
  录制真实启动到 native receipt 的时延。--help 成功不等于登录/会话可用。
- APP 真正会话状态、发送/取消/插话、权限允许/拒绝、原生 MCP/ACP 功能；
  无账号只用已有离线工具/测试端点；模型首字、真实登录、付费模型回合凡未实测则
  NOT_AVAILABLE，不以 node/stdin 耗时冒充模型首字。
- 异常退出、磁盘不足/无权限（专门测试环境实际发生时）、通知、重连、历史与工作区
  数据持久化，记录真实错误及终端最终状态，绝不在个人数据上制造破坏性失败。

## 同机多引擎数据

相同设备、相同 APK/镜像、同版本工具/输入、隔离但等价的新环境、相同编译器可用性、
同样温度/热状态与等待间隔。A→B→B→A 或下一轮反过来；冷热启动分开记录。
旧 Python 比较入口不变，默认仍是 Crest/Burrow：

```sh
python3 scripts/bench_executors.py compare --output-dir reports --engines agclio_rt burrow crest
python3 scripts/bench_executors.py compare-suite --suite-report rt-a.json --suite-report burrow-a.json --suite-report rt-b.json
```

第二条用于维护者离线汇总外测 JSON，核对新版脚本 SHA、profile、page size 后按引擎分组，
保存实际样本、P50、nearest-rank P95 和实际通过/失败/缺失次数；三轮的 P95 只是样本描述，
不可当可靠长尾数据。仍须另关联宿主真实执行身份和同机条件；不会把标签当作已验证。
原 12 月报告和独立 Probe 原报告保留各自口径与时间，不混算成当前版本成绩。
