# 构建 Agclio

正式 ARM64 构建使用 JDK 21、Android SDK、NDK 28.2.13676358、Rust 1.99.1（根目录 rust-toolchain.toml）、Python ≥3.12、Git、make 和必要 Linux 工具。当前全部 APK 构建及工程编译验证由 GitHub Actions 执行；手机不安装构建工具链，仅用于安装和真机验收。以下本地命令仅供具备完整工具链的 Linux 构建宿主复现云端流程。本地与远程受管 Bridge 均由 Rust Workspace 提供；Go 工程已退出当前源码树与构建任务。Linux 服务器使用独立的 Linux server artifacts 工作流，不复用 Android ELF。
安装 SDK Platform 37.1、Termux:AM 所需的 SDK Platform 36 和 Build Tools 36.0.0，并通过 `ANDROID_HOME` 指定 SDK 路径。
Gradle 版本由仓库中的 Wrapper 固定。

```sh
git clone https://github.com/Soda14615/Agclio.git
cd Agclio
git submodule update --init --depth 1 termux-am
sdkmanager 'platforms;android-36' 'platforms;android-37.1' 'build-tools;36.0.0'
```

请完整克隆主仓库。构建会读取 `version.json` 的提交历史来生成应用内的更新记录。
复现某次发布时，请在初始化子模块前检出该 Release 对应的标签。
历史版本 `v2.0.1` 使用上游构建提交 `bbb2619` 作为基线；后续版本以 `main` 为长期主线，不再建立长期版本分支。

同步上游时，在第一次克隆后设置 `upstream` 远程。选定新版 Release 对应的构建提交后，更新 `main` 分支并检查新增的英文资源是否已有对应的 `values-b+zh+Hans` 条目。

```sh
git remote add upstream https://github.com/Santoshkurmi/antigem.git
git fetch upstream --tags
```

将本项目的发布签名密钥保存在仓库外的私有位置，并设置环境变量 `ANTIGEM_KEYSTORE` 指向其绝对路径。
构建直接使用 `ANTIGEM_KEYSTORE` 指向的密钥文件；未设置时兼容仓库忽略的 `app/release.jks`。密钥别名默认 `antigem`，可用 `RELEASE_KEY_ALIAS` 指定，口令取自 `RELEASE_KEYSTORE_PASSWORD` / `RELEASE_KEY_PASSWORD`。
请保留同一签名密钥以供后续构建，并妥善备份。Android 只允许同包名、同证书的 APK 原地升级；本地与 CI 构建须共享同一密钥，换一次密钥就意味着所有用户卸载重装。严禁将密钥文件、Base64 内容或口令提交到 Git、Issue 或发布附件。完整规则见 [`SIGNING.md`](SIGNING.md)。

云端日常验证使用现有增量检查工作流，集中编译、测试和打包；不为每组迁移单独触发 APK。完整 APK 使用 `Build zh-CN ARM64 APK` 或正式发布工作流，下载 Actions Artifact 后在手机安装验证。

ARM64 正式本地打包前，先准备与当前提交一致的 Rust Runtime、Rust Local Bridge 两个 ELF，并放到同一个 `jniLibs/arm64-v8a/`；Crest 放到 `app/build/crest`，Termux JNI 放到 `app/build/termux-jni`。两个自研 Rust 组件均继承根目录 Rust 1.99.1；Runtime Core 和 Local Bridge 强制共享 `native/Cargo.lock` 和 `native/target`，不再支持旧独立工程回退。两个 build-android.sh 委托 scripts/build-rust-android.sh。云端任务复用已安装的 Codex CLI。PRoot 正式使用当前锁定 c0b2d09 + enhanced（含 0011），本地脚本未指定 bundle 时按源码锁、补丁、构建器、校验器和 minSdk 摘要复用仓库外缓存（默认 `$XDG_CACHE_HOME/agclio/native` 或 `$HOME/.cache/agclio/native`），缺失时加锁构建并记录独立 provenance 摘要；缓存命中仍完整校验。可用 `AGCLIO_NATIVE_CACHE_DIR` 自定义缓存，`AGCLIO_NATIVE_JOBS` 控制 PRoot 编译并发，或用 `--proot-dir` / `AGCLIO_PROOT_DIR` 指定已验证产物。缓存校验失败时停止，检查或移走该条缓存后重建；如本机不是锁定的 Linux x86_64 NDK 构建宿主，先在匹配宿主准备并传入 `--proot-dir=/absolute/source-bundle`。不使用旧 deb 回退，不要求隔离预览，不关闭 release variant。可以用云端工作流的原生编译步骤准备这些输入，然后在本地运行：

