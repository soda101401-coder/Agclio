# Agclio Android 17 / ARM64 构建与发布

本流程适用于 `ai.antigcn` 正式 APK。版本、标签和更新说明均来自待发布提交的 `version.json`。APK 发布和 Termux 运行环境发布分别使用 `version.json` 与 `runtime.json`。

## 冻结发布提交

从最新 `main` 准备发布提交。先确认本次代码已提交、工作区干净，再更新 `version.json`。增加 `version_code`，按发版计划填写 `version_name` 和 `changelog`，并使用新的 `v<version_name>-zh-cn.<revision>` 标签。构建、验收和标签使用同一提交。正式 APK 附件可下载之后才更新 `main` 的在线清单。

## 构建与验收

手动运行 `Publish Agclio ARM64 APK`。默认上传 `agclio-signed-arm64`，内含正式签名 APK、SHA-256、版本和提交信息、R8 mapping、原生库清单及 PRoot 对应源码。Rust Runtime 与 Local Bridge、Codex Cloud、Crest 和 PRoot 分阶段构建。Gradle 使用仓库 Wrapper，Release 测试报告单独保留。签名配置从现有 Actions Secrets 读取，证书基准见 [签名约定](SIGNING.md)。

Termux 离线环境按 `runtime.json` 独立交付。构建 APK 仍须初始化并编译 `termux-am` 子模块。

正式 ARM64 构建须通过 enhanced PRoot 来源与实际 APK 校验、Rust Runtime/Bridge/Cloud 和 Crest 输入检查、无本地 Go Bridge 资产检查；保留 PRoot 对应源码归档。核对 APK 包名为 `ai.antigcn`，ABI 仅为 `arm64-v8a`，版本与发布提交一致，签名证书 SHA-256 与正式版基准一致。以 Android 17/ARM64 验证首次安装、原地升级，以及已有 Termux 和 Paseo 数据的保留。清理构建临时资产及临时密钥副本。

## 发布到 GitHub

每个版本选择一个发布入口。

- **CI 发布。** 将已冻结的提交推送到 `release/zh-cn-*` 候选分支，在该候选分支手动运行 `Publish Agclio ARM64 APK` 并显式启用 `publish`。工作流检查候选提交包含最新 `main` 且版本码已增加，构建验签，创建草稿并核对提交 SHA 和 APK 附件，再公开 Release。
- **手工发布。** 从待发布提交读取标签、版本和更新说明。将验签通过的 APK 命名为 `AntiGem-v<version_name>-zh-CN-arm64.apk`。确认远端标签与 Release 尚未使用，然后创建标签并推送。用 `gh release create --verify-tag --draft` 上传已验收的 APK，发布说明写明 `versionCode: <version_code>`。核对标签、附件名、大小及摘要后，用 `gh release edit <tag> --draft=false --latest` 公开 Release。

公开后确认 APK 下载地址可访问，再将同一候选提交快进推送到 `main`。如果推送被拒绝，保留原有标签和附件并核对分支差异。构建、验签或草稿验收失败时，在线清单继续指向已有版本。已公开版本使用新版本码和新标签发布修复。
