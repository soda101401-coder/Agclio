# 构建 Agclio

本文供编译、构建与发布专责人员使用；常规开发人员只提交 main，不执行这些任务。

正式 ARM64 构建使用 JDK 21、Android SDK、NDK 28.2.13676358、Rust 1.99.1（根目录 rust-toolchain.toml）、Python ≥3.12、Git、make 和必要 Linux 工具。工程编译验证与 APK 打包可在具备完整工具链的 Linux 构建宿主执行，也可使用 GitHub Actions；手机主要用于安装和真机验收。本地与远程受管 Bridge 均由 Rust Workspace 提供；Go 工程已退出当前源码树与构建任务。Linux 服务器使用独立的 Linux server artifacts 工作流，不复用 Android ELF。
安装 SDK Platform 37.1、SDK Platform 36 和 Build Tools 36.0.0，并通过 `ANDROID_HOME` 指定 SDK 路径。
Gradle 版本由仓库中的 Wrapper 固定。

```sh
git clone https://github.com/soda101401-coder/Agclio.git
cd Agclio
sdkmanager 'platforms;android-36' 'platforms;android-37.1' 'build-tools;36.0.0'
```

请完整克隆主仓库。构建会读取 `version.json` 的提交历史来生成应用内的更新记录。
复现某次发布时，检出该 Release 对应的标签。
同步上游时，在第一次克隆后设置 `upstream` 远程。选定新版 Release 对应的构建提交后，更新 `main` 分支并检查新增的英文资源是否已有对应的 `values-b+zh+Hans` 条目。

```sh
git remote add upstream https://github.com/Santoshkurmi/antigem.git
git fetch upstream --tags
```

将本项目的发布签名密钥保存在仓库外的私有位置，并设置环境变量 `ANTIGEM_KEYSTORE` 指向其绝对路径。
构建直接使用 `ANTIGEM_KEYSTORE` 指向的密钥文件；未设置时兼容仓库忽略的 `app/release.jks`。密钥别名默认 `antigem`，可用 `RELEASE_KEY_ALIAS` 指定，口令取自 `RELEASE_KEYSTORE_PASSWORD` / `RELEASE_KEY_PASSWORD`。
请保留同一签名密钥以供后续构建，并妥善备份。Android 只允许同包名、同证书的 APK 原地升级；本地与 CI 构建须共享同一密钥，换一次密钥就意味着所有用户卸载重装。严禁将密钥文件、Base64 内容或口令提交到 Git、Issue 或发布附件。完整规则见 [`SIGNING.md`](SIGNING.md)。

云端日常验证使用 `CI Verification`（`.github/workflows/ci-verify.yml`），完整 APK 使用 `Android ARM64 APK Build & Release`（`.github/workflows/android-apk.yml`），低频原生组件（PRoot、Crest、Burrow、Termux JNI）由 `Native Executors & Rust JNI`（`.github/workflows/native-executors.yml`）独立构建与版本化锁定。

ARM64 正式本地打包统一通过 `cargo xtask` 编排（源码位于 `native/xtask`）。两个自研 Rust 组件均继承根目录 `rust-toolchain.toml`（Rust 1.99.1），共享 `native/Cargo.lock` 和 `native/target`。低频原生组件（Crest、Termux JNI、PRoot、Burrow）通过 `native/native-executors-lock.json` 与内容寻址指纹锁定，日常构建直接复用已校验的预编译包或缓存，仅在源码、补丁、ABI、`minSdk` 或工具链变化时重新构建。

在支持锁定 NDK 的 Linux x86_64 宿主上，统一构建入口为：

```bash
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
rustup target add aarch64-linux-android
cargo xtask rust-android --component core --out-dir /absolute/path/to/jniLibs
cargo xtask native-executors build --component all --proot-dir /absolute/path/to/agclio-proot-source
cargo xtask apk --mode release-fast --rust-jni-dir /absolute/path/to/jniLibs --proot-dir /absolute/path/to/agclio-proot-source
```

