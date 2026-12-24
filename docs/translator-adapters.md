# 转译器适配器与验收

[玩家说明](multi-translator.md) · [构建参考](launcher-reference.md) · [迁移设计与上游依据](vodka-migration.md)

## 程序与下载

`Translator.kt` 注册 VODKA 与 LarpCity。`Library.kt` 保留 `launcher.properties` 中的游戏、档案和下载位置，按 `vodka.engine` 或 `larp.engine` 选用。旧程序路径不参与选择。`larp.entry` 仅适用于 LarpCity。

`Releases.kt` 按仓库和附件名列出正式版，以及 `bundles.txt` 指定的候选版。LarpCity v1.4-rc.3 的 AMD 和 Intel Arc 版本在文件名和 `BUILD.txt` 中将显卡标识放在 `-rc.3` 之前。安装后统一显示发行标签，继续通过 XSS 或 XSX 脚本启动。

`ReleaseTransfer.kt` 优先使用内置只读 ZIP，在线版本从各自的官方站下载到受管暂存。下载支持跨域 HTTPS 跳转，每次跳转都保留分段和续传请求头。内置文件留在 app/bundles，清理任务时只处理下载工作目录。`ReleaseArchive.kt` 检查路径、重复项、大小与 CRC，将通过检查的包同卷移动到安装目录。LarpCity 检查 FULL 包的显卡和版本。启动器自更新独立处理。

选用 LarpCity 后，`EngineController` 在后台并行查询版本和运行一次 `tools/gpu-probe.exe --adapters`。原生工具按 DXGI 高性能顺序列出硬件适配器。`LarpGpu.kt` 按 PCI 厂商 ID 匹配，缺少工具、超时或无法识别时默认 NVIDIA。手选的完整包只在当前会话生效，刷新时按发行标签和附件名重新定位。自动推荐按发行时间向前找同显卡包，启动时优先保留已选用的本地版本。

`VodkaPackage.kt` 对照两份程序内的构建标识、着色器和运行库清单，记录文件摘要。v0.7.0 还检查整套着色器摘要。下载和本地导入都保留 `shader-replace/` 下的全部普通文件和子目录结构。至少需要一个 DXIL 程序，DXIL 文件不能为空。资源扩展名和文件配对由 VODKA 解释。目录内的路径和文件摘要按原顺序规则记入安装记录，后续复查会识别新增、修改和缺失。目录外仍只导入已知程序文件、说明和符合基本格式的运行库，不复制用户缓存。结构和摘要检查不能证明第三方重打包来源可信，手动导入只应使用官方发行包。

