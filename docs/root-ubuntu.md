# Root Ubuntu 本机终端

在已 Root 的设备上，从本机 Linux 引导或已有 Linux 环境页主动点「Root Ubuntu」。它随 Agclio ARM64 APK 一起安装；设备已有 Root 管理器可能会提示授权 Agclio。没有第二个 APK、App 授权清单或 App 内额外配置。查看选项不会探测或申请 Root。Root Ubuntu 不改变当前普通 Linux 环境，也不注册为 Agent 执行器。

Root 管理器按应用身份管理权限；App 只为主动打开的终端调用 APK 内固定的环境检查、镜像安装和启动操作，不提供可接收任意命令的特权入口。驱动按固定 SHA-256 校验 Canonical Ubuntu Base 24.04.5 ARM64 镜像。它在私有挂载及进程空间运行终端，并在执行来宾 shell 前降权。不挂载宿主项目、应用数据或其他应用目录。

普通 Ubuntu、Debian、Alpine、Fedora、Rocky、Termux 和 PRoot/Crest/Burrow 不受影响。Root Ubuntu 不可用或授权被拒绝时不会自动切换环境。关闭终端只核对本次进程和退出回执，不接管其他会话。进程重建不自动申请 Root；用户再次打开时，原生卷锁阻止重复启动，不会因为旧 UI 状态永久锁定。

Android ARM64 真机验收应覆盖授权与拒绝、首次安装、输入及调整尺寸、退出清理和再次进入。源码检查或宿主 PTY 测试不能代替上述验收。