```bash
bash scripts/build_all_apks.sh --rust-jni-dir=/absolute/path/to/jniLibs
```

在支持锁定 NDK 的 Linux x86_64 宿主上，原生准备入口为：

```bash
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
rustup target add aarch64-linux-android
bash scripts/build-rust-android.sh core /absolute/path/to/jniLibs
bash scripts/build-crest-executor.sh --fetch "$PWD/app/build/crest"
bash scripts/build-termux-jni.sh "$ANDROID_NDK_HOME" "$PWD/app/build/termux-jni"
```

自研 core 一次 Cargo 调用构建两个 Workspace 包；Cargo 自身管理增量产物，不要在普通构建前执行 clean。Cloud 无需单独编译；预制输入在独立 Linux 构建宿主可使用原有参数显式传入。不要把手机的 ARM64 宿主与 NDK 的 Android ARM64 目标混为一谈。

- `AGCLIO_NATIVE_JOBS=2` 可限制 Cargo、Crest 和 PRoot 的编译并发；高性能 Linux 宿主可按内存提高。Gradle 默认 5 GiB 堆、Kotlin in-process、最多 4 个 worker，用户级 Gradle 属性可按实际内存覆盖。CI 当前 APK 构建限制为 2 workers 并关闭并行；根据同一 runner 的实测结果调整。
- 可选 `AGCLIO_USE_SCCACHE=1`，要求宿主已安装 sccache；启用时关闭该 Rust 调用的增量编译模式。默认复用 Cargo 的本地 target，不自动安装 sccache。
- 正式与调试 CI 共用 `android-native-inputs.yml` 准备 Rust、Crest、PRoot、Termux JNI 产物，正式发布额外执行 Rust 单测和进程 smoke；源码、锁、相关构建器或锁定工具链身份变化才使相应缓存失效。正式构建与普通构建分别保存 Rust JNI 产物；精确命中时跳过 Android 交叉编译，正式宿主测试仍执行。Termux JNI 本地构建按源码、脚本、校验器与 NDK 工具链指纹复用未变化的产物，保留文件时间戳。命中仍校验来源、ELF 和 APK。
- 本地脚本接受 `--max-workers=4`、`--offline`、`--profile`、`--[no-]configuration-cache`、`--[no-]build-cache`；只在依赖已齐备时使用离线模式。阶段日志分别记录签名前置检查、原生输入、Gradle 和产物验证。Changelog 和 Termux AM 资产复制任务允许 Gradle Build Cache 按真实输入复用；Debug 与 Release 共用同一份脚本和扩展文档生成资产。AM 自身仍由对应 variant 的 Gradle 增量构建负责（两个目标包名不同），原生输入和最终 APK 校验保持完整，Rust/PRoot APK 内容不再重复通过 unzip/cmp 比对。Gradle 任务图可先用 `./gradlew tasks --all` 检查，不触发完整 APK 构建。

正式包加 `--release`。脚本也接受 `AGCLIO_RUST_JNI_DIR`，由构建宿主设置。脚本启动 Gradle 前检查原生输入及来源摘要，正式包复制前校验 APK 内实际 ELF、PRoot provenance/license、禁止 Go Bridge 资产；保留对应 PRoot 源码归档。直接 Gradle 打包须传 `-PrustRuntimeJniDir`、`-PprootProfile=enhanced`、`-PprootCandidateDir`、`-PprootProvenanceSha256`。Android APK 只支持 ARM64，PRoot 只接受锁定源码产物（enhanced 或供调试比较的 upstream）；Linux 服务的 x86_64 构建不受影响。所有静态校验不代表设备验收。

云端正式签名由 Actions Secret 提供；具备完整工具链的独立 Linux 宿主如需复现，使用仓库外的私有签名配置。

脚本启动 Gradle 前比对 keystore 的证书，产出后通过 `apksigner` 校验证书再复制到 `output/`。

可将 `APK` 设置为 `output/` 中已验证的产物，使用 Android Build Tools 查看签名和架构。Gradle 原始产物位于 `app/build/outputs/apk/release/`。

```sh
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --verbose --print-certs "$APK"
"$ANDROID_HOME/build-tools/36.0.0/aapt2" dump badging "$APK"
```

架构应仅显示 `arm64-v8a`，语言配置应包含 `zh-Hans`。应用最低支持 Android 17（API 37）；在 Android 17 或更新版本的 ARM64 设备上，分别用简体中文及英语系统语言启动应用以验证界面。

汉化版使用自己的发布签名。Android 只允许用相同应用 ID 和相同签名的包原地升级，因此已安装上游官方版时，需要先备份数据并卸载官方版，再安装汉化版。
外置 Termux:API 与主应用共享 Android UID，必须和主应用使用同一签名。上游提供的外置 APK 使用上游签名，与汉化版的签名不同。

