# Agclio 通用构建与发布规范

> 适用仓库：`Soda14615/Agclio`（[Agclio](file:///data/user/0/ai.antigem/files/home/projects/Agclio)）
> 说明：本规范基于当前模块化多工程架构与 GitHub Actions 流程整理，适用于所有后续版本迭代；**不包含任何明文密码或私钥内容**。

---

## 一、应用身份与构建目标

| 项 | 正式版（Release） | 调试版（Debug） |
| :--- | :--- | :--- |
| **applicationId** | `ai.antigcn` | `ai.antidev` |
| **应用显示名** | `Agclio` | `Agclio Dev` |
| **目标架构（ABI）** | 仅 `arm64-v8a` | 仅 `arm64-v8a` |
| **minSdk / targetSdk** | `37` / `28` | `37` / `28` |
| **版本来源** | 根目录 `version.json`（`version_name` / `version_code` / `release_tag`） | 同左 |

---

## 二、统一签名规范

所有 Release 构建（外部本机、CI）必须使用同一发布证书，否则无法平滑覆盖安装：

- **证书别名（alias）**：`antigem`
- **证书 SHA-256 指纹**：`99c6f40cac253e0304bd06516e96a65416959ba6ee18b16464b666f69e0c7f91`（与 [.github/release/antigem-cn-cert.sha256](file:///data/user/0/ai.antigem/files/home/projects/Agclio/.github/release/antigem-cn-cert.sha256) 一致）
- **APK 签名方案**：v2 签名（v1 关闭）
- **密钥来源**：
  - 本地外部构建：从本地安全存档恢复 `antigem.jks`，并通过环境变量传入：
    - `ANTIGEM_KEYSTORE`
    - `RELEASE_KEYSTORE_PASSWORD`
    - `RELEASE_KEY_PASSWORD`（与 storepass 相同）
    - `RELEASE_KEY_ALIAS=antigem`
  - GitHub Actions 构建：在仓库 Settings → Secrets and variables → Actions 中配置：
    - Secret: `RELEASE_KEYSTORE_BASE64`
    - Secret: `RELEASE_KEYSTORE_PASSWORD`
    - Variable / Secret: `RELEASE_KEY_ALIAS`（默认 `antigem`）

---

## 三、构建环境依赖

> 注意：手机端内置终端环境未安装 Android SDK，不可直接在手机本地出包，需在**外部构建机**或 **GitHub Actions** 中执行。

1. **JDK**：Java 21（Temurin 21）
2. **Rust / Android NDK**：使用仓库锁定的 Rust 工具链及 NDK 构建 ARM64 Runtime Core 和 Local Bridge。APK 不构建、打包或启动 Go Bridge；仅旧远程 Linux 服务仍需按 [远程服务部署指南](remote-server.md) 独立构建 Go。
3. **Submodule**：必须拉取 `termux-am`（`git submodule update --init --depth 1 termux-am`）
4. **Android SDK 组件**：
   - `platforms;android-36`
   - `platforms;android-37.1`
   - `build-tools;36.0.0`

---

## 四、通用构建命令

### 1. Debug 构建与单元测试（无需签名密钥）

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

产物路径：`app/build/outputs/apk/debug/antiGem-debug.apk`（包名 `ai.antidev`）。

### 2. Release 构建（外部标准命令）

```bash
./gradlew :app:assembleRelease \
  -Pabi=arm64 -Pantigem.arm64Only=true \
  --no-daemon --no-parallel --no-configuration-cache --console=plain
```

> 若在 8 GB 以下低内存容器构建，追加：
> `-Dorg.gradle.jvmargs="-Xmx3584m -XX:MaxMetaspaceSize=640m -Dfile.encoding=UTF-8" -Pkotlin.compiler.execution.strategy=in-process`

产物路径：`app/build/outputs/apk/release/antiGem-release.apk`（包名 `ai.antigcn`）。

---

## 五、GitHub Actions 云端流程

仓库内现有两套工作流：

1. **调试构建与单测**：[.github/workflows/build-zh-cn-apk.yml](file:///data/user/0/ai.antigem/files/home/projects/Agclio/.github/workflows/build-zh-cn-apk.yml)
   - 手动触发（`workflow_dispatch`），构建 `antiGem-debug.apk` 并运行 `:app:testDebugUnitTest`。
   - 无需配置签名 Secrets 即可使用。
2. **正式发版**：[.github/workflows/release.yml](file:///data/user/0/ai.antigem/files/home/projects/Agclio/.github/workflows/release.yml)
   - 构建签名 APK、校验 `antigem-cn-cert.sha256`、`aapt2` 检查包名/版本号/ABI，并创建 Release。
   - **新仓库迁移待办**：当前 `release.yml` 仍检查 `refs/heads/release/zh-cn-*` 与 `origin/zh-cn`；在 `Agclio` 首次正式发版前需配置好 Secrets，并将工作流中的基线分支校验适配为 `main`。

---

## 六、发版前检查与验签清单

1. **更新 `version.json` 并先提交**：
   - `version_code` 严格递增（当前 `164`）
   - `release_tag` 格式：`v<version_name>-zh-cn.<N>`
   - 更新 `changelog`
2. **执行构建与验签**：

```bash
# 1. 验证签名指纹（必须为 99c6f40cac253e0304bd06516e96a65416959ba6ee18b16464b666f69e0c7f91）
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --print-certs <apk路径> | grep SHA-256

# 2. 验证包名、版本号与 ABI
"$ANDROID_HOME/build-tools/36.0.0/aapt2" dump badging <apk路径> | grep -E "^package|native-code"
```

3. **先发 Release，再同步主干 `version.json`**，确保客户端检查更新时不会拉取到旧版同名资产。
4. **注意仓库指向**：`LocalEnvironmentManager.kt` 等处仍引用原仓库资源地址（`Soda14615/antigem`）用于运行时清单，后续切换自更新与运行时通道时需一并核对。
