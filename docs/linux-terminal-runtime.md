# 可选 Linux 终端环境

在本地 ARM64 终端的标签菜单选择 Ubuntu 24.04 LTS 或 Debian 13。
首次使用由现有 Termux 宿主的 PRoot-Distro 下载、校验及安装官方 ARM64 OCI 镜像，随后打开交互 Shell。
镜像固定到单架构 SHA-256 摘要；不自行构建、不在仓库托管 rootfs，不在来宾安装 Node、Python、Git 或 Agent CLI。
宿主若缺少支持 OCI 摘要的 PRoot-Distro 5.10.1+，仅按需安装该执行依赖及其必要依赖。
后续同一入口复用原有容器，不自动重置；同一发行版仅有一个活动标签。

Ubuntu 与 Debian 的用户空间独立于现有 Termux。PRoot 不提供强安全隔离，--isolated 仅用于减少默认宿主绑定。
当前入口只用于本地终端，不切换全局 RuntimeEnvironment、不修改 Go/Rust 后端或 Agent 账号/会话绑定。
还需真机确认：Termux 重定位后的官方 pkg 安装、PRoot-Distro 版本及 Android 17 ptrace/SELinux 兼容性、下载和解压、Shell/apt、退出清理，以及断点失败后的再次进入。
后续再将已验证的 Linux 运行时能力纳入全局 Agent RuntimeEnvironment。

来源：
- https://github.com/termux/proot-distro
- https://github.com/docker-library/repo-info/blob/master/repos/ubuntu/remote/24.04.md
- https://github.com/docker-library/repo-info/blob/master/repos/debian/remote/13-slim.md
