# <img src="src/main/resources/icons/launcher.svg" width="32" alt=""> VIctory Launcher

VIctory Launcher 是一款 Windows x64 便携启动器，支持通过 [VODKA](https://git.gtahub.st/skuza/vodka/releases) 或 [LarpCity](https://git.larpcity.xyz/larpcity/larp/releases) 启动 Xbox 版《GTA VI》。切换转译器时，可以沿用同一份游戏文件和存档。

**[下载最新便携版](https://github.com/zhaibingye/VIctory-AISpeede-Launcher/releases/latest)** · [新手指南](docs/getting-started.md) · [按键教程](docs/controls/README.md) · [作者的 B 站主页](https://space.bilibili.com/76477241) · [QQ 群 704480363](https://qm.qq.com/q/32a3v9eKHY)

![启动页，选择本地版本并打开 VODKA 官方界面](docs/launcher-home.png)

**v3.2.1 完整包**　内置 VODKA v0.9.2、LarpCity v1.4-rc.3（测试版）的 NVIDIA、AMD、Intel Arc 三种显卡包、配套组件和解压工具。安装转译器和组件无需联网。LarpCity 仍从 VIctory 选择 XSS 或 XSX 启动。可以原位更新，也可先退出程序再将新版同名目录覆盖到旧版，保留原配置、存档和已装版本。

> **升级后首次启动游戏前**，请在「数据管理 → 历史存档」将重要的旧备份转为手动备份或导出。旧版备份未区分类型，会与自动备份一起保留最近 3 份。

## 主要功能

- **[原地解压](docs/getting-started.md#原地解压)**　游戏装得下，压缩包和游戏却放不下时，可以到「工具」先分析空间。确认后会逐步删除原压缩包，重要资料请另留副本。[工具页](docs/launcher-tools.png) · [空间分析示例](docs/launcher-space.png)

- **NVIDIA Shader Heap**　LarpCity 的 NVIDIA 包每次启动前按专用显存检查驱动设置，低于 11000 MiB 设为 1024 MiB，其余设为 2048 MiB。会覆盖自定义值，并对共用配置的版本持续生效。值相同免授权，无法读取显存或拒绝授权时继续启动。
- **切换转译器**　VODKA 在官方界面调整设置并点 Play。LarpCity 按显卡自动推荐 NVIDIA、AMD 或 Intel Arc 包，也可手选版本和 XSS、XSX 入口。多个版本独立安装，共用当前档案。
- **下载与更新**　游戏本体和主程序可分开下载，已有本体时只需补主程序。也可在下载列表安装转译器、更新启动器。
- **管理存档**　启动前和退出后自动备份有变化的进度，重装后自动修复存档联接。「历史存档」支持恢复、命名、导出和删除。新版首次启动时可从最近的低版本继承着色器和管线缓存。
- **离线教程**　搜索键鼠、Xbox 和 PlayStation 手柄操作。进游戏前点「浏览器阅读」，启动器退出后还能离线查阅。

## 快速开始

1. 在[发行页](https://github.com/zhaibingye/VIctory-AISpeede-Launcher/releases/latest)下载文件名以 `-windows-x64.zip` 结尾的便携包，完整解压到可写的本地 NTFS 目录，双击 `VIctoryLauncher.exe`。包内不含游戏。
2. 选择 VODKA 或 LarpCity。在「下载 → 下载列表」选择「离线安装」，或导入完整解压的 `vodka-win64.zip` 或 LarpCity Windows FULL 包中的 `Larp` 文件夹。
3. 已有游戏时，在「游戏文件位置」选择 `game_scarlett_master.exe` 或所在目录。如果要沿用旧进度，先到「数据管理」[导入存档](docs/getting-started.md#带入旧存档)。
4. 首次点击启动可查看对应按键教程，也可跳过。点「打开 VODKA」。D3D12 缺失时自动补齐，WebView2 缺失时先征得同意。官方窗口打开后 VIctory 退出，按需设置并点 Play。先正常退出游戏，再关 VODKA。使用 LarpCity 时点「启动游戏」。

> **删除启动器目录前，请先把存档导出到其他位置。** 存档和自动备份都保存在启动器目录内。

## 界面预览

| 下载游戏和转译器 | 存档管理与[历史存档](docs/launcher-history.png) |
| :---: | :---: |
| [![下载列表中的 VODKA 版本选择和启动器更新](docs/launcher-downloads.png)](docs/launcher-downloads.png) | [![数据管理中的统一存档和自动备份](docs/launcher-data.png)](docs/launcher-data.png) |
| **新手指南** | **键鼠与手柄按键对照** |
| [![按使用场景浏览启动器新手指南](docs/launcher-guide.png)](docs/launcher-guide.png) | [![对照 Xbox、PlayStation 和两款转译器的默认键位](docs/launcher-controls.png)](docs/launcher-controls.png) |

## 下载说明

启动器更新默认使用 gh-proxy EdgeOne，也可选自建网盘或 GitHub 官方。单条线路自动重试最多 3 次，手动切换会删除旧进度。转译器更新直接使用各自的官方发布站。下载不比对远端 SHA-256。游戏下载使用 P2P，下载期间也会上传，其他节点可见你的 IP。请仅下载和分享你有权使用及分发的内容。

[常见问题](docs/getting-started.md#常见问题) · [下载、存档与更新说明](docs/launcher-reference.md) · [转译器适配](docs/multi-translator.md) · [从源码构建](docs/launcher-reference.md#从源码构建)

<details>
<summary>自愿支持作者</summary>

所有功能均可免费使用。以下收款码仅用于自愿支持原作者烨染霜华，不在启动器代码的 GPL 授权范围内。

| 支付宝 | 微信 |
| :---: | :---: |
| <img src="src/main/resources/donate/zfb.jpg" width="210" alt="烨染霜华的支付宝收款码"> | <img src="src/main/resources/donate/wx.png" width="210" alt="烨染霜华的微信收款码"> |

</details>

## 许可与署名

Copyright © **烨染霜华**。启动器原创代码采用 **GPL-3.0-only**，见 [LICENSE](LICENSE) 和 [NOTICE.txt](NOTICE.txt)。再分发时保留原作者署名及版权声明，修改版须注明修改和日期。转译器、Java 运行环境及其他第三方组件遵循各自许可，详见[第三方声明及对应源码说明](third-party-notices/README.txt)。