## 工程结构与构建成本收敛

目标是降低维护、冷构建和增量构建成本，以职责内聚、稳定接口、单向依赖和实际编译隔离收益决定模块粒度。Gradle 模块是编译及依赖边界，包和目录承担模块内部职责分类。维持 [开发规则](../AGENTS.md) 定义的 Kotlin/Rust 分工、CLI 原生能力和外接运行环境定位。

### 模块调整方案与实施进度

以整改前的 27 个 Gradle 模块为基线，优先收敛至 18 个左右，进一步评估 16–18 个的合理范围。数量仅为规划参考，以真实调用、资源、测试和增量构建结果决定最终边界。优先复用现有主模块目录和 Kotlin 包名，避免无价值的目录改名及业务重写。

| 现有模块 | 候选归属 | 职责 |
| --- | --- | --- |
| core-domain、core-agent-api | core-domain（公共契约） | 已合并至原 domain 目录，转为 Kotlin/JVM Library；保留包名和契约，待编译验收 |
| core-bridge-api | core-platform | Android 宿主回调 DataUiBridge 及其测试迁入平台模块，保留包名与注册方式 |
| protocol-acp、protocol-paseo | core-protocol | 已合并并转换为 Kotlin/JVM Library，保留独立协议实现；待编译验收 |
| core-runtime、core-device、core-network | core-platform | Android 系统、网络与外接运行环境能力 |
| core-bridge、core-engine | core-bridge | 应用层后端连接、事件和数据适配 |
| core-designsystem、core-ui-theme、core-navigation | core-designsystem | 公共主题、设计标准与导航；稳定路由契约如有编译隔离价值则独立保留 |
| feature-files、feature-run | feature-workspace | 文件及运行工作区 |

保留 app、termux-am、core-prefs、core-ui-resources、core-ui-components、core-terminal-view、protocol-agy-proto、agent-providers、agent-paseo、feature-chat、feature-settings、feature-ide 的独立边界。进一步评估 Workspace 与 IDE、Contracts 与 Protocol 的合并价值，注意编辑器依赖传播和公共契约稳定性。AGY Protobuf 生成、独立辅助 APK 及重型第三方渲染组件优先隔离。独立模块确有维护、依赖或编译隔离收益时予以保留。

纯 Kotlin/JVM 模块优先使用 JVM Library；转换前核对 Android API、资源、Manifest、生成代码、测试框架及插件要求。依赖关系按实际公开 ABI 收敛：内部依赖使用 implementation，公共 API 需要的依赖才使用 api；通过 Kotlin internal/private 限制实现暴露。应用入口负责组装，功能模块避免互相依赖具体实现；复用已有契约，不为形式上的分层增设接口或管理器。

### 并行实施分工

各组以共同开发分支为唯一基线，优先完成本组模块收敛及内部精简；不创建任务分支，不重复触发完整 APK 构建。

| 实施组 | 负责模块与边界 |
| --- | --- |
| 公共契约与协议 | core-domain（含原 agent-api）、core-protocol；AGY Protobuf 保持独立，验证 JVM 化与公共 API |
| 平台与后端连接 | core-platform、core-prefs、core-bridge；保留现有 APP/Rust 职责，核查资源和系统入口 |
| 公共 UI | core-designsystem、core-ui-theme、core-navigation、core-ui-components、core-ui-resources、core-terminal-view；保留已定稿交互和独立资源、渲染边界 |
| 应用业务 | feature-files、feature-run、feature-ide、feature-chat、feature-settings、agent-providers、agent-paseo；合并工作区，精简重复应用业务，保留 CLI 原生差异 |
| 构建与整合 | settings.gradle.kts、根 Gradle 配置、版本目录、公共构建约定、CI、脚本及 app 组装；维护全局模块图、汇总跨组迁移并集中验收 |

各组负责本组源码、测试、资源与模块级构建配置；跨组依赖改动提前协调并由整合组统一处理共享文件。迁移时先确认最新 HEAD，按可回溯的完整迁移组提交，禁止覆盖其他组改动。已完成协议模块迁移后，以 `core-protocol` 为唯一协议模块入口，不继续引用原两个 Gradle 模块；源码包和协议语义保持原样。实际编译及测试由约定构建环境集中验证。

公共契约和协议均使用 Kotlin/JVM + Java Library，继承仓库 Kotlin 版本，JDK 21 工具链及 JVM 17 字节码；测试入口为 `:core-domain:test`、`:core-protocol:test`。Android 宿主回调留在 core-platform，避免将 Android SDK 依赖引入公共契约。Navigation、IDE 等已有独立职责的模块不为达到数量指标而强行合并，以实际维护和增量编译收益决定。

