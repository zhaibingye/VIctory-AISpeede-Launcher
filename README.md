# VIctory-AISpeede 启动器

[启动器发行页](https://github.com/zhaibingye/VIctory-AISpeede-Launcher/releases) · [VIctory-AISpeede 转译器](https://github.com/zhaibingye/VIctory-AISpeede) · [烨染霜华的哔哩哔哩主页](https://space.bilibili.com/76477241)

VIctory Launcher 是烨染霜华为 **Windows x64** 编写的独立图形启动器。把已有的转译器和游戏入口各选一次，以后就能在同一处调整图形参数、启动转译器，或打开存档和日志目录。实际运行游戏的是转译器；启动器不包含游戏文件。请只使用你有权使用的数据，没有分发授权时不要参与 P2P 传输。

## 快速开始：使用已有文件

1. **解压启动器。** **Windows x64 便携包**以「启动器发行页」的附件为准；`Source code` 是源码压缩包，不是可运行版本。将整个目录解压到当前用户可写的位置，双击 `VIctoryLauncher.exe`。便携包自带 Java 运行环境（JRE），不用另装 Java，也不要只复制 EXE。
2. **导入两个入口。** 在「下载 → 本地文件」分别选择 `victory.exe` 和 `game_scarlett_master.exe`，也可以选择各自所在的目录。转译器可独立放置，保留它配套的 `fidelityfx` 目录；游戏入口则须与本体数据放在一起。还没有转译器？在同页的「获取转译器」检查版本，确认保存位置后即可下载，启动器会校验 SHA-256。
3. **进入「启动」。** 两个文件显示「已就绪」后，保留「跟随转译器」即可开始。点击「启动游戏」后，请留意转译器自己的控制台，账户或组件的授权提示仍在那里。启动器识别到游戏窗口后退出；若 180 秒内未能确认窗口，会保留诊断，不会强制结束转译器。

**解压即用：Windows x64 便携包自带 Java 运行环境和 qBittorrent EE。不需要另装 Java、7-Zip 或下载器；首次打开不会自动开始 P2P。** 路径与启动选项保存在 EXE 旁的 `launcher.properties`；升级后若该文件不存在，会优先复制旧用户目录内的配置并保留原件。不要将个人配置随包分发。专用下载器的状态另存于 `%LOCALAPPDATA%\VIctoryLauncher`，不随便携目录迁移。

## 更新启动器

自更新从 **v1.1.0** 开始提供。使用 v1.0.0 的用户请先从发行页下载新版完整便携包，解压到新目录。如需继承便携设置，退出旧版后只将自己的 `launcher.properties` 复制到新版 EXE 旁，不要合并整个目录。

在「关于 → 启动器更新」点击「检查更新」。发现更新的正式版后，可自行决定是否下载。确认后先尝试 GitHub 官方源一次，再尝试 gh 代理一次；两者失败后，自动尝试作者备用网盘上的同一版本。GitHub 路线优先使用官方 SHA-256，拿不到时可用代理的校验值；代理同时提供包和校验值时，无法独立证明发布者身份。网盘路线不查 SHA-256，仍检查文件长度、ZIP 结构和内置版本。若 GitHub 路线的版本检查失败，启动器会按版本号查找网盘「启动器」中的最新版，不降级。所有来源都失败时可点[手动下载（备用）](https://yp.shapi.vip/s/JmtD)。

新版安装在同级的 `VIctoryLauncher-v<版本>` 目录，并复制确认时的启动器设置，不覆盖旧版、游戏文件或存档。目标目录已存在时不会接管或覆盖。已校验的 GitHub 完整缓存可复用；网盘路线不支持续传。网盘按原发布文件名识别版本，例如 `VIctoryLauncher-v1.1.0-windows-x64.zip` 和 `Victory-AISpeed-XSS-beta.0.1.31-windows-x64.zip`；源码包和其他文件不会作为安装包。完成后可打开新版目录；退出旧版，再双击新版的 `VIctoryLauncher.exe`。

## 界面预览

**启动台** · 一眼检查两个入口，也可单独调整主机模式、BVH、超分、插帧和 F1 菜单语言。下图是 v1.0.0 在尚未导入文件时的界面。

![启动台：启动前检查与六项跟随转译器的默认选项](docs/launcher-home.png)

**下载中心** · 新用户可以直接在「本地文件」导入；切换页面不影响后台任务。安装完成后默认不做种。

![下载中心：未启用的做种计划、空的传输列表和两个本地文件选择按钮](docs/launcher-downloads.png)

<details>
<summary>查看数据管理界面</summary>

「数据管理」在资源管理器中打开存档、DLSS 组件、运行日志或游戏目录，不移动或清理存档。「关于」提供项目、作者及许可信息。

![数据管理：存档、DLSS 组件、日志和游戏目录的快捷入口](docs/launcher-data.png)

</details>

## 游戏按键

「启动」页的「游戏按键」可展开完整的键盘与 Xbox 手柄对照表。账户提示按 `A` 时按 `Enter`；游戏窗口在前台时用 `W/A/S/D` 移动、`I/J/K/L` 转动视角。`F1` 是转译器设置，`F3` 切换性能面板。动作仍以游戏画面提示为准。当前键位依据[转译器操作说明](https://github.com/zhaibingye/VIctory-AISpeede/blob/v0.1.31-beta/README.md#操作方法)。

## 启动参数与设备检查

- **「跟随转译器」不传对应参数，不覆盖 F1 偏好。** 转译器 [`v0.1.31-beta`](https://github.com/zhaibingye/VIctory-AISpeede/releases/tag/v0.1.31-beta) 在没有 F1 设置时默认使用 Series S、自动质量档超分、关闭插帧；与 `.30` 相比，BVH 改为默认关闭。换用其他版本时以该版本为准。只改超分画质不会隐式切换超分后端。
- **插帧根据实际渲染设备提供选项。** FSR 固定 2×；通过初筛的 RTX 40 / Ada 另有 DLSS 2×，RTX 50 / Blackwell 可请求 DLSS 2–6×。检测到硬件加速 GPU 调度关闭时不提供手选 DLSS 插帧。显式选择 DLSS 时，启动前用 `upscaler-check` 检查；选择 FSR 时检查配套 DLL。实际可用性和倍率由驱动与转译器确认。
- **Shader Model 看实际设备，而非 DirectX 版本号。** 默认 D3D12 设备确实报告低于 6.6、且型号可能通过更新改善时，才会询问是否经 Windows Update 安装匹配的较新驱动。不会自动重启；更新驱动也不能突破硬件上限。

## 可选：P2P 下载器与传输控制

公开版内置 **qBittorrent Enhanced Edition 5.3.1.10**，来自 [c0re100 官方仓库的 Windows x64 构建](https://github.com/c0re100/qBittorrent-Enhanced-Edition/actions/runs/46175642930/job/141073565854)，使用 libtorrent 1.2.20。启动器在运行下载器前检查固定的文件哈希。无需准备脚本；只有确认后才会开始新的 P2P 任务。已授权且未完成的做种计划按保存的设置恢复。它使用独立配置，不接管个人 qBittorrent。

参与 BitTorrent 时，下载期间也会上传；其他节点及 tracker 可见你的 IP。以下设置在「下载」页：

| 你要管理的内容 | 控制方式 |
| --- | --- |
| 两项下载 | 本体与运行程序 ZIP **分别**暂停、继续或取消。暂停保留进度，取消移除该项任务记录但保留数据；「清除下载内容」须再次确认，只清除该项拥有的未安装数据。不会删除另一项或现有安装。 |
| 安装文件 | 两项齐备后再组装，不覆盖已有同名目录。**原始运行程序 ZIP 会保留**，可在安装完成提示或「下载 → 本地文件」查看位置。使用可写的本地 NTFS 卷，不要手动更改 `.victory-download-*` 中的原始数据。 |
| 上传带宽 | 两项**共用一个上限，默认 4 MiB/s**。在「做种计划 → 做种与限速设置」中保存；已有下载任务沿用创建时的限速。保存限速不等于授权做种。 |
| 安装后做种 | **默认关闭**，手动导入的文件不会被加入。按分享率时，每项以「自己的累计上传量 ÷ 自己的大小」计算，分别设目标、分别停止，不能互相抵扣。也可按实际做种时长（两项同时运行不重复计时）或持续到手动停止。 |
| 做种记录 | 可单独暂停、继续、取消或清除某一项。「清除做种记录」只撤销该项授权、清零该项上传统计，不删本体或 ZIP，也不重置另一项。退出保留计划，重开只续做已授权且未达标的项；手动暂停的项保持暂停。启动游戏前会先暂停传输并确认专用下载器已停止。 |

<details>
<summary>转译器下载失败或传输中断时</summary>

- 转译器的版本检查包含正式版和预发布版。只有确认版本及保存位置才开始下载，新版与旧版分目录保存。每轮先连接官方源，再尝试 `gh-proxy.com`，最多三轮；仍失败可手动重试或直接导入。优先使用 GitHub 官方或内置的 SHA-256；若官方校验信息不可用，转译器下载可按确认提示使用 gh-proxy.com 的校验清单。此时只能检查文件与代理清单是否一致，不能独立证明发布者身份。GitHub 路线全部失败后，尝试作者网盘「转译器」中的同一版本；网盘只检查文件长度与 ZIP，不查 SHA-256。如果无法从 GitHub 检查版本，则按版本号选网盘最新版，再交由用户确认。所有来源失败时可使用[手动下载（备用）](https://yp.shapi.vip/s/JmtD)，完整解压后在「本地文件」导入。
- HTTP 续传需要服务器支持范围请求且校验标识一致，否则重新下载。下载、校验和解压进度可在后台查看；安装完成卡会显示确切的安装路径，可以直接打开目录或选用新版本。DLSS 安装器、Windows Update 等外部任务只显示已知阶段，不能强制中断安装。
- EE 使用本机回环地址的鉴权接口。单个传输任务最多 1000 个连接，下载不限速。在公开种子上，EE 默认断开命中其已知反吸血规则的节点；它不能识别所有伪装客户端，哈希校验也不能证明内容的发布者身份。

</details>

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
