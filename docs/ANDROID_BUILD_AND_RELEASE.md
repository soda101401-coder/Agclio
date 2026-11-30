# AntiGem CN Android 17 / ARM64 构建与发布

本流程适用于 `ai.antigcn` 正式 APK。版本、标签和更新说明均来自待发布提交的 `version.json`。APK 发布和 Termux 运行环境发布分别使用 `version.json` 与 `runtime.json`。

参考：[Google Docs 构建发布流程](https://docs.google.com/document/d/1-AAZEOPT-K3UwOGrKVvrwU7uOBsxetcSneo9zuvzMxU/edit)。

## 冻结发布提交

从最新 `zh-cn` 准备发布提交。先确认本次代码已提交、工作区干净，再更新 `version.json`。增加 `version_code`，按发版计划填写 `version_name` 和 `changelog`，并使用新的 `v<version_name>-zh-cn.<revision>` 标签。构建、验收和标签使用同一提交。正式 APK 附件可下载之后才更新 `zh-cn` 的在线清单。

## 构建与验收

按 [构建环境](build-zh-cn.md) 安装 JDK、SDK、NDK、Rust 和 PRoot 源码构建工具，初始化 `termux-am`。按 [签名约定](SIGNING.md) 注入密钥文件路径和口令。构建前使用签名约定中的仓库基准核对 keystore 证书。Termux 主机可用已有 `adev` 容器，容器内需能访问源码、工具链和签名文件；请按机器可用内存调整 Gradle 堆大小。

```bash
./gradlew :app:assembleRelease -Pabi=arm64
APK=app/build/outputs/apk/release/antiGem-release.apk
test -s "$APK"
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --verbose --print-certs "$APK"
"$ANDROID_HOME/build-tools/36.0.0/aapt2" dump badging "$APK"
```

正式 ARM64 构建须通过 enhanced PRoot 来源与实际 APK 校验、Rust Runtime/Bridge/Cloud 和 Crest 输入检查、无本地 Go Bridge 资产检查；保留 PRoot 对应源码归档。本轮仍待 Go 退役与 Cloud 锁文件收口。核对 APK 包名为 `ai.antigcn`，ABI 仅为 `arm64-v8a`，版本与发布提交一致，签名证书 SHA-256 与正式版基准一致。以 Android 17/ARM64 验证首次安装、原地升级，以及已有 Termux 和 Paseo 数据的保留。清理构建临时资产及临时密钥副本。

## 发布到 GitHub

每个版本选择一个发布入口。

- **CI 发布。** 将已冻结的提交推送到 `release/zh-cn-*` 候选分支，在该候选分支手动运行 `Publish zh-CN ARM64 APK`。工作流检查候选提交包含最新 `zh-cn` 且版本码已增加，构建验签，创建草稿并核对提交 SHA 和 APK 附件，再公开 Release。
- **手工发布。** 从待发布提交读取标签、版本和更新说明。将验签通过的 APK 命名为 `AntiGem-v<version_name>-zh-CN-arm64.apk`。确认远端标签与 Release 尚未使用，然后创建标签并推送。用 `gh release create --verify-tag --draft` 上传已验收的 APK，发布说明写明 `versionCode: <version_code>`。核对标签、附件名、大小及摘要后，用 `gh release edit <tag> --draft=false --latest` 公开 Release。

公开后确认 APK 下载地址可访问，再将同一候选提交快进推送到 `zh-cn`。如果推送被拒绝，保留原有标签和附件并核对分支差异。构建、验签或草稿验收失败时，在线清单继续指向已有版本。已公开版本使用新版本码和新标签发布修复。
