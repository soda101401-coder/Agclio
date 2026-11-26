# AntiGem CN Android 构建性能诊断

基线为第五阶段模块化提交 `e1a55e0d`。实验在独立工作树 `antigem-build-performance` 内进行，使用本机 Android ARM64、Ubuntu PRoot、JDK 21.0.13.1、Gradle 9.6.1、AGP 9.5.1、Kotlin 2.3.20 和 Go 1.27.4。项目、Gradle User Home 和临时目录均位于 F2FS。依赖与 Gradle 本地缓存沿用现有容器，以代表本机日常开发。

## 已复现的性能差异

| 场景 | 墙钟时间 | Gradle 任务及缓存状态 |
| --- | ---: | --- |
| 新工作树首次 `:core-domain:test`，本机依赖和任务缓存已热 | 40.799 秒 | 3 项执行，13 项 FROM-CACHE，保存配置缓存 |
| 重新启动 adev 后无修改重复模块测试 | 17.143 秒 | 16 项 UP-TO-DATE，复用配置缓存，新 Gradle Daemon |
| 在同一 adev 内连续无修改重复模块测试 | 3.302 秒、3.512 秒 | 每次 16 项 UP-TO-DATE，复用配置缓存和 Daemon |

首次模块任务的 Gradle Profile 记录了 12.988 秒启动、1.608 秒 Settings、0.806 秒项目加载、14.732 秒项目配置和 4.479 秒任务阶段。新容器的无修改重复任务阶段只有 1.881 秒，热会话为 0.631 秒和 0.430 秒。两组重复测试都命中配置缓存。延长同一个 adev 会话可将此场景降约 80%，相当于每次避免约 14 秒等待。

一次历史 Gradle 日志记录 `:app:testDebugUnitTest :app:assembleRelease` 合计 10 分 36 秒。该日志没有可核对的提交、签名产物关联或 R8 分项计时。用户提供的约 7 分钟和近期 10～13 分钟属于历史观察，当前样本无法计算正式 Release 回归幅度或归因。本机现有 164-test APK 经 apksigner 验证匹配仓库证书，包名为 `ai.antigcn`，架构仅为 `arm64-v8a`。这项检查针对现有产物。

## Debug 整包及模块影响范围

新工作树首次 `:app:assembleDebug -Pchroot=false`（共享构建缓存已热）在 9 分 04.504 秒时失败。Gradle 报告 149 项执行、133 项 FROM-CACHE、10 项 UP-TO-DATE，保存配置缓存。失败点是 `:app:compileDebugKotlin`。第五阶段拆出 DTO 和模型后，四个 App 文件的跨模块可空属性无法沿用原来的智能转换。专项分支将这些属性读入局部值，保留模块边界。

| 基线阶段或任务 | 耗时 |
| --- | ---: |
| Gradle 启动 / 设置 / 项目配置 | 11.986 / 2.035 / 12.754 秒 |
| Gradle 依赖解析 | 0.885 秒 |
| `:app:compileDebugKotlin` | 466.37 秒，其中源码分析 415.86 秒 |
| `:app:mergeExtDexDebug` | 255.00 秒 |
| `:termux-am:mergeExtDexDebug` / `compileDebugJavaWithJavac` / `packageDebug` | 60.42 / 5.971 / 1.025 秒 |
| `:app:mergeDebugResources` / `processDebugResources` | 19.401 / 8.418 秒 |
| `:app:buildAgyIdeBridge` / `compressAgyIdeBridge` | 8.586 / 15.098 秒 |
| `:app:generateChangelog` | 8.860 秒 |
| `:app:mergeDebugAssets` / `compressDebugAssets` / `mergeDebugJniLibFolders` | 5.032 / 2.910 / 0.037 秒 |

任务并行执行，表内数值不能相加推算墙钟时间。修复后的 App Kotlin 与 Java 编译已通过，并进入 `:app:dexBuilderDebug`。发现另一工作树正在正式出包后，本次 Debug 验证在墙钟 12 分 39.131 秒处主动停止，并取消排队的重复构建。App DEX 和最终打包的完整计时仍缺失。Debug 样本不包含 R8。

独立的 `:core-agent-api:testDebugUnitTest` 对照同时纳入生产模块 `core-domain` 和依赖模块 `core-agent-api`。

| 变更 | 墙钟时间 | 影响 |
| --- | ---: | --- |
| 暖依赖缓存，首次跑该任务组合 | 134.984 秒 | 2 项执行、5 项 FROM-CACHE、19 项 UP-TO-DATE，其中首次项目配置 106.33 秒 |
| `core-domain` 仅改函数调用写法 | 22.366 秒 | 6 项执行、20 项 UP-TO-DATE。生产模块 Kotlin 14.442 秒，依赖模块 Kotlin 1.909 秒 |
| `core-domain` 暂增一个消费者未使用的公共函数 | 10.410 秒 | 7 项执行、19 项 UP-TO-DATE。生产模块 Kotlin 4.764 秒，依赖模块 Kotlin 0.500 秒 |