常用构建模式：
- `--mode debug`：调试包（`ai.antidev`，无 R8）
- `--mode isolated-preview`：隔离预览包（`ai.antexec`，无 R8）
- `--mode release-fast`（CI `signed-fast`）：日常签名测试包（`ai.antigcn`，保留正式签名、16KB 对齐和全部 ELF/原生资产校验，跳过 R8 混淆以缩短日常测试耗时）
- `--mode release`（CI `signed-release`）：正式发布包（完整 R8 优化、`mapping.txt`、NDK 符号审计、16KB 对齐及 PRoot 对应源码归档）

自研 core 一次 Cargo 调用构建两个 Workspace 包；Cargo 自身管理增量产物，不要在普通构建前执行 clean。Cloud 无需单独编译；预制输入在独立 Linux 构建宿主可使用原有参数显式传入。不要把手机的 ARM64 宿主与 NDK 的 Android ARM64 目标混为一谈。

- `AGCLIO_NATIVE_JOBS=2` 可限制 Cargo、Crest 和 PRoot 的编译并发；高性能 Linux 宿主可按内存提高。Gradle 默认 5 GiB 堆、Kotlin in-process、最多 4 个 worker，用户级 Gradle 属性可按实际内存覆盖。CI 当前 APK 构建限制为 2 workers 并关闭并行；根据同一 runner 的实测结果调整。
- 可选 `AGCLIO_USE_SCCACHE=1`，要求宿主已安装 sccache；启用时关闭该 Rust 调用的增量编译模式。默认复用 Cargo 的本地 target，不自动安装 sccache。
- 正式与调试 APK 共用 [原生输入工作流](../.github/workflows/native-executors.yml) 准备 Rust、Crest、PRoot、Burrow、Termux JNI 产物，正式发布额外执行 Rust 单测和进程 smoke；源码、锁、相关构建器或锁定工具链身份变化才使相应缓存失效。正式构建与普通构建分别保存 Rust JNI 产物；精确命中时跳过 Android 交叉编译，正式宿主测试仍执行。Termux JNI 本地构建按源码、脚本、校验器与 NDK 工具链指纹复用未变化的产物，保留文件时间戳。命中仍校验来源、ELF 和 APK。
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

## 构建配置与增量复用

模块边界见 [架构规范](ARCHITECTURE.md)，实际模块以 `settings.gradle.kts` 为准。公共 Android SDK、Gradle Wrapper、版本目录、Rust 工具链及构建入口集中管理；子模块不重复指定。Rust Edition 变更需通过 `cargo fix --edition`、锁定依赖与 Android 交叉编译验证。

