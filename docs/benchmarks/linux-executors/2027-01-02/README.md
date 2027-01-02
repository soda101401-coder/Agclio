# 2027-01-02 · Crest 本地验收快照

通过 Agclio 当前本地执行工具运行统一验收脚本的 `core` 档。来宾报告为 Ubuntu 26.04.1 LTS、Linux 6.1.0-crest、aarch64、4096 字节页。Git 2.53.0、Node v26.15.1、Python 3.12.16、dpkg 1.23.7。原始 JSON 保留 `crest` 标签，`executor_verified` 和 `mounts_verified` 均为 `false`。本次缺少 APP 宿主执行收据。

| 运行 | 单调时钟整轮耗时（ms） | 退出码 | 通过 | 失败 | 缺失 | 跳过 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| [第一轮，初始冷态未核实](crest-core-first.json) | 13,578.8 | 0 | 13 | 0 | 31 | 8 |
| [第二轮，同环境复跑](crest-core-second.json) | 14,711.4 | 0 | 13 | 0 | 31 | 8 |

两轮使用原版 `guest-executor-suite.sh --executor crest --profile core --json-out <文件>`，采用空白临时 HOME 和工作目录，`umask 022`。PATH 保留本地 Node、Python、`/usr/sbin` 和 `/usr/bin`。DNS 测试未启用，五个第三方 CLI 的版本和帮助探测均因本次 PATH 设置而记作 `missing`。`cc`、pnpm 等工具在该环境中缺失。挂载测试缺少专用挂载目录，按套件原始状态记录。

Git 本地提交和克隆、Node 子进程双向通信、硬链接、PTY 中断、deb 打包和解包、临时根目录安装、APT 离线模拟均通过。预跑的临时根目录安装因 PATH 缺少 `ldconfig` 和 `start-stop-daemon` 失败，补入 `/usr/sbin` 后连续两轮通过。

此镜像的 uutils `date +%s%3N` 返回了 19 位数字。脚本将其作为毫秒使用，原始 `benchmarks` 中出现负数及数量级异常。两份 JSON 保留原始读数，基准指标不可用于速度排名。表内整轮耗时来自外层 Python 单调时钟。APP 冷启动、热复用、模型首字和 Token 速度均无实测值。

后续执行器应在可验证的实际运行环境中逐个复跑，保持镜像、工具版本、工作区类型、用例输入和脚本一致，分别记录真实冷启动与第二次热启动。旧版基准和退役 PRoot 需要已有原件。
