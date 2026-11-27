# Agclio Linux 基础运行环境

本目录只负责 ARM64 Linux 用户空间构建，不负责 Android 进程启动、APK、Go/Rust 内核、CLI 或用户数据。

- Ubuntu 24.04 LTS / Debian 13 slim，使用官方 ARM64 镜像并锁定具体平台 manifest digest。
- 不执行容器，不运行 apt install，不预装 Node、Python、Git、Agent CLI 或额外开发工具。基础发行版自带的系统包和版权说明保留。
- 在具备 Docker、Python 3.11+、Git 的 Linux 构建机运行：

```bash
python3 -m unittest discover -s runtime/linux -p 'test_*.py'
python3 runtime/linux/build_rootfs.py --output /tmp/agclio-rootfs
(cd /tmp/agclio-rootfs && sha256sum -c SHA256SUMS)
```

输出两个 tar.gz、各自的软件包清单、候选清单和 SHA256SUMS。CI 构建结果仅为私有候选产物，不会自动发布 GitHub Release。

## Android 接入边界

现有 Termux ZIP 和 runtime.json 保持原样，避免破坏现有安装升级路径。Linux 候选清单不是现有 Termux 清单的替代品，也不含尚未发布的下载链接。正式下载目录须在实际发布、设备测试及校验后加入。

后续在 core-runtime 的 RuntimeEnvironment 下新增通用 glibc PRoot 适配器，以发行版和实例 ID 区分环境；终端和设置共用环境目录。无需 Root 的 PRoot 和现有需 Root 的 Chroot 是两种不同执行方式。安装时保留文件模式、符号链接及硬链接语义，校验归档路径、限制解压资源、拒绝危险特殊文件及宿主路径越界，暂存安装成功后原子切换；独立管理 home、工作区和凭据。宿主提供 /dev、/proc、DNS 等必要映射，按实际设备验证。不得把 PRoot 当成安全沙箱。

只有实际 Android ARM64 真机测试通过（Shell、apt、PTY、stdio、停止及回收、环境切换和数据保留）才启用运行入口。Node、Python、Git 和 Agent CLI 的安装另行设计。