- 日常保留 Gradle Build Cache、Configuration Cache、Kotlin 增量编译与 Cargo 缓存，不无故 clean。按宿主资源选择并发和 JVM 参数，以相同工具链和任务的实测判断收益。
- 原生输入按完整指纹复用，Kotlin/UI 修改不应触发未变化的 Rust 或第三方组件重建。Android 交叉编译走 `cargo xtask`；独立 Linux 与 Termux 不混用不兼容二进制；Codex Cloud 复用现有 CLI，不独立编译其上游依赖树。
- 编译、模块测试、Rust 宿主验证、Android 交叉验证和 APK 打包按实际任务选择，命令及 CI profile 见 [编译与验证矩阵](#编译与验证矩阵)。不以全量 APK 构建替代编译检查。
- 构建并发布 APK 前记录完整提交 SHA、源分支、工作区状态、versionCode 与产物校验信息；APK、Linux rootfs、CLI 和原生组件独立更新，保留版本兼容及来源校验。

## 编译与验证矩阵

由编译构建专责人员按改动范围选择验证。静态检查不等于实际编译或真机验收。

| 改动 | 命令 |
|---|---|
| Kotlin 编译（Release） | `./gradlew --continue --parallel --max-workers=2 compileReleaseKotlin compileReleaseJavaWithJavac compileKotlin compileJava` |
| Kotlin 编译（Debug） | `./gradlew --continue --parallel --max-workers=2 compileDebugKotlin compileDebugJavaWithJavac compileKotlin compileJava` |
| 模块回归测试 | `./gradlew --continue testReleaseUnitTest -x :app:testReleaseUnitTest :core-domain:test :core-protocol:test -Pandroid.onlyEnableUnitTestForTheTestedBuildType=false` |
| Rust 工作区验证 | `CARGO_BUILD_JOBS=4 cargo xtask rust-validate` |
| Rust + NDK 交叉验证 | `cargo xtask rust-validate --ndk "$ANDROID_HOME/ndk/28.2.13676358"` |
| UI 设计系统 | `python3 scripts/check_ui_design_system.py --self-test` 与 `python3 scripts/check_ui_design_system.py --base <基线条目>` |
| 聊天样式截图 | `./gradlew :core-ui-components:updateDebugChatStylesDefaultTestSuite -Pandroid.experimental.enableScreenshotTest=true -Pandroid.experimental.testSuiteSupport=true` |

云端验证使用 `CI Verification`（`.github/workflows/ci-verify.yml`），手动触发时可按改动选择 profile：

| profile | 覆盖 |
|---|---|
| `normal` | Kotlin 编译 + 模块回归测试 + Rust 验证 + UI 设计系统检查 |
| `release-compile` | 只编译 Release 生产代码及 JVM 模块；不运行测试、不打包 |
| `debug-check` | Debug 编译 + 回归测试 |
| `runtime-only` | 终端/运行环境相关模块编译与单测 |
| `chat-previews` | 聊天样式截图渲染与产物上传 |
| `rust-only` | 仅 Rust 工作区验证 |
| `rust-edition-audit` | Rust 验证 + Android NDK 交叉编译 |
| `ui-only` | 仅 UI 设计系统检查 |

云端验证使用 main 的指定提交；启动长时任务前检查是否已有同类进程。

## CI 与正式发布

正式发布须获得用户授权并通过构建、签名和功能回归验证。`version.json` 的 `version_code` 单调递增，`release_tag` 对应 `v<version_name>-zh-cn.<序号>`，标签重复会被拒绝；应用内更新读取其中的 changelog。发布标签与实际源码提交对应。

GitHub Actions 收敛为 4 个工作流：
1. `android-apk.yml`：ARM64 APK 构建与正式发布（支持 `signed-fast`、`signed-release`、`debug`、`isolated-preview` 与按需 `publish`）。
2. `native-executors.yml`：Rust JNI 及解耦原生组件（PRoot、Crest、Burrow、Termux JNI）独立构建、缓存与版本化预编译 Release 发布。
3. `linux-server.yml`：Linux x86_64 / aarch64 服务端产物构建与打包（调用 `cargo xtask linux-server`）。
4. `ci-verify.yml`：工程验证（Kotlin 编译/单测、Rust Workspace 边界/单测/Android check、UI 设计系统回归）。

日常提交和 Pull Request 不自动触发云端检查或 Linux 服务构建。Rust 工作区单测与进程 smoke 统一通过 `cargo xtask rust-test` / `cargo xtask rust-validate` 运行。正式发布仍保留完整 R8 优化、单元测试、签名验签、16KB 对齐、NDK 符号审计与 PRoot 对应源码归档。

Linux 运行环境通过 `runtime.json` 独立发布。自动下载要求兼容的 ABI、APK 版本、Android SDK 和 SHA-256。更新 APK 时无需同步发布运行环境。

## 上游参考和补充翻译

原 AntiGem 仅作为技术参考。可获取其历史及上游版本，按实际价值选择性迁移；开发、提交和整合遵循 [AGENTS.md](../AGENTS.md)，不直接将上游整体合入正式主线。

新增界面文案时，在所属资源模块的 `src/main/res/values/` 保留英文默认值，在对应 `values-b+zh+Hans/` 添加同名简体中文资源；公共 UI 文案使用 `core-ui-resources`。保持格式占位符、命令、路径和模型名称一致。用上面的构建命令和两种系统语言验证改动。

项目备份创建通过现有 Rust Local Bridge 的 `project-backup` 子命令执行，保留原 ZIP 与 `antigem_project_manifest.json` v1；复用 Git、tar、Info-ZIP，校验成功后原子发布。Termux `backup_projects` 兼容命令由 Android 生成轻量转发入口，不再打包 Python/Shell 业务。项目恢复仍使用既有脚本，迁移与旧归档兼容需单独验证。
