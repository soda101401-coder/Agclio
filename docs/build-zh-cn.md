# 构建 Agclio

开发人员只修改、静态检查并提交小号仓库 `soda101401-coder/Agclio` 的 `main`。专责人员在收到指示后，从最新或指定的 `main` 提交统一编译或构建，不为每个改动单独启动任务。

## 本地慢动作补帧依赖

`core-video` 复用 NDK 28.2.13676358 与 arm64-v8a，需要 Android SDK CMake 3.22.1 或更高版本。首次原生配置通过 CMake FetchContent 下载并校验腾讯 ncnn 20250916 Android Vulkan 静态 SDK（与 NDK 28.2 clang 19.0.1 ABI 匹配），离线环境可设置 CMake 变量 `FETCHCONTENT_SOURCE_DIR_NCNN_SDK` 指向包含 `arm64-v8a/lib/cmake/ncnn` 的已校验解压目录。RIFE 模型由应用按需下载，未打入 APK。上游 Warp 层来自 nihui/rife-ncnn-vulkan a7532fc3，补充显式标准头文件并移除 ncnn 20250916+ 已废弃的 Vulkan pack8 路径，许可见 core-video/src/main/resources/META-INF/agclio。

## 编译与验证

推送 `main` 不会自动编译。补丁可先合入主线，需验编时再手动运行 CI Verification；手动签名、出包和发布流程不变。

Agclio 本体与 GitHub Actions 统一按 `settings.gradle.kts` 编译到 Android SDK 37.1。App 内「组件与工具」为手机项目单独安装的 SDK 也是 37.1，不能代替宿主 SDK。

- **只编译**：用 [CI Verification](../.github/workflows/ci-verify.yml) 的 `release-compile`，检查 Release Kotlin/Java 和 JVM 模块，不打包、不签名、不更新下载页。本机复用这组 Gradle 任务；只查单模块才用模块任务。需要回归选 `normal`，只查 Rust 用 `cargo xtask rust-validate`，涉及 Android 原生目标再加 `--ndk "$ANDROID_NDK_HOME"`。
- **只出包**：直接跑一次 `signed-fast`（本机 `release-fast`），它已带 Release 编译，不先另跑一轮全量编译。明确要求先编译再出包时，用同一工作区、Gradle User Home、JDK/SDK 和打包对应的原生输入及构建参数，保留已有输出。

### 云机固定编译入口

接入项目云机，从固定工具目录 `agclio-apk-lab` 读取唯一的 `cloud-build.env`（也可用 `AGCLIO_CLOUD_PROFILE` 指定已核实的位置）。它指向正式 checkout、JDK、SDK/NDK、Gradle/Cargo/Rust 缓存和日志目录，文件在 Git 之外且不含签名。云机重连可见的文件可能回到较早状态；每次先核对计划编译的 `main` SHA、配置和工具，不从 `/tmp`、旧出包目录或团队实验区凑工具。缺项或离线依赖未命中时，保持本机缓存不动，直接走 GitHub 的 `release-compile`。

```bash
(
  set -euo pipefail
  profile="${AGCLIO_CLOUD_PROFILE:-./cloud-build.env}"
  test -r "$profile" || { echo '固定云机配置未找到，请用 GitHub release-compile'; exit 1; }
  source "$profile"
  cd "$AGCLIO_COMPILE_DIR"
  test -z "$(git status --porcelain)"
  sha=$(git rev-parse HEAD)
  printf '编译提交：%s\n' "$sha"
  "$JAVA_HOME/bin/java" -version
  test -s "$ANDROID_HOME/platforms/android-37.1/android.jar" || { echo '固定 SDK 缺少 37.1'; exit 1; }
  test -s "$ANDROID_HOME/platforms/android-36/android.jar"
  test -x "$ANDROID_HOME/build-tools/36.0.0/aapt2"
  grep '^Pkg.Revision.*28\.2\.13676358' "$ANDROID_NDK_HOME/source.properties"
  test -d "$GRADLE_USER_HOME/caches/modules-2"
  test -d "$CARGO_HOME/registry"
  "$CARGO_HOME/bin/cargo" --version
  mkdir -p "$AGCLIO_COMPILE_LOG_DIR"
  ./gradlew --offline --continue --parallel --max-workers=2 --console=plain \
    compileReleaseKotlin compileReleaseJavaWithJavac compileKotlin compileJava \
    2>&1 | tee "$AGCLIO_COMPILE_LOG_DIR/$sha.log"
)
```

终端和上述日志记录实际任务与退出状态；此流程不生成 APK。Backdrop 2.0.2 改由 `:kyant-backdrop` 从[上游源码](../third_party/backdrop/README.md)构建，继承工程统一 SDK；工程固定 37.1，不跳过依赖检查。缺配置、SDK 或离线依赖时先报出确切缺项，不另开工作区或清缓存；需要转到 CI 则只选 `CI Verification → release-compile`，核对该次运行 SHA。

云机只保留一个正式编译工作区。临时 clone/worktree 任务结束后即移除：先确认补丁已交付或另行安全保存，没有独有提交、未提交文件、唯一产物、关联 worktree 或活跃进程。每日兜底清理只处理白名单内可重建的旧中间产物和确认可恢复的闲置副本；正式工具链、依赖缓存、签名、源码和交付产物不动。

## ARM64 APK 构建

