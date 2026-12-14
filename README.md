# <img src="src/main/resources/icons/launcher.svg" width="32" alt=""> VIctory Launcher

VIctory Launcher 是一款 Windows x64 便携启动器，支持通过 [VODKA](https://github.com/skuza-oss/vodka) 或 [LarpCity](https://github.com/larpcity/larp) 启动 Xbox 版《GTA VI》。切换转译器时，可以沿用同一份游戏文件和存档。

**[下载最新便携版](https://github.com/zhaibingye/VIctory-AISpeede-Launcher/releases/latest)** · [新手指南](docs/getting-started.md) · [按键教程](docs/controls/README.md) · [作者的 B 站主页](https://space.bilibili.com/76477241) · [QQ 群 704480363](https://qm.qq.com/q/32a3v9eKHY)

![启动页，选择本地版本并打开 VODKA 官方界面](docs/launcher-home.png)

**[v2.3.0 更新说明](https://github.com/zhaibingye/VIctory-AISpeede-Launcher/releases/tag/v2.3.0)**　VODKA 已替代 Darner。升级前请先导出存档。需要继续使用 Darner 时，请保留旧版目录，将新版解压到其他位置。首次切换转译器建议先用测试档确认读写。

## 主要功能

- **NVIDIA Shader Heap**　LarpCity 的 NVIDIA 包每次启动前按专用显存检查驱动设置，低于 11000 MiB 设为 1024 MiB，其余设为 2048 MiB。会覆盖自定义值，并对共用配置的版本持续生效。值相同免授权，无法读取显存或拒绝授权时继续启动。
- **切换转译器**　VODKA 在官方界面调整设置并点 Play。LarpCity 按显卡自动推荐 NVIDIA、AMD 或 Intel Arc 包，也可手选版本和 XSS、XSX 入口。多个版本独立安装，共用当前档案。
- **下载与更新**　游戏本体和主程序可分开下载，已有本体时只需补主程序。也可在下载列表安装转译器、更新启动器。
- **管理存档**　启动前自动备份有变化的进度，支持导入、导出和恢复。新版首次启动时可从最近的低版本继承着色器和管线缓存。各版本独立保存、单独清理。
- **离线教程**　搜索键鼠、Xbox 和 PlayStation 手柄操作。进游戏前点「浏览器阅读」，启动器退出后还能离线查阅。

## 快速开始

1. 在[发行页](https://github.com/zhaibingye/VIctory-AISpeede-Launcher/releases/latest)下载文件名以 `-windows-x64.zip` 结尾的便携包，完整解压到可写的本地 NTFS 目录，双击 `VIctoryLauncher.exe`。包内不含游戏和转译器。
2. 选择 VODKA 或 LarpCity。在「下载 → 下载列表」选版本，或导入完整解压的 `vodka-win64.zip` 或 LarpCity Windows FULL 包中的 `Larp` 文件夹。
3. 已有游戏时，在「游戏文件位置」选择 `game_scarlett_master.exe` 或所在目录。如果要沿用旧进度，先到「数据管理」[导入存档](docs/getting-started.md#带入旧存档)。
4. 点「打开 VODKA」。D3D12 缺失时自动补齐，WebView2 缺失时先征得同意。官方窗口打开后 VIctory 退出，按需设置并点 Play。先正常退出游戏，再关 VODKA。使用 LarpCity 时点「启动游戏」。

> **删除启动器目录前，请先把存档导出到其他位置。** 存档和自动备份都保存在启动器目录内。

## 界面预览

| 下载游戏和转译器 | 备份存档和清理缓存 |
| :---: | :---: |
| [![下载列表中的 VODKA 版本选择和启动器更新](docs/launcher-downloads.png)](docs/launcher-downloads.png) | [![数据管理中的统一存档和版本缓存](docs/launcher-data.png)](docs/launcher-data.png) |
| **新手指南** | **键鼠与手柄按键对照** |
| [![按使用场景浏览启动器新手指南](docs/launcher-guide.png)](docs/launcher-guide.png) | [![对照 Xbox、PlayStation 和两款转译器的默认键位](docs/launcher-controls.png)](docs/launcher-controls.png) |

## 下载说明

转译器和启动器更新只使用 GitHub 官方与 gh-proxy.com。VODKA 主程序 ZIP 核对同版 SHA-256 清单，LarpCity 和启动器更新请自行确认来源。D3D12 来自微软，其余组件按需安装。9 个运行库可跟随跨域 HTTPS 跳转，不比对固定 SHA-256。游戏下载使用 P2P，下载期间也会上传，其他节点可见你的 IP。请仅下载和分享你有权使用及分发的内容。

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
