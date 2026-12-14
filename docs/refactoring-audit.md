# VIctory 代码审计与重构记录

## 范围和基线

2026-12-14 以 v2.2.0 显卡匹配预览版为基线。该版含未提交的 VODKA、缓存继承和显卡匹配改动。已核对工作区源码、文档和打包输入与预览构建副本一致。原测试报告共 159 项，无失败或跳过。下表行号对应重构前代码。

本轮审查覆盖 Kotlin 业务和测试代码、Windows 原生工具、打包与升级脚本。审查重点是状态切换、重复规则、失败处理、玩家确认和旧数据读取。未通过静态检查推断硬件兼容性或真实游戏表现。

## 旧逻辑影响清单

| 入口 | 移除后可能受影响的玩家 | 处理决定 |
| --- | --- | --- |
| Library.kt 27，旧 AppData 配置复制 | 目录内没有配置的老安装可能丢失路径和档案选择 | 保留仅首次迁移，原件不动 |
| Library.kt 52，未知转译器选择 | 上次用 Darner 的玩家需要默认入口 | 已是通用 VODKA 回退，无 Darner 专用迁移可删 |
| ProgressStore.kt 24，旧进程检查 | 老运行副本可能仍在写同一份存档 | 保留，不能仅凭不再提供下载就移除 |
| LauncherState.kt 450，下载包偏好 | LarpCity 已按会话处理，VODKA 只有一个 windows 包，旧键无读取方 | 停止无效写入，不删除已有配置 |
| native/gpu-probe.cpp，无参模式 | 旧诊断调用者可能仍使用原输出 | 保留无参输出及工具文件名，新协议单独测试 |
| Torrents.kt 75，PrivateQbit.kt 160，TorrentOwnership.kt 137 | 已完成的旧安装可能无法关联，旧下载会话和 Qt 锁可能无法恢复 | 保留现有识别边界，旧的半成品不能自动当成受管目录 |
| SeedPolicy.kt 170，旧 v1、v2 记录 | 影响上传限速、累计统计、分项授权和重新授权提示 | 在读取时转换，v1 不推断新的授权，v2 保留分项统计和禁用状态 |
| ReleaseWorkspace.kt 25，ReleaseTransfer.kt 209 | 切换版本时未完的转译器 ZIP 可能无法续传 | 沿用原暂存、单流和分段记录，不能用文件长度推断完成 |
| LauncherUpdates.kt 及 apply-update.ps1 | 旧启动器可能无法识别新包或回滚覆盖更新 | 保留包名、入口、内置版本、锁、完整清单和回滚语义 |

## 按风险排列的发现

| 范围与定位 | 问题与取舍 | 验收依据 |
| --- | --- | --- |
| 高 · LauncherState.kt 112、371、787–1036 | 准备流程分散在回调和布尔字段中。一次点击应有唯一的阶段、选定文件和取消边界。调度去重与业务阶段分别处理 | 确认期间回调、取消后旧回调、已有传输、运行库重查、失败停止 |
| 高 · LauncherState.kt 408–534，LarpGpu.kt | 显卡、版本查询和本地扫描会以任意次序完成。手选和已选本地是两个不同决定 | 乱序、手选刷新、切换两次、离线、无相应包，不能改变已选程序 |
| 高 · ProgressStore.kt，EngineCache.kt，CacheInheritance.kt | 存档恢复和清理必须再次核对操作目标。缓存继承失败允许继续，存档校验失败必须停止 | 档案独立、成对恢复、清理后不再继承、旧版缓存完整 |
| 高 · Transfer.kt，DownloadCenter.kt，TorrentPartsSession.kt | 暂停、发布、清理存在跨线程顺序要求。保留提交边界和一次性清理，不能合并不同来源的进度 | 取消与发布互斥、同任务重试、两分项独立、退出前排空 |
| 中 · EngineLibrary.kt 32–112，ReleaseArchive.kt 92 | 目录结构、导入入口和安装检查在多个地方按转译器分支。扫描还会静默跳过损坏包 | 同一布局供下载、扫描和导入使用。坏包留下诊断，其他版本仍可用 |
| 中 · Releases.kt 181，VodkaRuntime.kt 213 | HTTP 请求同时用多个布尔值和 URL 字符串推断用途 | 显式区分元数据、发行附件、组件和 WebView2，维持各自来源、跳转和校验规则 |
| 中 · TorrentFiles.kt，ReleaseWorkspace.kt | 25 个文件依赖以 BT 命名的公共读写。通用文件操作与载荷相对路径约束混合 | 分离公共读写，保留联接拒绝、原子写入、路径限制和发布异常语义 |
| 中 · HostDialogs.kt，LauncherState.kt 470、898 | 导入程序和发现存档连续询问。拒绝 WebView2 后还要再次决定是否打开官网 | 提供一次明确选择，取消无操作。真正替换进度前保留独立确认 |
| 中 · native/launch-game.cpp，private-qbit.cpp，两个 package.ps1 | 两个打包入口重复声明 JDK 模块和工具清单。游戏守护和下载进程的生命周期不同 | 统一打包输入，保留 UTF-8 清单、守护持锁与下载器退出验证 |
| 低 · Pages.kt、GuideViews.kt、社区及说明文档 | 单纯按行数拆 UI 收益有限。提示文案若与行为分离会过时 | 更新受影响的说明，保留原导航、布局和教程链接测试 |

## 执行原则

按业务边界分批修改。优先使用现有适配器、文件计划和传输控制器。用户确认期间可能有异步回调，写入前和确认后的检查有不同作用。保留系统组件安装、覆盖存档、删除文件、做种授权与原位更新的明确决定。

