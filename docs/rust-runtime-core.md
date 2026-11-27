# Agclio Rust 执行内核

第一阶段覆盖 ARM64 Android 上的新建 Termux stdio 进程。设置中的 Go 选项保留现有执行路径。Rust 选项由 ARM64 预览 APK 提供，设置页先检查握手和空请求退出，再保存选择。已启动的 ACP 和浏览器扩展进程保留原执行句柄。一个 stdio 请求只启动一个后端，失败由调用方报告。

| 能力 | 现有 Go 路径 | Rust 第一阶段 |
| --- | --- | --- |
| Termux ACP 与浏览器扩展 stdio | 现有 Termux 启动器 | Rust 监督进程，复用现有路径和配置解析 |
| Go Bridge、Paseo、终端、远程与 Ubuntu chroot | 各自的现有入口 | 由各自入口处理 |
| Bionic 与 glibc | 使用现有兼容路径 | 支持 Bionic，检测到需要现有 glibc loader 时提示切回 Go |
| Agent 协议、会话与配置 | 现有实现 | stdio 字节透传，由现有 Agent 适配层处理 |

## 进程与协议

Android 从安装目录执行内核，每个任务有独立的监督进程和匿名管道。控制进程以空环境启动。协议 v1 校验宿主 PID 和随机握手挑战，随后读取一个四字节大端长度加 UTF-8 JSON 请求（上限 256 KiB），内容为 argv 和显式环境变量。CLI 获得原始 stdin、stdout、stderr，工作目录由 RuntimeEnvironment 指定。健康探测使用同一握手，随后关闭 stdin，等待正常退出。

监督器使用专属进程组，在取消、宿主死亡或 CLI 退出时发送组信号并回收直接子进程。直接 CLI 还注册了 Linux 父进程死亡信号。主动变更进程组的后代与监督器被强杀时的间接后代需要后续机制。控制进程和 CLI 使用同一应用 UID，文件访问受 Android 应用权限及 SELinux 约束。此阶段未验证 APK 进程域的设备行为，也未提供工具级隔离、PTY、Socket、会话恢复或 glibc 执行。

## 构建与验证

内核源码版本由 Cargo 管理，控制协议单独版本化。第一阶段通过 APK 安装到签名保护的 nativeLibraryDir。Termux 环境和 Agent CLI 继续各自更新。预览 CI 使用 Rust 1.92.0 和 NDK 28.2.13676358，验证 AArch64 Android PIE、16 KB PT_LOAD 对齐，以及 APK 中的内核字节与原产物一致。APK 使用安装时 native library 解包。现有正式发版流程与正式安装包需要独立验收。

外部构建环境可运行以下命令。Android 打包仍沿用项目的 JDK、SDK 和签名约定。

```sh
cargo build --locked --manifest-path native/runtime-core/Cargo.toml
python3 native/runtime-core/smoke.py native/runtime-core/target/debug/agclio-runtime-core
bash native/runtime-core/build-android.sh "$RUNNER_TEMP/agclio-rust-jni"
./gradlew :app:assembleDebug -PrustRuntimeJniDir="$RUNNER_TEMP/agclio-rust-jni"
```

设备验收需要验证安装后的 APK 进程可以执行内核，Go 与 Rust 两个选择可运行同一个 Termux ACP CLI，切换期间已有会话可继续并能取消，以及真实 16 KB 页设备的加载和运行。Shell 中的 Bionic 测试覆盖内核进程和管道，APK 设备验收另行记录。