[VODKA v0.7.2](https://github.com/skuza-oss/vodka/releases/tag/v0.7.2) 的四个优化着色器随包提供 `.cbvs`、`.srvs`、`.tsrvs` 和 `.tuavs` 绑定信息。升级或导入时保留完整资源目录。玩家生成的 `cache/shaders` 和 `cache/pipelines` 仍由独立的缓存管理流程处理。

## 运行目录

| 位置 | 用途 |
| --- | --- |
| `engines/vodka/windows/<版本>/app` | 便携副本，运行 `vodka-launcher.exe`，由官方界面决定何时运行 `vodka.exe` |
| `engines/larp/<显卡包>/<版本>/app/Larp` | 原版 `series-s.cmd` 或 `series-x.cmd`，只在副本写入 `game-dir.txt` |
| `LauncherData/Saves/7952987A/<档案>` | 两款转译器的统一进度 |
| `LauncherData/Backups/7952987A/<档案>` | 成对备份和摘要 |

`VodkaConfig.sync` 在持锁时合并 `paths.gameDir`、`larpExe`、`dataDir` 和 `cacheDir`。首次建立便携标记和副本内的键位文件。新配置不指定语言，已有设置保留。路径有差异时先备份再替换，格式不兼容即停止。`EngineCache.kt` 仅清理归属可验证的缓存，程序摘要变化后需要重新导入。

`EngineCache.prepare` 在启动交接的游戏锁内复用 `LauncherData/Caches` 的登记记录。已有记录的副本不再继承，清理保留登记并移除来源说明。`CacheInheritance.kt` 只从同一适配器和显卡包中选取版本号严格更低、已有受管缓存的一个来源。下载的 VODKA 使用发行标签，导入时按需读取官方启动程序的产品版本资源。LarpCity 使用 BUILD.txt。无法比较的版本跳过。复制只读取 `cache/shaders` 和 `cache/pipelines`，先暂存再移动完整子目录，拒绝联接。中断后仅清理标识相符的私有暂存目录。

EngineComponents.kt 按版本目录和转译器类型安装内置组件。VODKA 的 D3D12 必需，其余 11 项可选，两个 NR 版本分别存放，保留旧版脚本中的 9 项兼容检查。LarpCity 支持 SDL3、Streamline、MFG Unlocker 和 OptiScaler。组件按清单提取、分项暂存和回滚。安装状态按 DLL 是否存在和基本文件头判断，不能确认来源或精确版本。WebViewRuntime.kt 检测 Evergreen 注册项。得到同意后检查内置安装程序的微软签名，安装完成后再次检测。

## LarpCity 的 NVIDIA Shader Heap

只有实际选中的 Windows NVIDIA FULL 在游戏锁内、存档绑定后、两个官方脚本之前执行一次。`gpu-probe.exe --larp-gpus` 每次重新枚举，排除软件、远程、间接显示和无渲染能力的适配器。使用 DXGI 专用显存，按 MiB 向下取整。唯一 NVIDIA 且其余都是确定的 UMA 核显时直接计算。多张 NVIDIA 或另有独显、架构不明时，玩家只为本次计算选择一张卡。无显存数据跳过。下载推荐与渲染设备选择均独立于此流程。

`ShaderHeap.kt` 采用 [LarpCity v1.3.1 的分档](https://github.com/larpcity/larp/blob/v1.3.1/crates/larp-hle/src/settings/recommend.rs#L293-L296)，低于 11000 MiB 用 1024 MiB，否则用 2048 MiB。VIctory 每次比较实际字节数，偏高也会覆盖。`larp-profile.exe` 使用 [NVAPI DRS](https://docs.nvidia.com/nvapi/group__drsapi.html) 查询运行副本完整路径，仅写入 [Shader Heap DWORD](https://github.com/larpcity/larp/blob/v1.3.1/apps/larp/src/nvprofile.rs)（0x001ABC0F）。未绑定时只读全局值，必要时为 larp.exe 新建应用配置。拒绝写入全局和基础配置。

相同值无需授权。共享配置先列出其他关联程序，其他版本的 larp.exe 不单独确认。仅助手通过 Windows runas 申请授权，重新核对路径、配置名、应用列表和原值，再提交一次。启动器以普通权限重新读回。关闭选择框、拒绝、冲突或失败都只跳过本次调整，状态栏和任务记录给出结果。修改会保留，删除便携目录也不会自动还原。只有退出整个启动器才会取消尚未开始的游戏启动。

## 存档与交接

1. `LauncherState.kt` 通过 `LaunchCoordinator` 跟踪每次启动。由 `LaunchFilePlan` 记录已选择的文件和在途任务，`LaunchRequest` 汇总需要玩家确认的下载。缺失组件下载结束后复查，暂停、取消、失败或切换选项取消自动打开。
2. `PrivateTransferGate` 等待传输暂停并确认专用下载器退出。`EngineHandoff` 在游戏锁内准备缓存和存档。VODKA 校验游戏目录内 `MicrosoftGame.config` 的 TitleId。`SaveLinks.kt` 核对 `data/7952987A/saves` 与 `storage` 的直接目标，按需修复缺失联接和登记记录。接入完成后检查当前档案的内容变化。
3. `native/launch-game.cpp` 取得 `game.lock`，挂起创建进程并纳入 Windows 作业后恢复。仅确认作业内选定程序的稳定可见窗口。VODKA 使用官方前端标题，LarpCity 使用游戏窗口。守护程序报告 READY 后继续等待所有进程退出。
4. 作业清空后守护程序继续持锁，调用随包的 `VIctoryLauncher.exe --backup-after-exit`，传入本次档案和转译器信息。该入口在初始化界面前验证守护进程，复核文件稳定性并使用 `SaveHistory.kt` 创建备份。守护程序等待检查结束才释放锁。更新时必须同时替换启动器 JAR 和守护程序。

## 验收边界

本地使用隔离目录检查导入、更新、两种转译器的档案联接、下载完整性与失败回滚。使用官方 v0.7.0、v0.7.1、v0.7.2 Windows ZIP 进行离线安装与导入，分别核对了 164、166、182 个着色器资源文件。旧版安装记录可复用。在 Windows 隔离桌面打开过官方 v0.7.0 和 v0.7.2 主窗口，检查了交接和关窗释放锁。已测试 D3D12 安装和 v0.7.0 的 SDL3 安装。未点击 Play。v3.0.0 完整包在隔离目录内验证了 v0.7.7 和三种 LarpCity v1.3.1 FULL 包的离线安装、全部组件安装及重复安装。共享运行库实际安装、可选组件在游戏中的效果、显卡兼容和真实游戏读写需独立测试。通过完整往返后才能将对应版本加入 `VodkaAdapter.verifiedTags`。
