# 用 VODKA 替换 Darner 的开发方案

2026-12-13 · 以启动器 v2.1.1 和 [VODKA v0.7.0](https://github.com/skuza-oss/vodka/releases/tag/v0.7.0) 为核对基线。设计已接入 v2.2.0 本地预览版。本文保留迁移依据和完整验收目标，实际完成范围见[验收记录](translator-adapters.md#验收边界)。

## 玩家看到的变化

1. 「启动」只列出 **VODKA** 和 **LarpCity**。新用户及上次选择 Darner 的用户默认显示 VODKA。上次选择 LarpCity 的用户继续使用原来的版本、显卡包和入口。
2. 选中 VODKA 后，选择游戏目录和转译器版本。主按钮显示「打开 VODKA」，旁边提示「在官方界面调整设置，点击 Play 开始游戏」。VIctory 每次同步路径，确认官方主窗口就绪后退出，后台守护继续持有存档锁。主机模式、画面、预编译、语言和输入选项由官方界面管理。
3. 必需组件缺失时自动补齐。可选组件从 VIctory 的「下载 → 下载列表 → VODKA 运行库」按需安装。安装组件和启用画面功能分开，玩家仍可使用官方 Runtimes 页面。
4. 「数据管理」提供通用档案选择、备份、恢复和导入导出。切换转译器沿用同一档案。游戏中先正常退出游戏，再关闭 VODKA 窗口。[官方窗口关闭事件](https://github.com/skuza-oss/vodka/blob/v0.7.0/launcher/src-tauri/src/main.rs#L525-L532)会调用[停止子进程](https://github.com/skuza-oss/vodka/blob/v0.7.0/launcher/src-tauri/src/process.rs#L922-L933)。

保留 VIctory 的品牌、侧栏、游戏文件管理、传输与做种、自更新来源和 LarpCity 原版脚本行为。不新增画面设置页，不把转译器或运行库打进启动器发行包。

## 开发顺序

| 阶段 | 交付结果 | 进入下一阶段前确认 |
| --- | --- | --- |
| ① 验证官方界面 | 在隔离目录验证双 EXE、便携配置、主窗口识别和后台持锁 | 不点 Play 也能完成交接，调整设置后再次打开只同步指定路径。先验证最容易影响架构的部分。 |
| ② 接入安装和运行库 | 支持在线选版、导入副本、依赖检测、自动补齐和可选组件管理 | 断网能用已就绪的版本，切换版本不会把组件装错位置。 |
| ③ 替换启动流程 | 切换适配器注册、档案选择和原生交接，移除旧入口 | 使用 v2.1.1 测试数据升级，旧档案可选，两端读写测试通过，LarpCity 两个入口行为不变。 |
| ④ 更新教程与交付检查 | 重写教程、更新截图、离线网页、打包和回归验证 | 对照第 6 节记录已通过和未通过的项目。实际发布单独安排。 |

## 1. 下载、安装与导入

| 位置 | 改动与边界 |
| --- | --- |
| [Translator.kt](../src/main/kotlin/launcher/Translator.kt)、[Library.kt](../src/main/kotlin/launcher/Library.kt) | 注册 `vodka` 与 `larp`。区分官方入口 `vodka-launcher.exe` 和游戏运行程序 `vodka.exe`。保存 `vodka.engine`，仅 LarpCity 读写 `larp.entry`。保留旧配置文件，忽略旧转译器程序路径和导入列表。 |
| [Releases.kt](../src/main/kotlin/launcher/Releases.kt)、[ReleaseTransfer.kt](../src/main/kotlin/launcher/ReleaseTransfer.kt)、[ReleaseArchive.kt](../src/main/kotlin/launcher/ReleaseArchive.kt) | 只匹配 `skuza-oss/vodka` 正式版的 `vodka-win64.zip`，不选安装器、源码和预发布。移除 Darner 的单 EXE 分支，复用 ZIP 校验、分段续传、暂存归属检查及同卷发布。VODKA 根目录直接包含两个 EXE，LarpCity 保留 `Larp/bin` 布局。启动器自更新单独验证。 |
| [EngineLibrary.kt](../src/main/kotlin/launcher/EngineLibrary.kt)、[EngineCache.kt](../src/main/kotlin/launcher/EngineCache.kt) | 以 `engines/vodka/windows/<版本或导入标识>/app/` 为运行目录。版本、缓存和配置按安装隔离。选择解压目录或其中任一 EXE 都定位到整包，核对两个 EXE、匹配的[构建标识](https://github.com/skuza-oss/vodka/blob/v0.7.0/scripts/build-release.ps1#L95-L109)和完整的 `shader-replace/`。单文件或混装包给出缺失项。 |

外部导入只复制核对过的程序、着色器、说明、许可和通过清单验证的运行库。排除外部游戏、档案、缓存、日志、配置、WebView 数据、模组和额外脚本。原包保持原样。没有可靠版本号时显示导入标识，不猜发行标签。安装与导入都先验证副本再登记，失败只清理本次拥有的暂存文件。

沿用 GitHub 官方和 gh-proxy 的下载优先级及重试规则。VODKA ZIP 按[同版校验表](https://github.com/skuza-oss/vodka/blob/v0.7.0/README.md#quick-start)核对唯一的同名条目，摘要不符不发布。下载页分别说明 VODKA、LarpCity 和启动器自更新的校验行为。下载任务保存原项目、版本与目标，切换选择后完成的旧任务不得替换当前选择或触发启动。

**版本选择**。已选本地版本优先。首次下载默认推荐通过下文实机验收的版本。v0.7.0 目前仅为适配基线，未实测前不标为已验证。没有已验证版时明确提示，由玩家选版。其他正式版照常可选，标注「待验证」。下载后、写配置前检查包结构、构建标识、配置字段和运行库要求。对能匹配既有适配规则的版本允许试用，提示未经实测。关键格式不兼容或依赖无法确认时给出具体原因和可切回版本，不套用旧清单覆盖文件。未知版本不运行包内脚本来推断依赖。

兼容性检查使用随 VIctory 发布的版本记录，分开记录「已实测构建」和「已知配置与依赖格式」。对新版本可只读比对包内运行库清单与已知清单，核对版本与文件名。不能从任意导入包读取下载地址并直接执行安装。配置的实际读写和窗口行为只能在实机确认。

**官方自更新**。引导玩家通过 VIctory 并排安装版本。VODKA 支持[原位更新、回退与重启](https://github.com/skuza-oss/vodka/blob/v0.7.0/launcher/src-tauri/src/updater.rs#L580-L609)。再次扫描时比对两份 EXE 的构建标识、摘要和安装记录。发生变化则显示「版本已变更」，暂停按旧身份写入组件或清缓存，提供重新识别并导入新副本的入口，保留原目录和进度。

## 2. 统一存档与升级

- 沿用 `launcher.properties` 中的 `profile`。从 `LauncherData/Saves/7952987A/<档案>` 枚举有效档案，保留主档案 `main` 和现有非主档案。若已登记档案丢失或目录不完整，显示恢复入口，禁止静默改选或新建空进度覆盖原选择。
- [ProgressStore.kt](../src/main/kotlin/launcher/ProgressStore.kt) 让两种运行副本都能切换档案。仅在启动前将本次副本的 `data/7952987A/saves`、`storage` 接入所选档案。核实旧联接与登记目标，备份旧档案及即将使用的进度，整对切换。第二个联接失败时恢复旧状态。设置、缓存和临时文件不共享。
- 保留旧安装、独立档案、缓存、已登记联接和备份。旧版已接入的进度直接沿用。独立存档由玩家选择含 `saves` 与 `storage` 的真实目录，确认来源和目标后复制导入，冲突先备份，不合并。只剩旧联接时引导选择对应的统一档案。仍可能写入统一库的旧进程纳入占用检查。
- 移动便携目录后，旧联接可能仍指向原位置。分别检查登记路径、实际目标和当前档案位置。三者不符时暂停启动，保留两边文件，提供从完整备份恢复到新副本的指引。禁止仅凭旧目录名自动重绑。
- VODKA 交接前核对游戏同级 `MicrosoftGame.config` 的 `Game/TitleId`，按[上游解析行为](https://github.com/skuza-oss/vodka/blob/v0.7.0/crates/larp-hle/src/runtime.rs#L97-L128)确认为 `7952987A`。文件缺失、解析失败或 ID 不符时提示重新选择完整游戏目录，在写档前停止。否则可能写入 `00000000` 等其他目录。
- 教程明确使用 VIctory 导入统一存档。[VODKA 自带导入](https://github.com/skuza-oss/vodka/blob/v0.7.0/launcher/src-tauri/src/save_import.rs#L283-L291)单独替换 `saves`，会拒绝已联接的目标。保留通用文件操作对重解析点的限制。

## 3. 运行库与首次启动

在 [LaunchPreparation.kt](../src/main/kotlin/launcher/LaunchPreparation.kt) 和 [LauncherState.kt](../src/main/kotlin/launcher/LauncherState.kt) 中，游戏和转译器齐备后增加 VODKA 专属检查。检查与下载在后台完成，先做只读兼容性检查，必需项就绪后再暂停其他任务、备份存档和启动官方界面。取消或更换版本、游戏、档案时使本次自动启动失效。已安装的组件允许离线使用。

| 必需项 | 缺失或异常时的处理 |
| --- | --- |
| [D3D12 Agility SDK 1.620.2](https://www.nuget.org/packages/Microsoft.Direct3D.D3D12/1.620.2) | 保留现有系统 D3D12 检查。另从微软 NuGet 自动补齐运行副本下的 `D3D12/D3D12Core.dll` 和许可，文件路径见[上游清单](https://github.com/skuza-oss/vodka/blob/v0.7.0/scripts/get-runtimes.ps1#L40-L51)。已安装文件缺失或格式异常时先提示修复，失败保留原件。 |
| [Microsoft Edge WebView2 Evergreen](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/distribution) | 检测用户级和系统级运行库。缺失时说明它是共享组件，删除便携版后仍保留。**仅在玩家同意后**下载微软官方安装程序，验证微软签名后安装，再检测。拒绝、安装失败或仍缺失时留在 VIctory，提供重试和微软下载链接，不改走命令行。 |

### 可选组件

按[官方 Runtimes 清单](https://github.com/skuza-oss/vodka/blob/v0.7.0/launcher/src-tauri/src/runtimes.rs#L55-L301)分组。每项展示用途、版本、状态、安装或修复操作。全部默认不勾选，只对当前安装生效。

| 用途 | v0.7.0 对应组件 | 目录 |
| --- | --- | --- |
| 手柄输入 | SDL3 3.4.20 | 程序根目录 |
| 超分辨率与光线重建 | NVIDIA DLSS 310.9.16、DLSS Ray Reconstruction 310.9.16 | `dlss/`，分开检查安装状态 |
| 超分辨率与帧生成 | AMD FidelityFX 2.4.0、Intel XeSS 3.0.2 | `fsr/`、`xess/` |
| 帧生成与低延迟 | NVIDIA Streamline 2.14.16、Universal MFG-Unlocker 1.7.3 | `streamline/`、`mfg/` |
| DLSS 加速 | DLSS INT8 Accelerator 0.4.3-bugfix2 | `dlss-int8/` |

新增运行库清单与安装模块，记录每项来源、版本、压缩包成员、目标文件和许可。9 个组件允许跨域 HTTPS 跳转，不设置目标域名白名单，也不比对固定 SHA-256。优先复用 [DownloadCenter.kt](../src/main/kotlin/launcher/DownloadCenter.kt) 的受管任务，增加运行库任务类型，与转译器 ZIP 区分。按组件依次下载、暂存、提交，失败可单项重试。区分 GitHub 附件、固定提交文件和微软来源，避免将 NuGet 或微软安装器发往 GitHub 代理。

安装前检查官方界面与游戏均已退出，提交时持锁复核目标版本。只替换清单内文件，不能整目录替换共享的 `dlss/` 或根目录。下载或解压失败时保留原件，提交失败回滚本项。重新进入页面时识别官方界面已安装的组件。可选项失败不妨碍基础启动，不自动更改画面设置或系统驱动。

## 4. 路径同步与窗口交接

**自动同步**。在运行副本内首次创建 [`vodka-portable.txt`](https://github.com/skuza-oss/vodka/blob/v0.7.0/launcher/src-tauri/src/main.rs#L488-L517)。[官方配置](https://github.com/skuza-oss/vodka/blob/v0.7.0/launcher/src-tauri/src/config.rs#L287-L330)已有 `launcher-config.json` 时优先读它，单靠环境变量无法保证同步。每次打开前只合并下表中的四个字段，使用绝对路径。

| `launcher-config.json` 字段 | VIctory 提供的值 |
| --- | --- |
| `paths.gameDir` | 所选 `game_scarlett_master.exe` 的父目录 |
| `paths.larpExe` | 本版 `app/vodka.exe` |
| `paths.dataDir` | 本版 `app/data`，下一级由游戏 ID 区分 |
| `paths.cacheDir` | 本版 `app/cache`，与缓存登记路径一致 |

新配置预设副本内可用的 `paths.bindings`，避免官方程序[回退到游戏目录写入键位](https://github.com/skuza-oss/vodka/blob/v0.7.0/launcher/src-tauri/src/process.rs#L443-L464)。后续保留自定义键位、着色器、模组、主题、语言、画面和未知字段。只在有差异时备份原配置、同目录暂存、原子替换并回读。配置损坏或检测到并发改动时保留原文件并停止，给出路径与恢复办法。打开日志定位本版 `app/logs/launcher.log`。

**交接顺序**。

1. 固定当前版本、游戏和档案，完成必需项检查。沿用 `PrivateTransferGate` 暂停传输和做种，确认专用下载器已退出。持 `GameLock` 复核路径、登记缓存、备份并绑定档案、同步配置。失败时恢复操作界面。
2. [native/launch-game.cpp](../native/launch-game.cpp) 增加 VODKA 官方界面入口。在运行副本目录启动 `vodka-launcher.exe`，不传游戏运行参数。先取得 `game.lock` 再创建进程，纳入 Windows 作业对象。LarpCity 仍执行原版脚本并等待游戏窗口。
3. 仅当作业内选定路径的 GUI 进程出现稳定可见的 [VODKA 主窗口](https://github.com/skuza-oss/vodka/blob/v0.7.0/launcher/src-tauri/tauri.conf.json#L12-L23) 时报告就绪。排除错误对话框、WebView 子进程和其他实例。VIctory 随后正常退出，无需等待 Play。超时、提前退出或创建失败须留在 VIctory 提示原因，禁止重复拉起。
4. 守护进程独立持锁，覆盖玩家停留设置页、连续多次 Play、游戏退出后返回官方界面、官方界面重启和后台写盘。作业内全部进程结束才释放。运行时禁止并发切档、恢复、清缓存、替换运行库或再次启动。不能因 VIctory 退出而关闭官方窗口。

**交接后的限制**。官方界面允许玩家再次改路径，VIctory 退出后无法约束当次 Play。打开前提示用户在 VIctory 更换游戏与档案。下次打开自动恢复四个路径，保留临时路径中的进度，提示手动导入，不自动合并。一次官方窗口会话内多次 Play 只在交接前备份一次，下一次交接再检查变化。

## 5. 教程、界面与打包

| 位置 | 交付内容 |
| --- | --- |
| [新手指南](getting-started.md)、[启动器说明](launcher-reference.md) | 按「选版本 → 准备组件 → 打开官方界面 → Play → 正常退出」编写，说明首次设置、切换语言、运行库修复、日志位置、档案切换、旧进度导入及多版本更新。注明 RTX 为上游测试配置，AMD RDNA 2 及以上处于实验阶段，Intel 尚未验证。 |
| `docs/controls/vodka.md` | 替换旧键鼠文稿。按[官方默认映射](https://github.com/skuza-oss/vodka/blob/v0.7.0/launcher/src-tauri/src/bindings.rs#L115-L182)和[操作说明](https://github.com/skuza-oss/vodka/blob/v0.7.0/README.md#native-pc-keyboard--mouse-controls)核对步行、互动、驾驶、地图和小游戏。突出默认开启键鼠、F6 切换光标锁定、F9 性能面板、F10 设置与改键。 |
| [按键对照](controls/README.md)、[手柄](controls/gamepad.md)、[飞行](controls/flight.md) | 更新 VODKA 一列、Xbox 与 PlayStation 识别、SDL3 排查、触摸板和飞行操作，复核跨文档链接。保留 LarpCity 专属说明。 |
| [GuideBook.kt](../src/main/kotlin/launcher/GuideBook.kt)、[GuideViews.kt](../src/main/kotlin/launcher/GuideViews.kt)、[GuideHTML.kt](../src/main/kotlin/launcher/GuideHTML.kt) | 按当前转译器定位教程，保留搜索、设备筛选和浏览器阅读。章节跳转与标题、手柄列筛选与表头同步。打开教程不改变启动选择。 |
| [Pages.kt](../src/main/kotlin/launcher/Pages.kt)、[TransferViews.kt](../src/main/kotlin/launcher/TransferViews.kt)、[Community.kt](../src/main/kotlin/launcher/Community.kt) | 更新启动提示、下载失败指引、组件状态、档案选择和关于页仓库。同步 README 与五张截图、适配说明、NOTICE 当前支持项、便携包说明，保留真实历史记录。 |
| 构建与检查 | 同步 `build.gradle`、`scripts/public/package.ps1`、`scripts/ee-ci/launcher-members.txt`、`scripts/public/checks/CheckLocalImport.java`。核对新模块、测试和资源都在对应清单内，重新编译原生辅助程序。 |

## 6. 验收与回退

| 检查 | 通过标准 |
| --- | --- |
| 安装和版本 | `EngineLibraryTest`、`ReleaseTransferTest`、`ParallelReleaseTest` 覆盖两个 EXE 混版、缺失着色器、校验表错误、损坏 ZIP、断点续传、重复导入、官方原位更新和旧下载回调。原包及其他版本保持原样。 |
| 组件 | 用离线样本逐项验证必需与 8 个可选组件的路径、跨域下载、修复、回滚和重试。分别模拟 WebView2 已有、同意、拒绝、验证失败和安装后仍缺失。联网验收另核对官方 Runtimes 实际识别结果。 |
| 配置和交接 | `LaunchPreparationTest`、`LaunchOptionsTest`、`LauncherHandoffTest` 加原生模拟窗口。覆盖中文与空格路径、移动便携目录、旧配置与未知字段、错误 TitleId、错误 PID、弹窗、超时、关闭与重启。断言只启动一次官方界面，未自动点 Play。 |
| 进度 | `ProgressStoreTest` 用真实 NTFS 联接验证主档案、非主档案、缺失目录、冲突、切换中断、恢复与旧进程占用。用隔离测试进度实测 VODKA → LarpCity → VODKA 双向读写，检查后台保存完成、其他档案未变化和 Windows 作业锁释放。 |
| 界面和包 | `GuideBookTest`、`PageLayoutTest` 检查章节跳转、搜索、离线网页、两种设备筛选和 100%／125%／150% 布局。核对旧入口、教程与失效链接已清除。运行下列离线检查，再按[公开包说明](../scripts/public/BUILD.md)验证干净便携包、源码清单及从 v2.1.1 的隔离升级。 |

```powershell
.\gradlew.bat --offline test verifyPackageInput
.\scripts\build-native.ps1
```

普通构建和离线测试不得启动游戏、P2P、外部安装程序或修改系统设置。正式版标为「已验证」前，须单独记录真实官方界面交接、组件安装、游戏读写与退出结果，注明验证过的系统和显卡范围。模拟窗口通过不能代替实机结论。

**回退**。组件失败只回滚本项，配置同步失败恢复原配置，联接失败恢复原档案目标。VODKA 不可用时可选回已安装的兼容版本或 LarpCity。若需退回旧启动器，先退出整组进程、导出当前进度，使用保留的旧版程序与配置。旧版未识别的转译器选择需重新指定。回退程序不自动回退存档。需要恢复历史进度时由玩家选择备份，先保留当前进度。