## v2.3.0 本地预览的改动

按 v2.2.0 预览快照对比，`LauncherState.kt` 从 1,124 行减到 790 行。Kotlin 主代码从 53 个文件、9,817 行变为 64 个文件、10,213 行，净增 396 行。统计包含注释和空行，不含测试。新增代码主要用来表示任务各阶段、拆分职责和复核确认内容，仍然由 `LauncherState` 协调各模块。没有新增框架或外部依赖。

| 工作 | 变更与边界 |
| --- | --- |
| 查询和选择 | [EngineController](../src/main/kotlin/launcher/EngineController.kt) 管理发行列表、显卡匹配和本地扫描。每类查询通过 [LatestRead](../src/main/kotlin/launcher/BackgroundTasks.kt) 只接收最新结果。显卡检测每次会话最多一次。手选下载包和选中已安装程序独立。 |
| 启动与取消 | [LaunchCoordinator](../src/main/kotlin/launcher/LaunchCoordinator.kt) 让阶段和待执行回调归属单次点击。弹窗期间的回调不会重复发起确认。运行库安装成功时重查实际文件，取消启动保留既有下载。 |
| 确认与授权 | [LaunchRequest](../src/main/kotlin/launcher/LaunchPreparation.kt) 汇总本地建议和待下载项，允许只选用程序。导入时可选只导入程序或继续对比存档。WebView2 缺失时一次提供安装、访问官网和取消。确认结束后复核路径、任务和选择，保留覆盖进度、系统安装、上传授权和原位更新的独立决定。 |
| 转译器 | [TranslatorAdapter](../src/main/kotlin/launcher/Translator.kt) 统一管理目录布局、导入、包检查、版本识别和启动前检查。无法读取的版本在日志中列出路径与原因。VODKA 不指定默认语言，LarpCity 保留两个官方脚本入口。 |
| 传输与更新 | `DownloadController` 管理任务与选择的对应关系，`UpdateController` 管理启动器版本和更新暂存。用 [HttpContent](../src/main/kotlin/launcher/DownloadHttp.kt) 明示请求用途。各类请求沿用原有跳转和校验规则。保留分项传输、暂停、提交与清理的既有顺序。 |
| 存档与缓存 | [ProgressStore](../src/main/kotlin/launcher/ProgressStore.kt) 导入时先备份来源，替换时备份当前进度，避免同次导入重复备份。若确认期间或准备切换时发现当前进度变化则停止。数据概览和运行库状态分别由 `DataController`、`RuntimeController` 刷新。缓存仍只在首次使用且为空时向上继承。 |
| 文件与兼容 | [LocalFiles](../src/main/kotlin/launcher/LocalFiles.kt) 提供通用本地读写、原子保存和私有目录清点。保留 Windows 载荷路径校验。旧做种记录集中在 `SeedPolicyStore` 读取时转换。未清除旧键、旧程序或任何用户目录。 |
| 进程与打包 | [PrivateTransferGate](../src/main/kotlin/launcher/PrivateTransferGate.kt) 等待传输和做种收尾，再核查专用进程。[EngineHandoff](../src/main/kotlin/launcher/EngineHandoff.kt) 负责持锁准备和等待窗口。两个原生工具共用句柄管理，进程生命周期仍分别处理。两个打包入口共用 [Launcher-Image.ps1](../scripts/public/support/Launcher-Image.ps1)，保留各自的依赖检查。 |

## 验收记录

- `gradlew.bat --offline verifyPackageInput test` 通过 171 项，无失败、错误或跳过。新增 12 项，包括 [启动流程](../src/test/kotlin/launcher/LaunchFlowTest.kt) 8 项、存档 2 项、损坏副本诊断 1 项、确认框布局 1 项。另检查了 335 和 540 两种宽度下的确认框。
- 三个原生工具构建成功。完整 ZIP 通过 `scripts/public/test-offline.ps1`，包含 431 个文件。两份源码包通过 `scripts/ee-ci/pack-sources.py --check`。
- 隔离桌面清空 Java 环境变量并从 PATH 移除 Java。完整包从含中文、韩文和空格的目录打开主窗口并正常退出。额外的 Java 测试程序使用独立 JDK，类路径使用逐字节相同的 JAR 副本，避开该 JDK 对韩文路径的解析限制。
- 在 v2.1.1 正式版和 v2.2.0 显卡匹配预览版的独立副本中使用旧版更新器和本地 ZIP 测试暂存与替换。两次升级后 431 个文件均与新包逐字节一致。旧配置、测试进度、备份、原转译器目录及额外文件保留。未执行线上更新、退出和自动重启的完整串联。
- 真实 NVIDIA RTX 3060 Laptop GPU 搭配受控发行列表测试默认推荐、手选 Intel、切换、重启、目标厂商缺包及本地优先。AMD、Intel 和混合显卡只做模拟验证。
- 用预览包代码导入 VODKA v0.7.0，离线安装 D3D12 Agility SDK 1.620.2 并同步路径。用包内守护程序打开隔离副本的官方窗口，收到 READY，运行期间独占测试锁，关窗退出后可重新取得锁。LarpCity 两个入口用模拟窗口通过相同检查。
- 用旧预览版登记 VODKA v0.7.0 测试缓存，新版向 v0.7.1 复制约 16 MiB 的着色器与管线数据。验证旧副本独立、无关目录未复制、清理后不再自动补回。

尚未在真实游戏中验证存档往返、着色器命中率或显卡兼容性。本轮没有安装系统 WebView2、启动真实 P2P 任务或调整 VODKA 实机验证名单。现有下载和存档格式继续使用，后续若移除兼容读取，需先根据上面的用户影响决定迁移方式。