### 合并与精简同步实施

每组合并同时检查源模块及其调用方，交付完整、可验证的精简结果：

- 合并同职责的重复工具函数、数据转换、状态读取、事件映射、UI 组件调用和构建配置；复用已有正确实现。不同 CLI 的原生语义和已适配功能继续独立保留。
- 移除仅为旧模块边界存在且不再承担隔离、测试或协议职责的转发接口、包装类、重复模型与无效中间调用；必要的公共契约仍保留。
- 清理已被替代的 Kotlin 管理逻辑、旧服务入口、重复状态容器、无效轮询和已确认无用的资源及依赖。CLI 原生能力、Rust 执行契约、APP 环境与组件管理职责按开发规则保持；不借模块合并再次迁移核心业务。
- 以实际引用、动态注册、反射、序列化、JNI、资源引用、Manifest、测试及 CI 调用关系确认退役范围，删除旧模块目录、空壳、过渡别名和无用 Gradle 入口；不以行数或模块数量作为删除依据。
- 保留现有 UI 设计、语义色、动画、多语言及交互。迁移 Runtime/Device 时合并同路径 strings.xml 并核对资源键、格式占位符及 R 命名空间；保留设计系统现有资源和生成任务。

### 构建配置与按需复用

公共 Android Library 的 SDK 默认值由 `settings.gradle.kts` 中的 Android Settings 插件统一提供；Termux AM 保留独立 SDK，APP 保留原生打包脚本所读取的显式 minSdk。公共 Compose Library Host Test 约定由根 Gradle 配置提供，截图测试等专用配置仍留在所属模块。

CI 编译策略对比使用现有 `Incremental build configuration and compilation check` 的 `compiler_profile` 选项：`normal` 维持原有回归流程，`in-process` 与 `daemon` 只编译 `:app:compileDebugKotlin`，不打包、不运行 Rust 或回归测试。两种模式均限制为 2 workers、关闭并行、Gradle Build Cache 与 Configuration Cache，Daemon 模式禁止编译器自动回退，分别使用 5 GiB Gradle 堆及 2 GiB Gradle + 3 GiB Kotlin daemon 堆，上传 Gradle profile 与 Kotlin build report。比较同一源码、runner 和依赖缓存条件下实际执行的任务，避免把缓存命中误判为编译器加速；该参数仅用于测量，不改变正常 CI 的默认策略。新版 Kotlin Build Tools API 支持 in-process 增量编译，实际收益以 Kotlin 报告为准。

- 使用现有版本目录与 Wrapper 统一版本；将真正重复的 Android Library、JVM、Compose 配置收敛为最小的 Gradle convention plugins 或等效公共配置，保留模块自身差异。优先采用惰性任务注册、精确输入输出和可缓存任务，避免新增重复构建编排。
- 以 GitHub Actions runner 实际 CPU、内存为依据，实测 Kotlin Daemon/in-process、worker 数和 GC 后选型；不为手机建立编译参数体系。保留 Build Cache、Configuration Cache 和有效增量编译，日常不执行 clean。
- 复用现有 android-native-inputs.yml、Rust Workspace 和 build_all_apks.sh 共用入口。Rust、Crest、PRoot、Termux JNI 按各自产物的完整输入指纹复用，Kotlin/UI 修改不使未变化的原生组件重新编译。Rust 宿主测试与 Android 交叉编译按验证目的分别执行；正式发布继续执行必要的回归与产物完整性校验。Linux rootfs 与 CLI 独立更新。
- 缓存命中仍校验来源及兼容性；新仓库首次冷构建与同仓库热缓存构建分别统计。sccache 等辅助工具仅在实测有收益且不重复现有缓存能力时启用。

### 实施和验收

