# 通用转译器启动器首版设计

[返回适配说明](multi-translator.md) · 2026-12-13 · v2.1.1，实机验收项见第 6 节

## 1. 玩家如何使用

新版只提供 **LarpCity** 和 **Darner**，两者共用游戏路径和选定的游戏进度。按转译器记住上次选用的安装。启动页上方选择转译器和版本，下方显示游戏位置、当前存档、最近成功备份时间和「启动游戏」。

| 当前选择 | 启动设置 | 实际行为 |
| --- | --- | --- |
| LarpCity | XSS 入口 | 在包根目录运行原版 `series-s.cmd`，官方脚本显式选择 Series S。 |
| LarpCity | XSX 入口（优先沿用菜单） | 运行原版 `series-x.cmd`。菜单保存过 Series S 时仍可能启动 Series S，未设置时默认 Series X。 |
| Darner | 默认入口 | 无参数启动 `darner.exe`。不显示 XSS / XSX 选择器。需要切换主机时，玩家在 Darner 菜单中设置。 |

**画面设置完全交给转译器。** 移除画面设置页和旧版专属预编译按钮。启动器不读写画面偏好，不注入超分、插帧、帧率、显存预算等参数。保留简短的菜单提示，Darner 为 [F1 或 F10][d-keys]，LarpCity 为 [F10][l-keys]。原生脚本仍会读取自己的设置。

**多版本并存。** LarpCity 的版本标签附带 NVIDIA、AMD 或 Intel Arc。切换安装时保留旧版本，检查目标是否接入同一份存档，显示实际路径。下载页跟随当前项目，正在下载的任务保留原项目、版本和变体。游戏文件管理、下载中心、做种及启动器自身更新继续沿用现有机制。

**移除旧转译器支持。** 删除 VIctory-AISpeede 专用的识别、启动、设置、查询、下载来源、提示及对应的失效测试。保留通用能力的回归测试。新版忽略旧 `engine`、`console`、`fg` 等专属偏好，只复用游戏和下载目录等公共设置。不删除用户的旧文件、存档或配置。

**保留启动器品牌。** [窗口标题与图标](../src/main/kotlin/launcher/Main.kt)、[侧栏标识与品牌字样][views]、启动器名称和界面风格保持原样。保留 `VIctoryLauncher.exe` 和[启动器仓库与自更新包身份][updates]。移除旧转译器时逐处区分用途，不全局替换 `VIctory` 字样。

**「关于」首栏是启动器作者的 B 站主页，下面以图标、名称和说明展示三个 GitHub 仓库。**

