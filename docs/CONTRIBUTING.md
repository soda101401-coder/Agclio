# 参与开发

本文件补充 [AGENTS.md](../AGENTS.md) 中未展开的操作细节：环境要求、提交规范、验证矩阵与发布流程。规则冲突时以 AGENTS.md 为准。

## 1. 基线与分支

- 共同开发基线是 `origin/main`（`https://github.com/soda101401-coder/Agclio`）。开发、提交、推送都直接作用于 `main`，正常快进推送。
- 不自行创建任务分支、验证分支或临时整合分支。并行任务按文件与模块分工，提交前先同步远端，遇到重叠修改先协调。
- 合并、强制推送、重置、删除未整合分支须获得专项授权。

## 2. 环境要求

构建与完整编译验证在 GitHub Actions 执行；手机只用于安装和真机验收，不要求安装工具链。

| 组件 | 版本 |
|---|---|
| JDK | 21（Temurin） |
| Android SDK Platform | `android-36`、`android-37.1` |
| Build Tools | `36.0.0` |
| NDK | `28.2.13676358` |
| Rust | `1.99.1`（根目录 `rust-toolchain.toml` 固定） |
| Python | ≥ 3.12 |
| 其他 | Git、make、必要 Linux 工具 |

初始化子模块（`termux-am` 为构建必需）：

```sh
git clone https://github.com/soda101401-coder/Agclio.git
cd Agclio
git submodule update --init --depth 1 termux-am
```

## 3. 提交规范

提交信息使用 `<类型>(<范围>): <说明>`，类型取以下集合（与现有历史一致）：

| 类型 | 用途 |
|---|---|
| `feat` | 新功能 |
| `fix` | 缺陷修复 |
| `refactor` | 不改变行为的重构 |
| `perf` | 性能优化 |
| `ui` | 交互与视觉调整 |
| `polish` | 细节打磨 |
| `docs` | 文档 |
| `chore` | 构建、依赖、杂项 |
| `style` | 格式调整 |

- 范围写模块或功能域，例如 `feat(dsh):`、`fix(linux):`、`polish(ui,live-update):`。
- 一个提交只做一件事；说明用中文或英文均可，正文写清验证结果。
- 提交前核对 `git status`，不要把临时脚本、构建产物、签名材料带入。

## 4. 验证矩阵

按改动范围选择最小充分验证。静态检查不等于最终验收，未验证项要在交付说明中列出。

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

云端验证直接使用共同分支的指定提交，不另建验证分支。

## 5. 版本与发布

- `version.json` 的 `version_code` 单调递增，`release_tag` 与 `v<version_name>-zh-cn.<序号>` 格式对应；应用内更新读取该文件的 changelog。
- 正式发布走 `Android ARM64 APK Build & Release`（`.github/workflows/android-apk.yml`），需填写发布开关；标签重复会被拒绝。
- 低频原生组件（PRoot、Crest、Burrow、Termux JNI）由 `Native Executors & Rust JNI`（`.github/workflows/native-executors.yml`）构建并按指纹锁定；Linux 服务器产物由 `.github/workflows/linux-server.yml` 独立构建，不复用 Android ELF。
- APK 必须使用同一签名密钥以保证原地升级，密钥保存在仓库外，规则见 [SIGNING.md](SIGNING.md)。
- 正式发布须获得用户授权，并通过实际构建、签名与功能回归验证。

## 6. 文档约定

- 结构、模块或链路变化时同步更新 [ARCHITECTURE.md](ARCHITECTURE.md)。
- 用户可见行为变化时同步更新 `user_docs/` 对应章节。
- UI 迁移遵循 [ui-design-system-v1.md](ui-design-system-v1.md)。
