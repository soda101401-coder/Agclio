# 构建 AntiGem 简体中文版

正式 ARM64 构建使用 JDK 21、Android SDK、NDK 28.2.13676358、Rust 1.99.1（根目录 rust-toolchain.toml）、Python ≥3.12、Git、make 和必要 Linux 工具。正式 APK 由 GitHub Actions 构建。本地与远程受管 Bridge 均由 Rust Workspace 提供；Go 工程已退出当前源码树与构建任务。Linux 服务器使用独立的 Linux server artifacts 工作流，不复用 Android ELF。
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

在手机上先运行一次 `adev` 进入交互式 Ubuntu 会话，再在同一会话内串行执行 Gradle 命令。逐条从外层运行 `adev '<命令>'` 会结束对应 PRoot 会话，实测下一次调用需要启动新的 Gradle Daemon。依赖缓存已准备好时可加 `--offline`。日常只跑当前模块所需的测试，改动跨模块后再运行应用级测试。现有 APK 脚本在本地 F2FS 工作树自动开启 Gradle 文件监视，可以用 `--no-watch-fs` 关闭。直接使用 Gradle 时，在手机的 F2FS 工作树加 `--watch-fs`。

```sh
./gradlew :core-domain:testDebugUnitTest --watch-fs
./gradlew :app:assembleDebug -Pchroot=false --watch-fs
./gradlew :app:testDebugUnitTest --watch-fs
```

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

自研 core 一次 Cargo 调用构建两个 Workspace 包；Cargo 自身管理增量产物，不要在普通构建前执行 clean。Cloud 无需单独编译；预制输入在手机端继续使用原有参数显式传入。不要把手机的 ARM64 宿主与 NDK 的 Android ARM64 目标混为一谈。

- `AGCLIO_NATIVE_JOBS=2` 可限制 Cargo、Crest 和 PRoot 的编译并发；高性能 Linux 宿主可按内存提高。Gradle 默认 5 GiB 堆、Kotlin in-process、最多 4 个 worker，用户级 Gradle 属性可按实际内存覆盖。优先在同一 adev 会话内复用 JVM；必要时用 --max-workers=2 降低并发。
- 可选 `AGCLIO_USE_SCCACHE=1`，要求宿主已安装 sccache；启用时关闭该 Rust 调用的增量编译模式。默认复用 Cargo 的本地 target，不自动安装 sccache。
- 正式与调试 CI 共用 `android-native-inputs.yml` 准备 Rust、Crest、PRoot、Termux JNI 产物，正式发布额外执行 Rust 单测和进程 smoke；源码、锁、相关构建器或锁定工具链身份变化才使相应缓存失效。命中仍校验来源、ELF 和 APK。
- 本地脚本接受 `--max-workers=4`、`--offline`、`--profile`、`--[no-]configuration-cache`、`--[no-]build-cache`；只在依赖已齐备时使用离线模式。阶段日志分别记录签名前置检查、原生输入、Gradle 和产物验证。Changelog 和 Termux AM 资产复制任务允许 Gradle Build Cache 按真实输入复用；Debug 与 Release 共用同一份脚本和扩展文档生成资产。AM 自身仍由对应 variant 的 Gradle 增量构建负责（两个目标包名不同），原生输入和最终 APK 校验保持完整，Rust/PRoot APK 内容不再重复通过 unzip/cmp 比对。Gradle 任务图可先用 `./gradlew tasks --all` 检查，不触发完整 APK 构建。

正式包加 `--release`。脚本也接受 `AGCLIO_RUST_JNI_DIR`，在 `adev` 会话内设置即可。脚本启动 Gradle 前检查原生输入及来源摘要，正式包复制前校验 APK 内实际 ELF、PRoot provenance/license、禁止 Go Bridge 资产；保留对应 PRoot 源码归档。直接 Gradle 打包须传 `-PrustRuntimeJniDir`、`-PprootProfile=enhanced`、`-PprootCandidateDir`、`-PprootProvenanceSha256`。Android APK 只支持 ARM64，PRoot 只接受锁定源码产物（enhanced 或供调试比较的 upstream）；Linux 服务的 x86_64 构建不受影响。所有静态校验不代表设备验收。

