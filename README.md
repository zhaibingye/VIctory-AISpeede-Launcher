# VIctory Launcher

[启动器发行页](https://github.com/zhaibingye/VIctory-AISpeede-Launcher/releases) · [多转译器说明](docs/multi-translator.md) · [烨染霜华的哔哩哔哩主页](https://space.bilibili.com/76477241)

VIctory Launcher 是烨染霜华为 **Windows x64** 编写的独立图形启动器。[v2.1.1](https://github.com/zhaibingye/VIctory-AISpeede-Launcher/releases/tag/v2.1.1) 只支持 Darner 和 LarpCity，保留原名称、图标、游戏资源下载和自更新。若要保留使用原转译器的 v1.3.0，请把新版解压到另一目录。

## 快速开始

打开「启动 → 新手指南」查看[使用步骤](docs/getting-started.md)，在「启动 → 按键教程」查[键鼠和手柄按键](docs/controls/README.md)。搜索覆盖全部章节。切换教程不会改动启动设置。「浏览器阅读」会在 `LauncherData/Guides` 生成一份离线网页，游戏启动后可继续查阅。只有打开上游参考链接才需要联网阅读。

1. 将完整便携包解压到可写的本地 NTFS 文件夹，双击 `VIctoryLauncher.exe`。包内含 Java 和专用 qBittorrent EE，不含游戏、驱动或转译器。
2. 在「启动」中选择转译器，指定已有程序或到下载列表选择正式版。LarpCity 下载时请核对 NVIDIA、AMD 或 Intel Arc 显卡包。新版本单独安装，可通过「本地转译器版本」切回。
3. 选择游戏目录或 `game_scarlett_master.exe`。已有游戏本体时，可指定主程序目录，到下载列表单独下载主程序。游戏本体、未完成的游戏文件和保留的原始 ZIP 跟随下载设置。
4. 需要沿用旧进度时，先退出游戏，再用「数据管理 → 导入存档」选择含有 `saves` 和 `storage` 的档案目录。首次使用建议先另存一份测试进度。点击「启动游戏」后，启动器会确认缺失的下载、暂停传输、核对存档并调用官方入口。

| 选择 | 本地导入 | 启动方式 |
| --- | --- | --- |
| [Darner](https://github.com/tyr0nsur/Darner) | 选择 `darner.exe`，程序留在原位置 | 无参数启动。在游戏内按 F1 或 F10 设置主机模式和画面。 |
| [LarpCity](https://github.com/larpcity/larp) | 选择 Windows FULL 包的 `Larp` 目录或 `bin/larp.exe`，启动器创建独立程序副本 | XSS 入口固定选 Series S。XSX 入口优先沿用菜单。游戏内按 F10 调整。 |

启动器只写入 LarpCity **运行副本**的游戏目录文件，不改动外部原包。官方脚本退出游戏后可能等待按键，请将该窗口一并关闭。Darner 若同级有另一份游戏程序，会先提示路径冲突。仅导入可信的官方文件。

## 作者与交流

- 「关于」首栏是[启动器作者烨染霜华的 B 站主页](https://space.bilibili.com/76477241)，其下是三个 GitHub 仓库。
- 「打赏」可查看并放大微信和支付宝收款码。打赏完全自愿。
- 左侧底部「加 QQ 群」会在默认浏览器打开[群邀请](https://qm.qq.com/q/32a3v9eKHY)，同时在启动器中显示二维码和群号 `704480363`，可直接复制群号。
- 使用 Alt + 1 至 Alt + 5 可依次切换启动、下载、数据管理、关于和打赏。

## 存档、缓存与清理

- 统一进度在 `LauncherData/Saves/7952987A/<档案>`。仅联接同一档案的 `saves` 和 `storage`，两个转译器的菜单设置各自保留。游戏自身写入进度的偏好可能一同共享。Darner 另选玩家档案时，请在启动器内选择对应目录，然后在 Darner 菜单中选同一个档案。
- 首次接入和进度变化后再次启动前，成对备份到 `LauncherData/Backups`。数据管理可手动备份、恢复、导入和导出。如有冲突，保留两份备份后再选择。目录不完整、联接异常或 Darner 存在待处理的原生导入时会停止启动。请勿同时从外部启动另一份游戏。
- 在「数据管理」按版本查看和清理缓存。导入 LarpCity 不复制旧缓存、游戏和自定义覆盖脚本。Darner 通过子进程目录变量使用独立数据目录。升级转译器不会回退存档。
- 配置在 `launcher.properties`。受管程序在 `engines`。启动器缓存、临时文件和按 Windows 用户隔离的专用下载器状态在 `LauncherData`。旧版的公共路径设置可以沿用，旧任务和做种授权不自动迁移。请勿分发运行过的目录。
- **整目录删除前先导出存档到外部。** 删除启动器目录也会删除其中的备份和游戏。另选的游戏下载目录、外部导入原件、旧版 AppData、用户主动导出的文件及系统或驱动产生的文件需单独处理。

[适配器、便携数据和验收说明](docs/translator-adapters.md)

## 更新启动器

在「下载 → 下载列表 → 启动器」检查正式版，确认后下载。启动器不会降级。安装前检查便携包结构和内置版本。

选择「更新并重启」后，启动器暂停传输并退出，由 Windows PowerShell 等待旧进程结束，复核文件并**在当前目录覆盖更新**。只替换新版清单中的程序文件，不迁移配置、不接管其他目录。替换失败时尝试回滚；如有问题，请查看 `LauncherData\State\<用户标识>\launcher-update.log`。取消重启后，可在本次会话内回到下载列表继续更新；正常退出时清理本次暂存。

## 下载来源与重试

转译器和启动器更新只使用 GitHub 官方与 gh-proxy.com。可在下载设置调整优先级，每轮先尝试首选来源，再尝试另一来源，最多两轮。两个来源都失败时可打开对应的 GitHub 发行页。**这两类下载均不核对发布方的 SHA-256，请确认你信任下载来源。** 服务端支持且文件标识一致时可续传。切换转译器或版本会取消本次自动启动，已创建的任务仍可在下载进度页查看。

## 可选：P2P 下载器与传输控制

公开版内置 **qBittorrent Enhanced Edition 5.3.1.10**，来自 [c0re100 官方仓库的 Windows x64 构建](https://github.com/c0re100/qBittorrent-Enhanced-Edition/actions/runs/46175642930/job/141073565854)，使用 libtorrent 1.2.20。启动器在运行下载器前检查固定的文件哈希。无需准备脚本；只有确认后才会开始新的 P2P 任务。已授权且未完成的做种计划按保存的设置恢复。它使用独立配置，不接管个人 qBittorrent。

参与 BitTorrent 时，下载期间也会上传；其他节点及 tracker 可见你的 IP。以下设置在「下载」页：

| 你要管理的内容 | 控制方式 |
| --- | --- |
| 两项下载 | 本体与运行程序 ZIP **分别**暂停、继续或取消。暂停保留进度，取消移除该项任务记录但保留数据；「清除下载内容」须再次确认，只清除该项拥有的未安装数据。不会删除另一项或现有安装。若提示暂存文件与任务记录不符，请保留目录和任务日志，不要通过清除来尝试续传。 |
| 安装文件 | 可先下载任一项，再在同一下载位置补另一项，齐备后自动组装。已选择本地游戏目录时，单独下载主程序会自动解压到该目录；如有不同的旧入口，会先备份。**原始运行程序 ZIP 会保留**，可从任务记录查看位置。使用可写的本地 NTFS 卷，不要手动更改 `.victory-download-*` 中的原始数据。 |
| 下载带宽 | 「下载设置 → P2P 下载限速」设定两项共享的下载上限。0 表示不限速，对新建任务生效。 |
| 上传带宽 | 两项**共用一个上限，默认 4 MiB/s**。在「做种计划 → 做种与限速设置」中保存；已有下载任务沿用创建时的限速。保存限速不等于授权做种。 |
| 安装后做种 | **默认关闭**，手动导入的文件不会被加入。按分享率时，每项以「自己的累计上传量 ÷ 自己的大小」计算，分别设目标、分别停止，不能互相抵扣。也可按实际做种时长（两项同时运行不重复计时）或持续到手动停止。 |
| 做种记录 | 可单独暂停、继续、取消或清除某一项。「清除做种记录」只撤销该项授权、清零该项上传统计，不删本体或 ZIP，也不重置另一项。退出保留计划，重开只续做已授权且未达标的项；手动暂停的项保持暂停。启动游戏前会先暂停传输并确认专用下载器已停止。 |

退出时会等待传输操作结束并确认专用下载器已停止。清理失败时保留剩余文件。

## 从源码构建

使用 Windows x64、64 位 PowerShell、Visual Studio C++ x64 工具、Windows SDK 10.0.19041 或以上以及 7-Zip。项目使用 Kotlin/JVM 17 和 Compose Desktop；无需检出转译器仓库。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\package.ps1
```

这是**本地构建**：校验固定版本的 Temurin JDK 和 EE，使用 Gradle 与 `jpackage` 生成 `dist\VIctoryLauncher\`。公开便携版的干净打包入口和构建材料见[发行构建说明](scripts/public/BUILD.md)；同版本依赖对应源码可在[发行页](https://github.com/zhaibingye/VIctory-AISpeede-Launcher/releases)取得。不要重新打包自己已经用过的启动器目录。

## 许可与署名

Copyright © **烨染霜华**。启动器原创代码采用 **GPL-3.0-only**，见 [LICENSE](LICENSE) 和 [NOTICE.txt](NOTICE.txt)。再分发时保留原作者署名及版权声明，修改版须注明修改和日期。转译器、Java 运行环境及其他第三方组件遵循各自许可，详见[第三方声明及对应源码说明](third-party-notices/README.txt)。

## 自愿支持作者

如果这个工具帮到了你，可以支持烨染霜华的开发。**捐赠完全自愿，不捐赠也可使用全部功能。** 以下收款码仅用于向原作者捐赠，不在启动器代码的 GPL 授权范围内。

| 支付宝 | 微信 |
| :---: | :---: |
| <img src="src/main/resources/donate/zfb.jpg" width="210" alt="烨染霜华的支付宝收款码"> | <img src="src/main/resources/donate/wx.png" width="210" alt="烨染霜华的微信收款码"> |