1. 固定并记录 `main` 的完整提交、干净工作区和 `version.json` 的版本号。
2. Linux x86_64 宿主使用 JDK 21、Gradle Wrapper、SDK 36 和 37.1、Build Tools 36.0.0、NDK 28.2.13676358、仓库锁定 Rust、Python ≥3.12、Git 和 make。设置 `ANDROID_HOME`，复用已校验、与当前锁匹配的 Rust JNI 和原生执行器，不例行清缓存或重编；原生输入也可从[原生组件工作流](../.github/workflows/native-executors.yml)恢复。
3. 私有交付直接使用已校验产物的绝对路径。缺少匹配产物时才恢复或构建对应项，不因为改了 UI 重做原生输入。

```bash
cargo xtask apk --mode release-fast \
  --rust-jni-dir "$RUST_JNI_DIR" \
  --max-workers=2 --no-parallel --output-name Agclio-arm64-signed-fast.apk
```

原生产物缺失且没有匹配预构建包时，设好 `ANDROID_NDK_HOME`。只缺 JNI：按需用 `rustup target add aarch64-linux-android`，再跑 `cargo xtask rust-android --component core --out-dir "$RUST_JNI_DIR"`；只缺执行器包：用 `cargo xtask native-executors build --component all`。

| 模式 | 用途 |
| --- | --- |
| `release-fast` / CI `signed-fast` | 私有覆盖安装：`com.agclio`，原正式签名，不开 R8。 |
| `release` / CI `signed-release` | 正式发布候选：同包名、开启 R8，保留 mapping 和原生审计产物；独立宿主加 `--audit-ndk "$ANDROID_NDK_HOME"`。 |
| `debug` / `isolated-preview` | 独立测试：`ai.antidev` / `ai.antexec`，不覆盖正式包。 |

`xtask` 校验原生输入、包名、版本和 ARM64；签名包再验签和检查 16 KB 对齐。通过后把 APK 和 `SHA256SUMS` 写入 `output/`。私有交付前核对提交、版本、证书和实际下载的 SHA-256；覆盖安装须另做真机验收。变慢时先看现有日志：分开记录依赖下载、原生准备、Gradle 和验包；区分 `UP-TO-DATE`、`FROM-CACHE` 与实际重跑，不用一次冷构建推算热构建。Linux 服务器和运行环境独立构建，不随 APK 更新。

历史 Termux 引导的 `glibc-min-arm64.tar.xz` 已退出活跃源码树，不进入新 APK；精确旧样本仍可在 Git `f6fc2a1902b31cb171ea08a84f12a7c13c3dbb07:native/runtime-core/fixtures/glibc-min-arm64.tar.xz` 追溯。旧包诊断校验仍保留；Termux 导入和独立 Linux 使用各自实际安装的文件。

旧 Root Ubuntu 独立驱动及仅供其使用的旧手工测试已退役，可在 `5df0e7e03876a4aef3c3d7a9c77fe3405519af85` 的 `app/src/main/c/root_ubuntu.c` 和 `app/src/test/native/root_ubuntu/` 追溯；当前 Root chroot 驱动及 Agclio RT 不变。旧 AGY protobuf 生成器、协议快照与服务目录也可从 `f018d832b2fac561fda5d7f55783f31781f08019:proto_generator/` 追溯；当前 APP 不使用生成式 protobuf stub，保留实际的 framed gRPC-Web JSON 协议链。

签名 APK 的 Rust Bridge 由 `xtask apk` 对独立 APK 输入副本剥离普通符号；原始 JNI 缓存和 Debug 输入不变。剥离前保存完整原件到 `output/rust-symbols/<原始 ELF SHA256>.so`，每包保存 `apk-<APK SHA256>.json`（关联原件、APK 内 ELF 的 SHA256），并校验 Android 装载字段与载荷未变。CI 将符号作为独立私有 Actions 工件保留 7 天，不随公开 APK Release 或常规 APK 工件发布；本机按 ELF SHA 去重保留，供后续诊断。

## 构建签名

独立宿主从仓库外私有位置读取 `ANTIGEM_KEYSTORE` 和私有口令配置；Actions 使用现有 Secrets。变量和证书基准见 [签名配置](SIGNING.md)。签名前后必须匹配 [当前证书 SHA-256](../.github/release/android-release-signing-cert.sha256)，不匹配就停，不临时生成密钥，不改包名。

以后换签名另行处理：经确认后同步更换私有签名配置和仓库证书基准。若仍需覆盖安装，须先确认构建链支持 [Android 签名轮换](https://developer.android.com/tools/apksigner) 并真机验证从旧 APK 升级；只换新密钥不保证能覆盖安装。

## CI 与正式发布

手动运行 [Android ARM64 APK Build & Release](../.github/workflows/android-apk.yml) 时固定来源提交。默认使用 `signed-release` 生成正式签名候选包，`publish=false`。收到公开发布指令后才设置 `publish=true`。各构建模式统一读取 `version.json`，公开发布记录与实际构建提交对应。

### 私测 Dev APK

`private-dev` 复用 `signed-fast` 的 ARM64 Release 构建、同一份版本元数据和现有证书 (`com.agclio`)，显示名为 `Agclio Dev`，固定 `publish=false`。运行时只传接收端一次性的 X.509 **公有证书**。工作流用系统 OpenSSL 生成标准 CMS 密文，APK 仅上传 `.apk.cms`，Rust 符号另按上述私有工件流程留存。私钥留在接收端，解密后复核签名及应用信息。已有授权但无法手动 dispatch 时，可通过 `main` 的 `.github/private-dev-apk/request.json` 显式触发一次，文件只含公开证书与一次性请求编号。