本机正式打包也在 `adev` 会话内执行。启动器使用环境变量白名单，因此要在进入会话后加载仓库外的私有签名配置。私有配置应导出本页列出的签名变量，并由密钥持有人提供。签名配置路径须能从容器内读取。

```sh
source /签名配置的绝对路径
bash scripts/build_all_apks.sh --release
```

脚本启动 Gradle 前比对 keystore 的证书，产出后通过 `apksigner` 校验证书再复制到 `output/`。

可将 `APK` 设置为 `output/` 中已验证的产物，使用 Android Build Tools 查看签名和架构。Gradle 原始产物位于 `app/build/outputs/apk/release/`。

```sh
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --verbose --print-certs "$APK"
"$ANDROID_HOME/build-tools/36.0.0/aapt2" dump badging "$APK"
```

架构应仅显示 `arm64-v8a`，语言配置应包含 `zh-Hans`。应用最低支持 Android 17（API 37）；在 Android 17 或更新版本的 ARM64 设备上，分别用简体中文及英语系统语言启动应用以验证界面。

汉化版使用自己的发布签名。Android 只允许用相同应用 ID 和相同签名的包原地升级，因此已安装上游官方版时，需要先备份数据并卸载官方版，再安装汉化版。
外置 Termux:API 与主应用共享 Android UID，必须和主应用使用同一签名。上游提供的外置 APK 使用上游签名，与汉化版的签名不同。

## CI 与正式发布

日常提交和 Pull Request 不自动触发云端检查或 Linux 服务构建。需要时手动运行 `Incremental build configuration and compilation check`（`rust_only` 仅 Rust、`runtime_only` 运行环境相关验证、`chat_previews` 聊天样式预览，默认完整验证）；单独 UI 规范、Rust Edition 专项和 Linux 服务产物均为手动入口。旧 `Shared component checks` 已由统一检查入口取代。正式发布仍保留原有测试与签名、原生产物审计。Rust 工作区单测和两个进程 smoke 共用 `bash scripts/test-rust-workspace.sh`，可直接在 Linux 本地运行，使用 Cargo 自身配置（可选 `CARGO_BUILD_JOBS` 控制并发）。

正式发布、调试预览与本地 APK 均调用 `scripts/build_all_apks.sh`。CI 仅准备签名及原生输入、调用共用打包入口、按原发布约定命名并上传产物。正式发布额外指定 `--audit-ndk` 运行原有 NDK 符号审计；预览使用 `--isolated-preview`。发布工作流默认只上传验签后的 Actions Artifact，公开发布需显式启用 `publish`。复现早于共用入口的历史提交时，使用该提交对应的工作流版本。

完整 Termux 运行环境通过 `runtime.json` 独立发布。自动下载要求兼容的 ABI、APK 版本、Android SDK 和 SHA-256。更新 APK 时无需同步发布运行环境。

## 同步上游和补充翻译

首次克隆后可用 `git remote add upstream https://github.com/Santoshkurmi/antigem.git` 关联上游。同步时运行 `git fetch upstream --tags`，核对官方 Release 实际构建的提交，再将该提交合并到 `main` 分支。

新增界面文案时，在 `app/src/main/res/values/` 保留英文默认值，在 `app/src/main/res/values-b+zh+Hans/` 添加同名的简体中文资源。保持格式占位符、命令、路径和模型名称一致。用上面的构建命令和两种系统语言验证改动。

项目备份创建通过现有 Rust Local Bridge 的 `project-backup` 子命令执行，保留原 ZIP 与 `antigem_project_manifest.json` v1；复用 Git、tar、Info-ZIP，校验成功后原子发布。Termux `backup_projects` 兼容命令由 Android 生成轻量转发入口，不再打包 Python/Shell 业务。项目恢复仍使用既有脚本，迁移与旧归档兼容需单独验证。