- [zhaibingye/VIctory-AISpeede-Launcher](https://github.com/zhaibingye/VIctory-AISpeede-Launcher)
- [tyr0nsur/Darner](https://github.com/tyr0nsur/Darner)
- [larpcity/larp](https://github.com/larpcity/larp)

[Community.kt](../src/main/kotlin/launcher/Community.kt) 复用启动器与两个适配器的仓库地址。左侧独立的打赏页展示原始收款码，底部加群按钮打开邀请链接并展示群二维码。发行包中的版权、许可及第三方声明文件继续保留。

### 便携目录与清理范围

**目标是退出游戏和启动器后，删除启动器安装目录就能清掉本次安装产生的运行数据。** 基准目录取 `VIctoryLauncher.exe` 所在位置。以下是主要目录，具体版本目录包含身份散列。

```text
启动器安装目录/
  VIctoryLauncher.exe
  launcher.properties                 启动器偏好
  LauncherData/
    Saves/                            统一存档
    Backups/                          自动备份
    Darner/                           主目录、设置、各版本缓存与日志
    State/                            实例锁、按用户保存的 qBit 状态和更新日志
    Bindings/                         已接入的玩家档案和联接目标
    Caches/                           各运行副本的缓存归属记录
    Cache/                            界面组件等可重建缓存
    Temp/                             临时文件
  engines/
    darner/windows/<版本>/app/                    启动器安装的 Darner 程序
    larp/<显卡包>/<版本>/app/Larp/        完整运行包，含其 data、cache、logs
```

- **游戏文件单独存放。** 游戏本体、下载中的大文件和保留的主程序 ZIP 继续跟随玩家选择的下载目录。游戏文件在其他盘时，安装目录只记录进度、来源和任务归属，不再复制一份游戏。若玩家把游戏也存到了启动器目录下，整目录删除同样会删掉游戏。
- **启动器可控的写入。** 将 [Library.kt][lib] 的 `stateDir`、[单实例锁][instance]、[qBit 配置与控制文件](../src/main/kotlin/launcher/TorrentClient.kt)、[下载记录](../src/main/kotlin/launcher/Torrents.kt)、[做种计划](../src/main/kotlin/launcher/SeedPolicy.kt)、[更新日志与更新锁](../src/main/kotlin/launcher/LauncherReplacement.kt) 统一从安装根派生。保留同目录的 `launcher.properties` 和同卷更新暂存。更新清单不能覆盖运行数据。安装目录不可写时提示换到可写位置，不悄悄回退到 AppData。
- **运行库与私有状态。** 在界面加载前指定 `skiko.data.path`，在 JVM 启动时配置 `java.io.tmpdir`，核对专用 qBit 的 `TEMP`、`TMP`。私有任务按 Windows 用户隔离，运行配置和做种授权不随公开发行包分发。复制启动器到另一用户或设备时，不自动继承上传授权。私有状态以 Windows 用户 SID 和计算机名的散列分区。旧版本仅在没有同目录配置时复制旧偏好，不接管已有的下载任务或上传授权，也不删除旧目录。
- **整目录清理。** 清缓存不能碰 `Saves`、`Backups`、下载记录或游戏文件。要保留进度，退出游戏后先把存档或完整备份复制到启动器以外。正常退出后再删除整个启动器目录。不能顺着目录联接删除外部文件。Windows、显卡驱动以及用户主动选到外部的导出文件不在清理保证范围内。

### 每个版本独立缓存（方案 A）

- **按安装区分。** LarpCity 使用各自运行副本下的 `Larp\cache`，同一版本的不同显卡包也分开。Darner 通过 `DARNER_CACHE_DIR` 指向 `LauncherData\Darner\Cache\<安装 ID>`，单独指定的管线缓存也要按安装隔离。手动更换同一路径的程序版本时重新识别安装，不能只用 EXE 路径作为缓存标识。
- **切换与升级。** 新装或导入时不带入已有缓存，首次启动可能需要重新编译着色器。切换不清除旧版缓存，切回后可由原版继续使用。统一存档和自动备份独立于各版本缓存。
- **数据管理。** 按转译器、版本、显卡包展示缓存占用，清理前列明目标路径和预计释放空间。仅清理已确认属于该安装的可重建缓存。对应程序仍在运行、实际位置不明或遇到目录联接时停止清理。不得影响原包、其他版本、存档、备份、设置或游戏文件。

## 2. 官方入口及边界

本地基线为 v1.3.0（`a16c43eb40`）。上游按 [Darner v2026.12.12.02][d-rel]（`c956dc34`）和 [LarpCity v1.3.1][l-rel]（`01a59134`）核对。以下为源码和发布物的静态核对结果，新标签需复核。

### LarpCity

- **识别完整包。** 三个 Windows FULL 包均有 `Larp\BUILD.txt`、`series-s.cmd`、`series-x.cmd`、`bin\launch.ps1` 和 `bin\larp.exe`。选择根目录或 EXE 时定位到同一包根。用 `BUILD.txt` 提示版本和变体。只有裸 EXE 或缺脚本时提示导入完整包，不临时生成脚本或改走直启。
- **导入外部安装时运行副本。** 例如原包在 `E:\Larp`，启动器在 `D:\启动器`，将运行必需的程序、官方脚本及配套文件复制到 `D:\启动器\engines\larp\…\Larp`，以后只启动该副本。原包保持不动，不在其中写配置或建立联接。不要整树复制游戏、缓存、日志或旧联接。已有进度经玩家选择后单独成对复制到存档库。启动器内已有对应安装时复用，避免重复复制。
- **保留脚本行为。** 核对的 S 脚本向 `bin\launch.ps1` 传入 `-SeriesS`，X 脚本不传该开关。[程序][l-run]会先查[菜单保存的主机][l-menu]。启动器不强加 `--console series-x`，也不把脚本名显示成实际运行结果。保留官方脚本的控制台、片头规则和 `logs\play.log` 输出。
- **游戏路径。** 脚本从根目录的 `game-dir.txt` 读取游戏目录。启动前按真实路径对照启动页选中的 `game_scarlett_master.exe`。首次启动写入运行副本的路径文件。若与已配置目录不同，显示两边路径并要求确认，写入后再次核对游戏文件。不要静默启动另一个游戏副本，也不直接编辑用户的图形配置。
- **用户自定义。** 脚本会处理 `options.ini`、`user.env` 和 `user.ps1`。默认数据在包根的 `data`，缓存为 `cache`，与[裸程序的默认目录][l-config]不同。扫描时不执行这些文件。外部导入时跳过 user.env 和 user.ps1，运行副本检测到这两种自定义覆盖文件时拒绝接入，防止脚本改写数据路径。

### Darner

- **官方默认启动。** 导入单文件或已有完整包的 `darner.exe`，工作目录取 EXE 所在目录。按[无参数入口][d-bare]启动，只为本次子进程提供所选游戏目录 `DARNER_GAME_DIR`。EXE 同级游戏有更高优先级，若它和当前选中游戏不同，提示更换安装或选择匹配游戏，不能静默改用 CLI。
- **主机选择。** [默认运行逻辑][d-run]沿用玩家保存的选择，缺省时由 Darner 自行判断。启动器不传 `--console`，不模拟菜单，不调用文档示例脚本。
- **程序与运行数据分开定位。** 新装的 Darner 程序放在启动器内，手动导入的 EXE 留在原位置。保留用户已有数据。针对本次运行，通过 [`DARNER_HOME`][d-folders]、[`DARNER_DATA_DIR`、`DARNER_CACHE_DIR`](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-core/src/config.rs#L25-L30) 将新建的设置、存档入口、缓存和 [`logs`][d-log] 尽量放入 `LauncherData\Darner`，检查单独指定的管线缓存路径。仅设置子进程路径，不改系统环境或原生画面设置。
- **外部路径例外。** Darner 的目录选择文件固定基于 `%LOCALAPPDATA%\darner\folders.txt`，仅设置 `DARNER_HOME` 不能重定向它。启动时将子进程的 LOCALAPPDATA 指向 LauncherData，实机仍需留意上游和驱动写入。[启动入口][d-main]可能执行目录迁移，扫描时不运行 `config`。已存在的目录迁移、外部自定义路径应先明确归属。Darner 的 [F1 存档导出](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/save_share.rs#L439-L448) 使用游戏目录下的 `Saves`，和启动器的统一存档、自动备份分开。
- **保留原生交互。** [组件授权][d-sdk]、[预加载][d-preload]、[玩家档案选择][d-profile]和[上游自重启][d-restart]均由 Darner 处理。启动器不代答、不提权、不改驱动。

两个仓库另有按键鼠、Xbox 手柄、PlayStation 手柄区分的[Darner 示例][d-examples]和[LarpCity 示例][l-examples]。核对的发行附件没有提供这六个可直接选择的入口。首版保持上表范围，显卡包只在安装时选择。

## 3. 统一存档与自动备份

**已选方案**为统一存档加自动备份。两个上游分别提供[Darner 迁移说明][d-save]和[LarpCity 迁移说明][l-save]。它们说明同一游戏的存档可以成对迁移。Windows 目录联接（Junction）已用隔离档案验证双向文件读写。游戏本身跨版本读档仍需实测。

```text
启动器安装目录/LauncherData/
  Saves/7952987A/<档案>/saves/
  Saves/7952987A/<档案>/storage/
  Backups/7952987A/<档案>/<备份批次>/

已绑定的 Darner 玩家档案/       已绑定的 LarpCity 玩家档案/
  saves   → 同一份 saves          saves   → 同一份 saves
  storage → 同一份 storage        storage → 同一份 storage
  settings.ini、temp 独立          settings.ini、temp 独立
```

1. **按玩家档案绑定。** Darner 主档案在 `<data>\7952987A`，其他档案在 [`profiles\<id>`][d-profiles]。只绑定玩家选择的一份。Darner 进入其他档案时，该档案独立。不得把所有档案指向同一进度。LarpCity 按该安装实际使用的 `data\7952987A` 定位。
2. **首次接入。** 确认游戏已退出。两边已有进度时，显示来源、档案、时间与大小，分别备份，再由玩家选择保留哪一份。时间仅供参考。只有一边有完整进度时使用该份。两边均为全新档案时可初始化空白目录。已有进度只有 `saves` 或 `storage` 之一时停止接入，保留原件。绝不合并两个存档树。
3. **自动备份和回滚。** 在首次接入、启动前数据有变化、切换涉及的存档来源或恢复备份前，成对保存并校验文件清单与摘要。备份保存在存档目录外。校验成功后才切换目录。建立两条联接时记录原目录及目标身份，任一步失败都回滚。恢复时先保留当前进度，整对替换，不能混用两批数据。
4. **区分设置。** 启动器只联接 `saves` 和 `storage`。不要联接整个 `data`、`7952987A`。转译器的设置、缓存和临时目录各自在安装根内独立保存。游戏本身会把部分画面、控制和声音偏好保存在 [`saves` 内的容器][d-game-settings]，这些可能随游戏进度共享。启动器不筛改其中内容。
5. **每次启动复核。** 检查联接目标、存档库可达性与写入占用。Darner 的 [F1 导入][d-import]会在下次启动重命名并替换目录。若有 `import-pending`，阻止共享启动并提示玩家另行备份处理，不执行原生导入。若联接已断开或被普通目录替换，保留两份，不自动覆盖或误判成新游戏。
6. **保护存档库。** 只处理明确登记且目标匹配的联接。移除安装不能穿过联接清理存档。安装器、下载暂存区原有的重解析点保护保持不变。存档库不可达、联接不受支持、备份失败或进程身份未确认时，显示原因并停止本次共享启动。

## 4. 代码改造与交接

采用 Kotlin 内置的 `LarpAdapter` 和 `DarnerAdapter`。适配器识别本地安装、枚举官方入口、定位档案、生成启动计划并解析发行包。公共层负责 UI、任务调度、存档库、备份、进程和窗口确认。

| 位置 | 建议改造 |
| --- | --- |
| [Library.kt][lib]、[EngineLibrary.kt][library] | 保留原子保存与有界扫描。分开记录转译器、所选安装 ID 和 LarpCity 脚本选择。受管目录名记录版本、变体和身份散列。外部 Darner 路径单独登记，LarpCity 按程序文件清单的摘要复用副本。 |
| [Pages.kt][pages]、[Views.kt][views]、[TransferViews.kt][transfers] | 启动页仅在有多个官方入口时展示选择器。按转译器更新按键提示、目录按钮、发布页链接、安装失败提示。移除旧画面控件和相关文案。 |
| [LauncherState.kt][state]、[Translator.kt][translator] | 将 `playArguments`、DLSS 查询、旧预编译改为执行两种明确的计划，即 LarpCity 官方 CMD 和 Darner 无参 EXE。保留通用错误处理，删除旧转译器专用分支。 |
| [LaunchPreparation.kt][prepare]、[DownloadCenter.kt][center] | 点击时冻结选择代次、目标安装或包、游戏、官方入口与档案。下载、扫描、查询完成时校验身份。切换目标只撤销本次自动启动，原任务继续，旧回调不能覆盖选择。 |
| [launch-game.cpp][native]、[LauncherInstance.kt][instance] | 官方脚本需要识别真实的游戏进程。实例锁随 JVM 退出而释放，独立助手继续持有 game.lock。 |

**启动顺序**

1. 核对入口和游戏 → 经确认补齐缺失项 → 复核选择 → 沿用 `PrivateTransferGate` 排空下载与做种，确认专用 qBittorrent 停止 → 取得档案锁并完成备份检查 → 调用选定的官方入口。
2. LarpCity 从确定的包根执行固定脚本名。不要把玩家提供的路径拼成 Shell 命令。用 Windows 作业对象限定本次脚本及其子进程，核对实际映像路径。脚本控制台和 `pause` 不用于判定游戏窗口就绪。Darner 直接以独立控制台启动，处理自重启，预载进程不接管游戏身份。
3. 只接受已确认游戏 PID 对应的可见窗口。匹配[Darner 窗口][d-host]或[LarpCity 窗口][l-host]，复用游戏窗口时检查对应的 [Darner][d-meter] 或 [LarpCity][l-meter] 帧统计标题。沿用稳定 2 秒的观察期，排除控制台、档案选择框和预加载窗口。180 秒提示继续等待或停止前台监视，不终止游戏。
4. 启动器可在窗口确认后退出。独立助手保守地保持档案锁，直到作业中的所有进程退出，包括可能仍在等待按键的脚本控制台。下次启动前重新核对联接。不能仅依赖启动器单实例锁。外部手工启动可能绕开这把锁，发现占用或异常退出记录时先核对，不盲目恢复。

## 5. 在线安装与版本切换

[Releases.kt][releases] 允许每个适配器从同一标签返回多个不同的安装包。只选择正式发布的附件。

| 来源 | 识别与安装 |
| --- | --- |
| [Darner][d-rel] | 本标签只有 `darner.exe`。检查文件头后放入独立版本目录。发布说明按替换旧程序描述，新目录的独立启动能力需验证。不能覆盖用户手动导入的旧包。 |
| [LarpCity][l-rel] | 只选 3 个 Windows FULL 包。NVIDIA 文件名以 `-windows-FULL.zip` 结尾，本版 AMD、Arc 分别为 `-amd-windows-amd-FULL.zip`、`-arc-windows-arc-FULL.zip`。完整匹配名称并核对包布局。Arc 适用范围按该版说明为 B 系列。首版不套用 UPDATE，不选 Linux 或预发布。 |

- [ReleaseTransfer.kt][transfer] 保留续传、重试和文件锁。转译器和[启动器自身更新][updates]使用各自仓库，按相同优先级在 GitHub 官方与 gh-proxy.com 之间最多尝试两轮。下载时不读取发布方摘要或请求校验表。保留文件格式、分段、ZIP 内容及启动器内置版本检查，原位替换另用本地清单。
- [ReleaseWorkspace.kt][workspace] 的索引及目标目录纳入项目、版本、平台变体和资产身份。建议按 `engines/<id>/<variant>/<tag短名>-<身份散列>/` 布局。[ReleaseArchive.kt][archive] 分开处理单文件和完整 ZIP，保留所有权检查、路径限制和同卷无覆盖发布。
- 下载完成且选择未变时自动选用新版本，切换过项目或版本时保留玩家当前选择。启动前复核游戏、入口和关联存档。LarpCity 使用启动器内各运行包的配置和缓存，Darner 使用启动器为子进程指定的数据路径。回退转译器版本不自动回退游戏进度。

## 6. 分步验收

2026-12-13 已完成离线单元与集成测试、三个官方入口的模拟窗口测试、发布包清单和离线导入检查。下表为整体验收目标。真实上游、游戏、长时间运行、异常断电、联网下载与跨盘清理仍需单独实测。

| 阶段 | 验收条件 |
| --- | --- |
| ① 入口与选择 | 两个项目和同版变体无混淆。Darner 无参数、无主机选择器。LarpCity 两个脚本原样执行，X 入口能沿用菜单保存的 Series S。游戏路径冲突不能启动错副本。无画面设置页，无旧转译器入口。保留原名称、图标与界面品牌，核对三个仓库和 B 站链接、打赏页及 QQ 群邀请。 |
| ② 进程交接 | 覆盖中文和空格路径、脚本多级子进程、控制台暂停、Darner 自重启、预载、错误 PID、超时和关闭启动器。确认第二次启动无法同时写入同一档案。 |
| ③ 存档 | 用测试档完成 Darner → LarpCity → Darner 读档和新建存档。覆盖两个已有进度、非主档案、备份失败、联接失效、F1 导入、断电恢复、解绑与旧版回退。确认原有配置未被启动器改写。 |
| ④ 安装回归 | 用发布元数据验证 1 个 EXE 和 3 个 FULL。覆盖来源切换、响应截断和格式错误、暂停续传、版本并存、切换时旧回调、删除安装不影响存档库、游戏管理与启动器自更新。 |
| ⑤ 便携清理 | 在全新 Windows 测试用户下对比启动前后的写入。覆盖首次运行、两种转译器、外部导入、跨盘游戏下载、暂停续传、自更新、只读路径和退出。验证原包未被改动、运行数据未进入发行包、更新不丢档。测试副本整目录删除后，外部原包能独立使用，无指向已删除目录的联接。单独列出无法重定向的系统或上游写入。 |
| ⑥ 缓存隔离 | 用同一转译器的两个版本和同版不同显卡包验证占用统计。单独清理一项后，其他缓存、统一存档、备份和外部原包均保持不变。 |

基于[现有测试][tests]调整回归，离线命令为 `gradlew.bat --offline test verifyPackageInput`。Windows 原生进程、目录联接和真实的双向读档需单独验证。

[d-bare]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/apps/darner/src/bare_start.rs#L19-L37
[l-menu]: https://github.com/larpcity/larp/blob/v1.3.1/crates/larp-hle/src/settings.rs#L670-L685
[l-setup]: https://github.com/larpcity/larp/blob/v1.3.1/docs/setup-and-quickstart.md#L44-L47
[d-examples]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/docs/launchers/README.md
[l-examples]: https://github.com/larpcity/larp/blob/v1.3.1/docs/launchers/README.md
[d-save]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/docs/setup-and-quickstart.md#L105-L121
[l-save]: https://github.com/larpcity/larp/blob/v1.3.1/docs/setup-and-quickstart.md#L116-L128
[d-profiles]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/profiles.rs#L1-L13
[d-game-settings]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/save_share.rs#L28-L37
[d-import]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/save_share.rs#L355-L415
[instance]: ../src/main/kotlin/launcher/LauncherInstance.kt
[d-rel]: https://github.com/tyr0nsur/Darner/releases/tag/v2026.12.12.02
[l-rel]: https://github.com/larpcity/larp/releases/tag/v1.3.1
[d-main]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/apps/darner/src/main.rs#L274-L435
[d-run]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/apps/darner/src/run.rs#L106-L117
[d-folders]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-core/src/folders.rs
[d-log]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/apps/darner/src/play_log.rs#L21-L36
[d-profile]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/apps/darner/src/profile_pick.rs#L19-L43
[d-sdk]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/apps/darner/src/sdk_offer.rs#L264-L300
[d-restart]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/apps/darner/src/heap_offer.rs#L27-L109
[d-preload]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/apps/darner/src/preload/start.rs
[d-keys]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput.rs#L645-L650
[l-keys]: https://github.com/larpcity/larp/blob/v1.3.1/crates/larp-hle/src/modules/gameinput.rs#L546-L557
[l-run]: https://github.com/larpcity/larp/blob/v1.3.1/apps/larp/src/run.rs#L91-L100
[l-config]: https://github.com/larpcity/larp/blob/v1.3.1/crates/larp-core/src/config.rs#L25-L30
[d-host]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-gpu/src/host.rs#L19211-L19236
[l-host]: https://github.com/larpcity/larp/blob/v1.3.1/crates/larp-gpu/src/host.rs#L19108-L19133
[d-meter]: https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-gpu/src/host.rs#L15340-L15350
[l-meter]: https://github.com/larpcity/larp/blob/v1.3.1/crates/larp-gpu/src/host.rs#L15302-L15312
[lib]: ../src/main/kotlin/launcher/Library.kt
[library]: ../src/main/kotlin/launcher/EngineLibrary.kt
[pages]: ../src/main/kotlin/launcher/Pages.kt
[views]: ../src/main/kotlin/launcher/Views.kt
[transfers]: ../src/main/kotlin/launcher/TransferViews.kt
[state]: ../src/main/kotlin/launcher/LauncherState.kt
[translator]: ../src/main/kotlin/launcher/Translator.kt
[prepare]: ../src/main/kotlin/launcher/LaunchPreparation.kt
[center]: ../src/main/kotlin/launcher/DownloadCenter.kt
[native]: ../native/launch-game.cpp
[releases]: ../src/main/kotlin/launcher/Releases.kt
[transfer]: ../src/main/kotlin/launcher/ReleaseTransfer.kt
[updates]: ../src/main/kotlin/launcher/LauncherUpdates.kt
[workspace]: ../src/main/kotlin/launcher/ReleaseWorkspace.kt
[archive]: ../src/main/kotlin/launcher/ReleaseArchive.kt
[tests]: ../src/test/kotlin/launcher/