历史性能参照：第二账户 [2026-12-03 ARM64 Debug 构建](https://github.com/soda101401-coder/Agclio/actions/runs/47195457641/job/144572200638) 中，Gradle 初始配置检查 127 秒、Rust Dev 编译 94 秒、Android Release Rust 编译 230 秒、APK Gradle 构建 1069 秒（528 个任务：400 执行、127 从缓存恢复、1 已最新）；后续应用单测 51 秒且失败。Rust、Crest、PRoot 缓存均未命中。这是旧工作流的部分冷缓存参照，不是当前提交的全冷或热构建实测。后续固定提交、工具链、runner 规格和任务入口，分别记录无缓存、同输入重建、Kotlin 局部修改、Rust 局部修改的时间和执行/恢复/已最新任务数量。优先使用已有阶段日志、setup-gradle 构建摘要和按需 --profile，不额外触发发布。手动 staging APK 构建允许保存 Gradle User Home 缓存；配置 GRADLE_ENCRYPTION_KEY（GitHub Actions Secret）后才可跨 CI 运行保存和恢复 Configuration Cache。手机不参与构建性能测量。签名工作流不跨运行保存 Configuration Cache。

1. 核对共同分支最新模块依赖图、源码、资源、测试与 CI 路径；记录同一工具链下现有冷构建、无改动重建、单功能修改及 Rust 修改的任务范围和耗时，优先复用已有 Actions 日志、Gradle --profile 或按需使用 Gradle Profiler。
2. 分组迁移薄模块和关联职责，同步完成上面的精简及依赖收敛；每组更新 settings.gradle.kts、项目依赖、资源命名空间、测试入口、构建脚本、工作流及相关文档，确认无旧模块引用、循环依赖、重复实现或丢失功能。提交粒度以完整迁移组为准，便于回溯。
3. 验证 Gradle 配置、受影响模块编译和测试、APK 构建及缓存复用；对比相同环境的构建时间、实际执行任务、缓存命中和编译传播。未验证的性能收益不得作为完成结论；如合并使增量编译或维护显著恶化，保留原有合理边界。
4. 完整验收覆盖现有 Agent 聊天、设置、原生登录与运行链路、环境切换、公共 UI、工作区、终端及首次安装的运行环境下载；保持签名、应用 ID、资源与原生产物兼容。遵守开发规则的外部构建授权，不为每组迁移反复触发完整 APK 构建；集中进行必要的构建及真机回归。区分静态检查、真实编译与设备验收。

参考标准：[Android 模块化指南](https://developer.android.com/topic/modularization)、[常见模块化模式](https://developer.android.com/topic/modularization/patterns)、[Android 构建性能优化](https://developer.android.com/build/optimize-your-build)、[构建性能分析](https://developer.android.com/build/profile-your-build)、[Gradle API 与 implementation](https://docs.gradle.org/current/userguide/java_library_plugin.html)、[Gradle Convention Plugins](https://docs.gradle.org/current/userguide/implementing_gradle_plugins_convention.html)。

## CI 与正式发布

日常提交和 Pull Request 不自动触发云端检查或 Linux 服务构建。需要时手动运行 `Incremental build configuration and compilation check`（`rust_only` 仅 Rust、`runtime_only` 运行环境相关验证、`chat_previews` 聊天样式预览，默认完整验证）；单独 UI 规范、Rust Edition 专项和 Linux 服务产物均为手动入口。正式发布仍保留原有测试与签名、原生产物审计。Rust 工作区单测和两个进程 smoke 共用 `bash scripts/test-rust-workspace.sh`，可直接在 Linux 本地运行，使用 Cargo 自身配置（可选 `CARGO_BUILD_JOBS` 控制并发）。

正式发布、调试预览与本地 APK 均调用 `scripts/build_all_apks.sh`。CI 仅准备签名及原生输入、调用共用打包入口、按原发布约定命名并上传产物。正式发布额外指定 `--audit-ndk` 运行原有 NDK 符号审计；预览使用 `--isolated-preview`。发布工作流默认只上传验签后的 Actions Artifact，公开发布需显式启用 `publish`。复现早于共用入口的历史提交时，使用该提交对应的工作流版本。

完整 Termux 运行环境通过 `runtime.json` 独立发布。自动下载要求兼容的 ABI、APK 版本、Android SDK 和 SHA-256。更新 APK 时无需同步发布运行环境。

## 上游参考和补充翻译

原 AntiGem 仅作为技术参考。可获取其历史及上游版本，按实际价值选择性迁移；开发、提交和整合遵循 [AGENTS.md](../AGENTS.md)，不直接将上游整体合入正式主线。

新增界面文案时，在所属资源模块的 `src/main/res/values/` 保留英文默认值，在对应 `values-b+zh+Hans/` 添加同名简体中文资源；公共 UI 文案使用 `core-ui-resources`。保持格式占位符、命令、路径和模型名称一致。用上面的构建命令和两种系统语言验证改动。

项目备份创建通过现有 Rust Local Bridge 的 `project-backup` 子命令执行，保留原 ZIP 与 `antigem_project_manifest.json` v1；复用 Git、tar、Info-ZIP，校验成功后原子发布。Termux `backup_projects` 兼容命令由 Android 生成轻量转发入口，不再打包 Python/Shell 业务。项目恢复仍使用既有脚本，迁移与旧归档兼容需单独验证。