后两项复用配置缓存，Kotlin 报告确认两个模块的进程内增量编译和类路径快照。第二个变更只覆盖未使用的 ABI 扩展，实际调用方受影响的公共签名变更需要另测。独立模块目标的任务图不包含 App 资源、DEX、签名或打包。模块化前后定量收益仍需在同一设备状态对照。

## 让 APK 资产只在合并资产时生成

原先把 Go Bridge、xz 压缩、Shell 脚本及文档扩展资产挂在 App 的 `preBuild`。即便只执行 Kotlin 编译，也会调度这些任务。确认同样的依赖仍存在于阶段五后续架构分支 `c5a54a17`。本专项将生成物改到 `build/`，使用 AGP 变体 API 把依赖挂到实际消费生成资产的任务。Debug 和 Release 的 Kotlin 编译任务图都排除了 8 个原包装任务，Release Assets 任务图仍包含新生成器。[AGP 生成资产 API](https://developer.android.com/build/extend-agp)

Debug 资源合并与强制重跑 APK 打包均通过。新 APK 通过签名验证，Bridge、Shell 脚本、扩展和两类文档共 52 个文件的路径及 SHA-256 均与基线一致。本次资产合并中 Go Bridge 编译和压缩分别耗时 10.039 秒和 10.609 秒。纯 Kotlin 构建现在直接省去这两项以及其他资产任务，在热缓存下也省掉它们的输入检查。两项耗时是本次资产合并的任务计时，未作为整包节省时间。

## Changelog 任务优化

旧配置强制重跑 Changelog，内部对历史版本逐个读取 Git 对象。现在将 Git 中 `version.json` 的提交 ID 和日期作为任务输入，同时跟踪当前文件内容。无修改热会话下的独立任务从 6.079 秒降至 2.762 秒，任务由执行变为 UP-TO-DATE。Profile 记录该任务从 3.213 秒降至 0.150 秒。这是独立任务的对照，整包边际收益随并行调度变化。生成代码与基线 SHA-256 一致，修改工作树版本及替换 Git 历史都触发重生成。诊断仓库是浅克隆，历史覆盖以本机现有提交为限。

## 本机实际配置

| 项目 | 本机生效值及依据 |
| --- | --- |
| Gradle 堆 | 容器用户级 `gradle.properties` 覆盖项目的 6 GiB，为 5 GiB，Metaspace 上限 1 GiB。安装脚本的 SDK 配置步骤会写入 2 GiB 默认值 |
| Kotlin | 用户级 `kotlin.compiler.execution.strategy=in-process`，此路径使用 Gradle JVM，项目的 Kotlin Daemon 6 GiB 参数不参与实测，Build Tools API 的进程内增量已在报告中验证 |
| Workers 与并行 | 用户级 Workers 上限为 4，容器可见 8 核，仓库未显式开启项目并行。配置缓存可并发调度任务 |
| Daemon 与缓存 | Daemon 默认启用，Build Cache 和 Configuration Cache 已在实际任务中观察到命中。容器用户级 VFS 监视为关闭 |
| 依赖 | 使用固定版本目录和现有项目级版本对齐。测量用 `--offline`，已覆盖测试场景的依赖从本地解析 |
| 模块边界 | App 使用 `implementation(project(...))`。少数模块向消费者公开 `core-domain` 或 `core-prefs` 的 `api` 依赖，须结合 API 类型与增量报告核验 |
| ARM64 工具链 | AGP 使用容器用户属性指定的 Termux 原生 AAPT2。当前 `adev` 使用 PRoot，已安装的 Ubuntu 工具链明确提供另一套有 root 环境时可用的 Chroot 路线 |

一次 Debug 整包运行期间，Gradle Daemon 抽样 RSS 约 4.1 GiB、VmSwap 约 53 MiB，JVM 累计 GC 7.8 秒且 Full GC 为 0。进程 I/O 累计约 713 MiB 读取及 262 MiB 写入。系统可用内存曾从约 5.1 GiB 降至 2.1 GiB。两个 CPU 策略的当时可用上限约为 1.0 GHz，硬件上限分别为 3.63 和 4.61 GHz。Android 拒绝读取部分系统统计，频率差能够说明当时存在限频，同期可读 CPU 温度约 72～77 °C。区分温控、厂商调度和 Android 进程策略仍需对照。后段观察到另一组模块测试并行启动，整包样本存在资源竞争。

## PRoot 文件遍历开销

对同一工作树的 `app/src/main/java`，使用同一 `/system/bin/toybox find`，在 Android 原生环境和容器内交替各跑三轮，每轮递归遍历五次。计时在各自 shell 内，输出丢弃。

| 环境 | 三轮墙钟时间 | 中位数 |
| --- | --- | ---: |
| Android 原生 | 0.349 / 0.162 / 0.245 秒 | 0.245 秒 |
| adev / PRoot | 7.602 / 5.336 / 6.085 秒 | 6.085 秒 |

两种环境执行相同的文件遍历，该样本的 PRoot 中位数约为原生的 25 倍。测量在整包运行期间进行，存在共享 CPU 和 I/O。结果用于确认文件遍历开销，无法外推到整包耗时。迁移整套 Gradle 工作流需先验证原生 JDK、SDK、AAPT2、Go、NDK 工具与缓存是否可用。Chroot 路线还依赖设备的 root 环境。

## 本地 F2FS 文件监视优化

同一个 adev 会话内，在源码无修改且 Gradle Daemon、配置缓存和产物均已预热的条件下，比较相同的 `:app:assembleDebug -Pchroot=false`。两组均沿用当前工具链，全部 299 项任务均为 UP-TO-DATE。

| 场景 | 墙钟耗时 | Kotlin 输入检查 | App DEX 输入检查 |
| --- | ---: | ---: | ---: |
| 文件监视关闭 | 18.852 秒 | 5.660 秒 | 3.576 秒 |
| 文件监视开启并预热 | 7.295 / 6.940 秒 | 2.863 / 2.826 秒 | 0.006 / 0.007 秒 |

启用监视后的首次构建耗时 18.972 秒，用来建立快照。Gradle 记录一次遍历 28,613 个文件，两次重复构建各只遍历 1,954 个，墙钟减少约 61%–63%。修改集中在本地脚本，F2FS 上自动传入 `--watch-fs`，其他文件系统沿用原配置。两种环境均可显式通过 `--watch-fs` 或 `--no-watch-fs` 覆盖。收益来自续用同一 Gradle Daemon 的文件快照，对必须执行的新编译或 R8 尚无提速数据。原始对照日志为 `build/reports/performance-audit/vfs-ab.log`。 缓存预热后修改一处 `core-domain` Kotlin 函数体，Gradle 收到文件事件并实际执行 Kotlin 编译，10.278 秒通过。恢复源码之后，Gradle 收到新事件，并在 3.299 秒内恢复原任务缓存。日志保存于 `vfs-source-change.log`。

## 构建入口

日常开发和独立测试在同一 `adev` 会话内串行完成，模块测试优先用 `:模块:testDebugUnitTest`。依赖已预热时使用 `--offline`。App 联调使用 `:app:assembleDebug -Pchroot=false`。保持现有用户级堆和 Workers 设置作为下一轮对照基线。

正式构建依照[构建说明](build-zh-cn.md)在容器内加载正式签名配置后运行 `bash scripts/build_all_apks.sh --release`。入口复用 CI 的证书指纹校验方式，Gradle 启动前检查 keystore，输出前校验 APK 签名。缺口令、keystore 证书不符、产物证书不符和正确证书四条脚本路径已用替身命令验证。正式 R8 Full Mode、资源压缩、ARM64 与应用身份沿用现有构建配置。

## 正式 Release 验证缺口

本次会话没有正式 keystore 与口令，完整签名 Release 的构建、R8 和签名耗时，以及 Release 优化前后对照仍待实测。使用同一提交、正式密钥、依赖缓存、并行度及相近设备温度，分别测量新工作树首次构建、无修改重复和清理输出后的完整构建。完整重算用 `clean :app:assembleRelease --no-build-cache` 保留已下载依赖。使用 `--profile --console=plain -Pkotlin.build.report.output=file` 保存阶段、任务和 Kotlin 增量报告，同时记录 Daemon 的 RSS、GC、I/O 和 CPU 频率。比较工作区或主分支前后版本时还需固定 Go 和 AAPT2，记录热启动和签名后验证各自的墙钟时间。

如 R8 属于关键路径，再用 Android 官方的执行配置对比同 JVM 和独立 JVM。Workers、堆、文件监视及 PRoot/原生或 Chroot 对照须逐项调整，兼顾同一签名、包名、架构及 R8 产物验证。保留构建缓存与配置缓存的本地实验配置。

参考文档包括 [Gradle Daemon](https://docs.gradle.org/current/userguide/gradle_daemon.html)、[Gradle 性能指南](https://docs.gradle.org/current/userguide/performance.html)、[Gradle Configuration Cache](https://docs.gradle.org/current/userguide/configuration_cache.html)、[Kotlin 编译与缓存](https://kotlinlang.org/docs/gradle-compilation-and-caches.html)、[Kotlin Build Tools API](https://kotlinlang.org/docs/build-tools-api.html)、[Android R8 执行配置](https://developer.android.com/build/r8-execution-profiles)和 [PRoot-Distro](https://github.com/termux/proot-distro)。
