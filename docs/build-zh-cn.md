# 构建 Agclio

开发人员只修改、静态检查并提交小号仓库 `soda101401-coder/Agclio` 的 `main`。专责人员在收到指示后，从最新或指定的 `main` 提交统一编译或构建，不为每个改动单独启动任务。

## 编译与验证矩阵

- **编译**：只检查代码和运行相关测试，不打包、不签名、不更新下载页。Android 生产代码可用 `./gradlew :app:compileReleaseKotlin --max-workers=2 --no-parallel`，单模块验证选相应模块任务。Rust 按需用 `cargo xtask rust-validate`，涉及 Android 原生代码再加 `--ndk "$ANDROID_NDK_HOME"`。
- **CI 验证**：手动运行 [CI Verification](../.github/workflows/ci-verify.yml)。只编译选 `release-compile`，需要回归选 `normal`，其他按工作流选择。静态检查、编译、真机结果分开记录。

## ARM64 APK 构建

1. 固定并记录 `main` 的完整提交、干净工作区和 `version.json` 的版本号。正式构建保留 Git 历史供应用内更新记录使用。
2. Linux x86_64 宿主使用 JDK 21、Gradle Wrapper、SDK 36 和 37.1、Build Tools 36.0.0、NDK 28.2.13676358、仓库锁定 Rust、Python ≥3.12、Git 和 make。设置 `ANDROID_HOME`，复用已校验、与当前锁匹配的 Rust JNI 和原生执行器，不例行清缓存或重编；原生输入也可从[原生组件工作流](../.github/workflows/native-executors.yml)恢复。
3. 私有交付用以下命令。路径均为绝对路径；缺少匹配缓存时才准备原生输入。

```bash
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"

# 仅在缺少对应的已校验产物时执行相应命令。
rustup target add aarch64-linux-android
cargo xtask rust-android --component core --out-dir "$RUST_JNI_DIR"
cargo xtask native-executors build --component all --proot-dir "$PROOT_DIR"

cargo xtask apk --mode release-fast \
  --rust-jni-dir "$RUST_JNI_DIR" --proot-dir "$PROOT_DIR" \
  --max-workers=2 --no-parallel --output-name Agclio-arm64-signed-fast.apk
```

| 模式 | 用途 |
| --- | --- |
| `release-fast` / CI `signed-fast` | 私有覆盖安装：`ai.antigcn`，原正式签名，不开 R8。 |
| `release` / CI `signed-release` | 正式发布候选：同包名、开启 R8，保留 mapping 和原生审计产物；独立宿主加 `--audit-ndk "$ANDROID_NDK_HOME"`。 |
| `debug` / `isolated-preview` | 独立测试：`ai.antidev` / `ai.antexec`，不覆盖正式包。 |

`xtask` 校验原生输入、包名、版本和 ARM64；签名包再验签和检查 16 KB 对齐。通过后把 APK 和 `SHA256SUMS` 写入 `output/`。私有交付前核对提交、版本、证书和实际下载的 SHA-256；覆盖安装须另做真机验收。Linux 服务器和运行环境独立构建，不随 APK 更新。

## 构建签名

独立宿主从仓库外私有位置读取 `ANTIGEM_KEYSTORE` 和私有口令配置；Actions 使用现有 Secrets。变量和证书基准见 [签名配置](SIGNING.md)。签名前后必须匹配 [当前证书 SHA-256](../.github/release/antigem-cn-cert.sha256)，不匹配就停，不临时生成密钥，不改包名。

以后换签名另行处理：经确认后同步更换私有签名配置和仓库证书基准。若仍需覆盖安装，须先确认构建链支持 [Android 签名轮换](https://developer.android.com/tools/apksigner) 并真机验证从旧 APK 升级；只换新密钥不保证能覆盖安装。

## CI 与正式发布

也可手动运行 [Android ARM64 APK Build & Release](../.github/workflows/android-apk.yml) 并固定来源提交。通常保持 `publish=false`；明确批准公开发布后才使用 `signed-release` 和 `publish=true`。版本更新按 `version.json`，公开发布记录与实际构建提交对应。
