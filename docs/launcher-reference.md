# 启动器使用与构建参考

[返回项目首页](../README.md) · [新手指南](getting-started.md) · [按键教程](controls/README.md) · [转译器适配说明](multi-translator.md)

## 转译器与启动入口

| 选择 | 本地导入 | 启动方式 |
| --- | --- | --- |
| [VODKA](https://github.com/skuza-oss/vodka) | 完整解压 `vodka-win64.zip`，选择目录或 `vodka-launcher.exe` | 先打开官方界面，设置后点 Play。游戏内按 F10。 |
| [LarpCity](https://github.com/larpcity/larp) | 选择 Windows FULL 包的 `Larp` 目录或 `bin/larp.exe`，启动器创建独立程序副本 | XSS 入口固定选 Series S。XSX 入口优先沿用菜单。游戏内按 F10 调整。 |

两个转译器都在独立运行副本中启动。VODKA 每次同步游戏、核心、数据和缓存路径，语言沿用官方设置。主窗口出现后 VIctory 退出，后台继续保护存档。先退出游戏再关 VODKA。LarpCity 脚本退出游戏后可能等待按键，请将该窗口一并关闭。仅导入可信的官方文件。

按 `Alt + 1` 至 `Alt + 5` 可依次切换到启动、下载、数据管理、关于和打赏。启动游戏前在教程中点「浏览器阅读」，启动器会在 `LauncherData/Guides` 生成离线网页，游戏启动后仍能查阅。

## 存档、缓存与清理

- 统一进度在 `LauncherData/Saves/7952987A/<档案>`。仅联接同一档案的 `saves` 和 `storage`，两个转译器各自保留菜单设置。游戏写入存档的偏好可能随进度一同共享。在「数据管理 → 当前档案」切换已有档案，旧独立存档请手动导入。
- 首次接入和进度变化后再次启动前，成对备份到 `LauncherData/Backups`。数据管理可手动备份、恢复、导入和导出。如有冲突，保留两份备份后再选择。目录不完整或联接异常时会停止启动。请勿同时从外部启动另一份游戏。
- 在「数据管理」按版本查看和清理缓存。导入时不搬运外部缓存、游戏和存档。首次启动空缓存副本时，VIctory 会从同一转译器、同一显卡包的最近可用低版本复制着色器和管线缓存。复制可跳过，完成后各版本独立。升级转译器不会回退存档。
- 配置在 `launcher.properties`。受管程序在 `engines`。启动器缓存、临时文件和按 Windows 用户隔离的专用下载器状态在 `LauncherData`。旧版的公共路径设置可以沿用，旧任务和做种授权不自动迁移。请勿分发运行过的目录。
- **整目录删除前先导出存档到外部。** 删除启动器目录也会删除其中的备份和游戏。另选的游戏下载目录、外部导入原件、旧版 AppData、用户主动导出的文件及系统或驱动产生的文件需单独处理。

[适配器、便携数据和验收说明](translator-adapters.md)

## 更新启动器

如果要保留使用原转译器的 v1.3.0，请把新版完整解压到另一个目录，确认存档能正常读取后再整理旧目录。

在「下载 → 下载列表 → 启动器」检查正式版，确认后下载。启动器不会降级。安装前检查便携包结构和内置版本。

选择「更新并重启」后，启动器暂停传输并退出，由 Windows PowerShell 等待旧进程结束，复核文件并**在当前目录覆盖更新**。只替换新版清单中的程序文件，不迁移配置、不接管其他目录。替换失败时尝试回滚。如有问题，请查看 `LauncherData\State\<用户标识>\launcher-update.log`。取消重启后，可在本次会话内回到下载列表继续更新。正常退出时清理本次暂存。

## 下载来源与重试

3.0 完整包在 app/bundles 中保留三种 LarpCity Windows FULL、VODKA 和组件包。转译器可直接离线安装。点「检查更新」后分别读取 [LarpCity](https://git.larpcity.xyz/larpcity/larp/releases) 和 [VODKA](https://git.gtahub.st/skuza/vodka/releases) 的官方发行版本。同版本内置包优先，其他版本从该项目发布站安装。另见 [VODKA 运行库](getting-started.md#vodka-运行库)。

启动器更新先查 GitHub 正式版本，仅在查询失败时按 EdgeOne、网盘的顺序查询版本。完整 ZIP 默认从 gh-proxy EdgeOne 下载，玩家也可以手选网盘或 GitHub 官方。失败后在原线路最多自动重试 3 次。支持分段且文件标识一致时使用 8 线程续传。**切换下载源会删除原线路的未完成进度**，当前未完成任务改从新线路重新下载同一版本。下载时不比对远端 SHA-256，请确认文件来源可信。

从 v2.3.0 升到 v3.0.0 时仍由旧程序下载和安装。需要手动覆盖时，请先备份存档并退出游戏、转译器和启动器。将新版 VIctoryLauncher 内的文件覆盖到旧 EXE 所在目录，保留 launcher.properties、LauncherData 和 engines。

## P2P 下载与做种

公开版内置 **qBittorrent Enhanced Edition 5.3.1.10**，来自 [c0re100 官方仓库的 Windows x64 构建](https://github.com/c0re100/qBittorrent-Enhanced-Edition/actions/runs/46175642930/job/141073565854)，使用 libtorrent 1.2.20。启动器在运行下载器前检查固定的文件哈希。无需准备脚本。只有确认后才会开始新的 P2P 任务。已授权且未完成的做种计划按保存的设置恢复。它使用独立配置，不接管个人 qBittorrent。

参与 BitTorrent 时，下载期间也会上传。其他节点和跟踪服务器可以看到你的 IP。可在「下载」页管理下列选项。

| 你要管理的内容 | 控制方式 |
| --- | --- |
| 两项下载 | 本体与运行程序 ZIP **分别**暂停、继续或取消。暂停保留进度，取消移除该项任务记录但保留数据。「清除下载内容」须再次确认，只清除该项拥有的未安装数据。不会删除另一项或现有安装。若提示暂存文件与任务记录不符，请保留目录和任务日志，不要通过清除来尝试续传。 |
| 安装文件 | 可先下载任一项，再在同一下载位置补另一项，齐备后自动组装。已选择本地游戏目录时，单独下载主程序会自动解压到该目录。如有不同的旧入口，会先备份。**原始运行程序 ZIP 会保留**，可从任务记录查看位置。使用可写的本地 NTFS 卷，不要手动更改 `.victory-download-*` 中的原始数据。 |
| 下载带宽 | 「下载设置 → P2P 下载限速」设定两项共享的下载上限。0 表示不限速，对新建任务生效。 |
| 上传带宽 | 两项**共用一个上限，默认 4 MiB/s**。在「做种计划 → 做种与限速设置」中保存。已有下载任务沿用创建时的限速。保存限速不等于授权做种。 |
| 安装后做种 | **默认关闭**，手动导入的文件不会被加入。按分享率时，每项以「自己的累计上传量 ÷ 自己的大小」计算，分别设目标、分别停止，不能互相抵扣。也可按实际做种时长（两项同时运行不重复计时）或持续到手动停止。 |
| 做种记录 | 可单独暂停、继续、取消或清除某一项。「清除做种记录」只撤销该项授权、清零该项上传统计，不删本体或 ZIP，也不重置另一项。退出保留计划，重开只续做已授权且未达标的项。手动暂停的项保持暂停。启动游戏前会先暂停传输并确认专用下载器已停止。 |

退出时会等待传输操作结束并确认专用下载器已停止。清理失败时保留剩余文件。

## 从源码构建

使用 Windows x64、64 位 PowerShell、Visual Studio C++ x64 工具、Windows SDK 10.0.19041 或以上、Python 3.10 或以上和 7-Zip。项目使用 Kotlin/JVM 17 和 Compose Desktop。无需检出转译器仓库。在项目根目录运行以下命令。

```powershell
python scripts/public/prepare-bundles.py
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\package.ps1
```

脚本会校验固定版本的 Temurin JDK 和 EE，再使用 Gradle 与 `jpackage` 在 `dist\VIctoryLauncher\` 下生成本地构建。公开便携版的干净打包入口和构建材料见[发行构建说明](../scripts/public/BUILD.md)。同版本依赖对应源码可在[发行页](https://github.com/zhaibingye/VIctory-AISpeede-Launcher/releases)取得。不要重新打包自己已经用过的启动器目录。
