// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.awt.Desktop
import java.awt.EventQueue
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal enum class Section { HOME, DOWNLOADS, DATA, TOOLS, ABOUT, DONATE }
internal enum class DataTab(val title: String) { SAVES("存档管理"), HISTORY("历史存档"), CACHE("版本缓存") }
internal enum class LaunchTab(val title: String) { START("启动"), GUIDE("新手指南"), KEYS("按键教程") }
internal enum class DownloadTab(val title: String) { LIST("下载列表"), PROGRESS("下载进度"), SETTINGS("下载设置") }

internal class LauncherState(val lib: Library, val dialogs: HostDialogs, val onExit: () -> Unit) : BackgroundTasks {
    private val workers = Executors.newCachedThreadPool { work -> Thread(work, "victory-worker").apply { isDaemon = false } }
    private var disposed = false
    private var started = false
    private var exiting = false
    private var finishing = false
    private var play: Play? = null
    var cacheProgress by mutableStateOf<CacheProgress?>(null)
        private set

    // During handoff ordinary commands are sealed. Skip only the copy, never the launch.
    fun skipCacheInheritance() = ui {
        if (cacheProgress != null) {
            play?.skipCache = true
            cacheProgress = null
        }
    }
    private val launchFlow = LaunchCoordinator(
        post = { action -> EventQueue.invokeLater { ui(action) } },
        advance = { p -> preparing(p) { advancePreparation(p) } },
        recheck = { p -> preparing(p) { checkLaunchRuntime(p, finalCheck = true) } }
    )
    private val preparation get() = launchFlow.current
    val preparingMessage get() = preparation?.message
    val canLaunch get() = interactive && busy == null && preparingMessage == null && !downloads.hasExternalWorking
    val downloads = DownloadCenter(::log, ::transferChanged)
    val unpack = UnpackController(this)
    val seeds = SeedCenter(toolsDir, stateDir, ::log)
    private val gate = PrivateTransferGate(downloads, seeds::quiesce, ::restoreSeeding) { done ->
        background({ PrivateQbit.ensureStopped(toolsDir, stateDir) }) { done(it.exceptionOrNull()) }
    }
    var seedingExpanded by mutableStateOf(false)
    var launchTab by mutableStateOf(LaunchTab.START)
    val guides by lazy { GuideReader(adapter) }
    var downloadTab by mutableStateOf(DownloadTab.LIST)
    var dataTab by mutableStateOf(DataTab.SAVES)
    var downloadMiB by mutableStateOf(lib.get("downloadMiB").toIntOrNull()?.takeIf { it in 0..2047 } ?: 0)
        private set
    private val catalogue = EngineController(lib.adapter, this, ::log, launchFlow::wake)
    val adapter get() = catalogue.adapter
    val scanning get() = catalogue.scanning
    val localVersions get() = catalogue.localVersions
    private var replacement: LauncherUpdateStatus.Ready? = null

    private var currentPage by mutableStateOf(Section.HOME)
    var page: Section
        get() = currentPage
        set(value) { ui { currentPage = value } }
    private var logVisible by mutableStateOf(false)
    var showLogs: Boolean
        get() = logVisible
        set(value) { ui { logVisible = value } }

    var status by mutableStateOf(if (lib.ready) "就绪" else "可导入已有文件，或从启动页自动准备。")
        private set
    var busy by mutableStateOf<String?>(null) // ONLY the launch/exit handoff, never an ordinary download
        private set
    val lookup get() = catalogue.lookup
    var downloadPriority by mutableStateOf(DownloadPriority.from(lib.get(DOWNLOAD_PRIORITY)))
        private set
    val versions get() = catalogue.versions
    val bundled get() = catalogue.bundled
    val larpSelection get() = catalogue.larpSelection
    val release get() = catalogue.release
    val releaseMessage get() = catalogue.releaseMessage
    val releaseLookupFailed get() = catalogue.releaseLookupFailed
    private val updates = UpdateController(this, downloads, ::log)
    val launcherUpdate get() = updates.status
    val switchingSource get() = updates.switching
    val canCheckLauncherUpdate get() = updates.canCheck
    val canInstallLauncherUpdate get() = updates.canInstall

    var logs by mutableStateOf("")
        private set
    var destination by mutableStateOf(lib.destination)
        private set
    var engine by mutableStateOf(lib.engine)
        private set
    var game by mutableStateOf(lib.game)
        private set
    var entry by mutableStateOf(larpEntry.selected(lib))
        private set
    private val data = DataController(lib, this, ::log)
    val profileId get() = data.profileId
    val store get() = data.store
    val lastBackup get() = data.lastBackup
    val history get() = data.history
    val profiles get() = data.profiles
    val caches get() = data.caches
    private val runtimes = RuntimeController(this)
    val runtimeStatus get() = runtimes.status
    val runtimeNote get() = runtimes.note
    private val transfers = DownloadController(downloads, catalogue, lib)
    private var managing by mutableStateOf(false)
    private val interactive get() = !disposed && !finishing && !gate.sealed && !managing
    private fun ui(action: () -> Unit) {
        if (!EventQueue.isDispatchThread()) { EventQueue.invokeLater { ui(action) }; return }
        if (!disposed) try { action() } catch (e: Exception) { reportFailure("操作", e) }
    }
    private fun command(action: () -> Unit) = ui { if (interactive) action() }
    override fun <T> background(work: () -> T, done: (Result<T>) -> Unit) = workers.execute {
        val result = runCatching(work)
        ui { if (!finishing) done(result) }
    }
    private fun log(message: String) = ui {
        val updated = logs + message.take(4000) + "\n"
        logs = if (updated.length > 48000) updated.drop(12000) else updated
    }
    private fun reportFailure(what: String, e: Throwable) {
        val message = e.localizedMessage ?: e.toString()
        status = "未完成：$what"; log("$status：$message")
        dialogs.message("$message\n请检查后手动重试。", status)
    }

    fun start() = command {
        if (!started) {
            started = true
            unpack.restore()
            gate.startup(::downloaderSweepFailed)
            catalogue.discover(); refreshEngines(); refreshData()
            if (Files.isRegularFile(exitBackupError, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                val message = LocalFiles.read(exitBackupError)
                log(message)
                dialogs.message(message, "上次退出时的存档提示")
                Files.deleteIfExists(exitBackupError)
            }
        }
    }
    private val sweepNotice = "正在核查独立 qBittorrent。核查结束后请重试。"
    private fun restoreSeeding() {
        seeds.restore()
        if (status == sweepNotice) status = "已完成下载器核查，可以重试。"
        launchFlow.wake()
    }
    private fun downloaderSweepFailed(error: Throwable) {
        launchFlow.clear()
        reportFailure("核查独立 qBittorrent", error)
    }
    // Manual P2P actions retry the sweep, not the operation itself.
    private fun p2pReady(): Boolean {
        if (!interactive) return false
        if (gate.available) return true
        status = sweepNotice
        gate.startup(::downloaderSweepFailed)
        return false
    }
    private fun handoffStatus(text: String) { busy = text; status = text }

    fun requestClose() = ui {
        if (exiting || finishing || managing) return@ui
        val launching = play
        val question = when {
            launching != null -> "退出启动器？已启动的转译器不会被终止；若尚未启动，将取消启动。"
            downloads.hasWorking || seeds.working -> "退出时将暂停下载和做种，并等待清理、安装收尾和外部任务结束。若有操作失败，将记录原因并保留剩余文件。是否退出？"
            preparation != null -> "退出将取消本次自动启动。是否退出？"
            else -> null
        }
        if (question != null && !dialogs.confirm(question, "退出启动器")) return@ui
        if (!disposed && !exiting && !finishing && (play == null || play === launching)) beginExit()
    }

    // Unexpected disposal still drains external tasks, commits, purges and active seed sessions.
    fun dispose() = ui { if (!exiting && !finishing) beginExit() }

    private fun beginExit() {
        exiting = true
        launchFlow.clear()
        handoffStatus("正在安全退出并保存传输进度……")
        val p = play
        if (p != null) {
            // Already sealed: use the outstanding drain/sweep/prepare/play callback; never launch a second barrier.
            p.detach = true
            cacheProgress = null
        } else beginHandoff()
    }

    private fun beginHandoff() {
        gate.seal(acceptIncompleteDrain = { message ->
            exiting.also { if (it) log("专用下载器已停止；退出时仍有传输操作未完成：$message") }
        }) { error ->
            when {
                error != null -> abortHandoff("停止传输", error)
                exiting -> {
                    try {
                        replacement?.let(LauncherReplacement::start)
                        finishSealed()
                    } catch (e: Exception) { abortHandoff("准备覆盖更新", e) }
                }
                else -> runPlay(checkNotNull(play))
            }
        }
    }
    private fun abortHandoff(what: String, e: Throwable) {
        play = null; exiting = false; busy = null; replacement = null
        gate.reopen() // if the sweep failed, no restore/producer until a new successful verification
        reportFailure(what, e)
    }

    private fun confirmOnUi(text: String): Boolean {
        var answer = false
        EventQueue.invokeAndWait { if (!exiting) answer = dialogs.confirm(text, "确认操作") }
        return answer
    }

    private fun compareOnUi(pair: SaveComparison): Boolean {
        var accepted = false
        EventQueue.invokeAndWait { if (!exiting) accepted = dialogs.compareProgress(pair) }
        return accepted
    }

    private fun shaderHeap(p: Play) = ShaderHeap(NvidiaProfile,
        select = { choices ->
            var selected: HeapGpu? = null
            EventQueue.invokeAndWait {
                if (!exiting && play === p) selected = dialogs.selectGpu(choices)
            }
            selected
        },
        confirm = { message ->
            var accepted = false
            EventQueue.invokeAndWait {
                if (!exiting && play === p) accepted = dialogs.choose(message, "共享 NVIDIA 驱动配置",
                    "确认修改共享配置") == DialogChoice.ACCEPT
            }
            accepted
        },
        report = { message -> ui {
            if (play === p && !p.detach) {
                log(message)
                handoffStatus(message)
            }
        } },
        detached = { p.detach })

    private fun runPlay(p: Play) {
        handoffStatus(if (p.adapter == VodkaAdapter) "正在备份进度并同步路径，随后等待 VODKA 官方界面。"
            else "正在核对存档并备份，随后等待游戏窗口。请留意官方控制台。")
        background({
            EngineHandoff.run(p, data.cache, ::confirmOnUi, ::log, shaderHeap(p),
                progress = { meter -> ui {
                    if (play === p && !p.detach && !p.skipCache) cacheProgress = meter
                } },
                notifySync = { previous -> EventQueue.invokeAndWait {
                    if (!exiting) dialogs.message(
                        "已恢复统一存档路径。原目录仍保留，若其中有其他进度，可稍后从「数据管理」导入。\n$previous",
                        "VODKA 数据目录已同步")
                } },
                timeout = { message -> ui { if (play === p && !p.detach) handoffStatus(message) } })
        }) { result ->
            val error = result.exceptionOrNull()
            if (!exiting && error != null) {
                abortHandoff("启动游戏", error)
                refreshData()
            } else finishPlayExit()
        }
    }

    private fun finishPlayExit() {
        exiting = true; handoffStatus("正在确认独立下载器已退出……")
        gate.verifySealed { if (it == null) finishSealed() else abortHandoff("退出前核查", it) }
    }
    private fun finishSealed() {
        check(gate.sealed && !downloads.hasWorking && !seeds.working)
        finishing = true; handoffStatus("正在结束版本检查……")
        unpack.dispose()
        seeds.dispose(); downloads.dispose()
        // No irreversible job/monitor/sweep is using this pool now. Bound network/probe timeouts permit drain.
        workers.shutdownNow()
        Thread({
            while (!workers.awaitTermination(1, TimeUnit.SECONDS)) { /* off EDT */ }
            val ready = launcherUpdate as? LauncherUpdateStatus.Ready
            if (replacement == null && ready != null) runCatching { LauncherReplacement.discard(ready) }
                .onFailure { log("更新暂存清理未完成：${it.message}") }
            EventQueue.invokeLater { disposed = true; onExit() }
        }, "victory-exit").apply { isDaemon = false; start() }
    }

    private fun transferChanged() {
        transfers.newFailure()?.let { if (interactive) status = it }
        launchFlow.onTransfers(downloads.rows) {
            status = "运行库安装未完成，自动启动已取消。请在下载进度页查看。"
        }
    }
    fun showDownloadCenter() = command { downloadTab = DownloadTab.PROGRESS; page = Section.DOWNLOADS }
    private fun refreshPaths() {
        destination = lib.destination; engine = lib.engine; game = lib.game
        runtimes.reset()
        refreshEngines()
    }

    fun refreshEngines() = command { catalogue.scan() }

    fun selectEngine(entry: LocalEngine) = command {
        if (entry !in localVersions || busy != null) return@command
        check(!entry.changed) { "版本已变更，请在「转译器位置」重新导入完整目录：${entry.folder}" }
        cancelPreparation()
        selectInstalledEngine(entry.exe)
    }

    fun selectAdapter(type: TranslatorAdapter) = command {
        if (adapter == type) return@command
        cancelPreparation()
        transfers.engineSelection++
        lib.set("translator", type.id)
        catalogue.switchTo(type)
        guides.follow(type)
        refreshPaths()
        catalogue.discover()
        status = "已切换到 ${adapter.title}。"
    }

    fun selectRelease(version: Release) = command {
        if (catalogue.select(version)) {
            cancelPreparation()
            transfers.engineSelection++
        }
    }

    fun selectEntry(choice: Choice) = command {
        if (choice !in larpEntry.choices || choice == entry) return@command
        cancelPreparation()
        lib.set(larpEntry.key, choice.value)
        entry = choice
    }

    fun choose(engine: Boolean) = command {
        cancelPreparation()
        val name = if (engine) adapter.binary else GAME
        val current = (if (engine) lib.engine else lib.game)?.parent ?: lib.destination
        val path = dialogs.select(current, "选择 $name 或它的所在目录", false) ?: return@command
        if (!interactive) return@command
        if (engine) {
            val original = resolveImport(adapter, path)
            val source = original.profile
            val managed = original.managedBy(engineRoot)
            val choice = if (managed) DialogChoice.ACCEPT else {
                val hasProgress = hasIndependentProgress(source)
                val message = buildString {
                    append("将转译器程序复制到 $engineRoot。原包保持不动，游戏和缓存不会复制。请只导入可信的官方包。")
                    if (hasProgress) append("\n\n发现存档 $source。可先对比进度，再决定是否导入。")
                }
                dialogs.choose(message, "导入 $adapter", if (hasProgress) "只导入程序" else "导入程序",
                    if (hasProgress) "导入并对比存档" else null)
            }
            if (!interactive || choice == DialogChoice.CANCEL || original.build.adapter != adapter) return@command
            transfers.engineSelection++
            manage("正在导入转译器", {
                val copy = importEngine(original)
                if (choice == DialogChoice.ALTERNATIVE) store.importPair(source, false, ::compareOnUi)
                copy
            }) { selectInstalledEngine(it.exe) }
            return@command
        }
        val exe = if (Files.isDirectory(path)) path.resolve(name) else path
        if (Files.isDirectory(path) && !executable(exe, GAME)) {
            checkProgramDirectory(path)
            if (!dialogs.confirm("该目录还没有 $GAME。将其设为游戏主程序的解压位置？\n$path", "选择游戏本体目录") || !interactive) return@command
        } else require(executable(exe, name)) { "此位置没有有效的 $name。请打开包含该文件的目录。" }
        lib.set("game", exe.toString()); refreshPaths()
        transfers.gameSelection++
        status = if (lib.ready) "文件已就绪。" else "已保存选择。缺失文件可在启动时补齐。"
    }
    fun useUnpackedGame() = command {
        val exe = unpack.game ?: error("未找到游戏主程序，请重新选择目录。")
        cancelPreparation()
        lib.set("game", exe.toString())
        refreshPaths()
        transfers.gameSelection++
        status = "已将解压结果设为游戏目录。"
        page = Section.HOME
        launchTab = LaunchTab.START
    }
    fun changeDirectory() = command {
        cancelPreparation()
        val path = dialogs.select(lib.destination, "选择下载和安装的父目录", true) ?: return@command
        if (interactive) { lib.set("destination", path.toString()); refreshPaths() }
    }
    fun resetDirectory() = command { cancelPreparation(); lib.set("destination", ""); refreshPaths() }

    fun setDownloadPriority(choice: Choice) = command {
        if (choice !in downloadPriorityOption.choices) return@command
        val next = DownloadPriority.from(choice.value)
        if (next == downloadPriority || updates.switching) return@command
        val accepted = updates.switchSource { result, restart ->
            result.onFailure { reportFailure("旧线路清理未完成，未切换下载源", it) }.onSuccess {
                lib.set(DOWNLOAD_PRIORITY, next.key)
                downloadPriority = next
                status = "启动器下载源已切换为${next.label}。"
                val offer = launcherUpdate as? LauncherUpdateStatus.Available
                if (restart && offer != null && interactive && canInstallLauncherUpdate) startUpdate(offer)
            }
        }
        if (!accepted) status = "正在完成更新或清理，暂时无法切换下载源。"
    }

    fun discover() = command { catalogue.discover(online = true) }

    fun checkLauncherUpdate() = command { updates.check() }

    fun installLauncherUpdate() = command {
        val offer = launcherUpdate as? LauncherUpdateStatus.Available ?: return@command
        if (!canInstallLauncherUpdate) return@command
        val update = offer.candidate
        val target = offer.target
        val priority = downloadPriority
        if (!dialogs.confirm("下载启动器 v${update.version}？\n\n${transfers.routeNotice(priority)}\n下载完成后再次确认，才会在当前目录覆盖更新：\n$target", "下载启动器更新")) return@command
        if (!interactive || priority != downloadPriority) return@command
        startUpdate(offer)
    }

    private fun startUpdate(offer: LauncherUpdateStatus.Available) {
        if (updates.install(offer, downloadPriority) { ready ->
            status = ready.message
            EventQueue.invokeLater { if (preparation == null) applyLauncherUpdate() }
        }) showDownloadCenter()
    }

    fun applyLauncherUpdate() = command {
        check(!unpack.active) { "请先完成解压，或到「工具」停止任务后再更新启动器。" }
        val ready = launcherUpdate as? LauncherUpdateStatus.Ready ?: return@command
        if (preparation != null || exiting) return@command
        if (dialogs.confirm("立即更新至 v${ready.version}？\n\n将暂停传输、退出启动器并在当前目录替换程序文件，完成后自动重启。配置、游戏和转译器不变。\n$installDir\n取消后本次会话仍可在下载列表更新，退出时清理暂存。", "确认覆盖更新") &&
            interactive && !exiting && launcherUpdate === ready && preparation == null) {
            replacement = ready
            beginExit()
        }
    }

    fun openReleasePage(launcher: Boolean) = command {
        val repo = if (launcher) LAUNCHER_REPOSITORY else adapter.site
        Desktop.getDesktop().browse(URI("$repo/releases"))
    }

    fun installEngine() = command {
        val version = release ?: return@command
        val dest = engineRoot; val selection = transfers.engineSelection
        if (downloads.occupied(DownloadKind.ENGINE) || !dialogs.confirm(
            "安装 ${version.name}？\n安装父目录：$dest\n不同版本分开保存，不改写旧版。\n\n" +
            transfers.releaseDownloadNotice(version),
            "确认转译器下载")) return@command
        if (!interactive || version !== release || selection != transfers.engineSelection) return@command
        if (startEngineDownload(version, selection)) showDownloadCenter()
    }

    private fun startEngineDownload(version: Release, selection: Long = transfers.engineSelection): Boolean {
        return transfers.startEngine(version, selection) { exe ->
            log("转译器已安装：$exe")
            if (interactive) {
                status = "${version.label} 已安装。"
                if (transfers.engineSelection == selection && version.build?.adapter == adapter) selectInstalledEngine(exe)
                else refreshEngines()
            }
        }
    }

    private fun selectInstalledEngine(exe: Path) {
        val selected = adapter.inspect(exe)
        require(selected.managedBy(engineRoot))
        lib.select(exe)
        refreshPaths()
        transfers.engineSelection++
    }
    private fun completedEngine(exe: Path) =
        downloads.rows.any { it.kind == DownloadKind.ENGINE && it.phase == DownloadPhase.DONE && it.installedPath == exe }

    fun useCompletedEngine(exe: Path) = command {
        if (!completedEngine(exe)) return@command
        cancelPreparation()
        val type = adapters.single { executable(exe, it.binary) }
        selectAdapter(type)
        selectInstalledEngine(exe)
        launchTab = LaunchTab.START; page = Section.HOME
    }
    fun openCompletedEngine(exe: Path) = command {
        if (completedEngine(exe)) Desktop.getDesktop().open(exe.parent.toFile())
    }

    private fun seedSlotFree() = !seeds.activePlan && !seeds.working
    fun installGame(part: SeedPart) = command {
        if (!p2pReady() || !seedSlotFree()) return@command
        if (downloads.occupied(DownloadKind.GAME)) {
            val row = downloads.rows.first { it.kind == DownloadKind.GAME }
            val state = row.parts[part]
            if (state != null && PartAction.ADD in state.actions) controlPart(part, PartAction.ADD)
            else if (state != null && PartAction.RESUME in state.actions) controlPart(part, PartAction.RESUME)
            showDownloadCenter()
            return@command
        }
        val dest = lib.destination
        val selection = transfers.gameSelection
        val dir = game?.parent?.takeIf { part == SeedPart.ARCHIVE && Files.isDirectory(it) }
        val limit = seeds.uploadMiB
        val down = downloadMiB
        val detail = when {
            part == SeedPart.GAME -> "只下载游戏文件。主程序 ZIP 已就绪时自动组装。"
            dir != null -> "只下载主程序，保留 ZIP 并自动解压到：\n$dir\n若已有同名游戏入口，将先备份再替换。"
            else -> "只下载并保留主程序 ZIP。已下载本体时自动组装；如有本地本体，请先在启动页选择程序目录。"
        }
        if (!dialogs.confirm("$detail\n下载位置：$dest\n\n${transfers.gameDownloadNotice(limit)}", "确认目录与 P2P 传输")) return@command
        if (!p2pReady() || !seedSlotFree() || downloads.occupied(DownloadKind.GAME) || dest != lib.destination ||
            limit != seeds.uploadMiB || down != downloadMiB || selection != transfers.gameSelection) return@command
        if (startGameDownload(dest, limit, selection, true, setOf(part), dir)) showDownloadCenter()
    }

    private fun startGameDownload(dest: Path, limit: Int, selection: Long = transfers.gameSelection, offerSeedPlan: Boolean,
                                  requested: Set<SeedPart> = SeedPart.entries.toSet(), dir: Path? = null): Boolean {
        return transfers.startGame(dest, limit, downloadMiB, requested, dir) { result, retainedZip ->
            if (!executable(result, GAME)) {
                status = if (Files.isDirectory(result)) "游戏文件已就绪，可下载游戏主程序。" else "主程序 ZIP 已保留，下载本体后会自动组装。"
                log("$status\n$result")
            } else {
                log("游戏已安装：$result")
                if (transfers.gameSelection == selection) {
                    lib.set("game", result.toString())
                    refreshPaths()
                    if (dir != null) retainedZip?.let { lib.set("importedProgramArchive", "$result\n$it") }
                }
                if (offerSeedPlan && dir == null && preparation == null)
                    EventQueue.invokeLater { command { if (preparation == null) offerSeedSettings(result) } }
            }
        }
    }
    fun archiveFor(exe: Path) = transfers.archiveFor(exe)

    private fun offerSeedSettings(exe: Path) {
        val zip = SeedInstall.archivePath(stateDir, exe)
        val retained = if (zip != null) "游戏本体和运行程序 ZIP 已安装。原始 ZIP 保留于：\n$zip" else "游戏已安装。未能确认此安装保留的原始 ZIP；不会使用不完整的做种来源。"
        val selection = if (game == exe) "" else "\n当前游戏选择未更改。如需分享此次安装，请先选择 $exe。"
        if (dialogs.confirm("$retained$selection\n\n自愿做种可将游戏本体和原始 ZIP 分享给其他下载者，帮助他们更快完成下载。节点和 tracker 可见你的 IP，并会占用上传带宽。仅分享有权分发的内容。\n\n是否查看做种设置？打开设置不会授权上传；取消不会启用做种。", "安装完成 · 自愿分享") && interactive) {
            downloadTab = DownloadTab.SETTINGS; page = Section.DOWNLOADS; seedingExpanded = true
        }
    }
    /** Scope commands to the captured installation, not the download directory currently shown in settings. */
    fun controlPart(part: SeedPart, action: PartAction) = command {
        val kind = DownloadKind.GAME
        val target = downloads.rows.firstOrNull { it.kind == kind }?.target ?: return@command
        if (!p2pReady() || !seedSlotFree()) return@command
        downloads.part(kind, part, action) {
            val approved = if (action == PartAction.ADD) dialogs.confirm(
                "添加「${part.title}」至当前任务？\n$target\n两项完成后将自动组装。\n${transfers.gameDownloadNotice(seeds.uploadMiB)}", "确认 P2P 传输")
            else action != PartAction.PURGE || dialogs.confirm(
                "只移除「${part.title}」的下载任务、qBittorrent 记录及其拥有的未安装数据。\n安装父目录：$target\n另一项、已安装文件和手动导入的文件不会删除。此清理不可撤销。",
                "清除「${part.title}」下载内容")
            approved && interactive && gate.available && seedSlotFree()
        }
    }
    fun pauseDownload(kind: DownloadKind) = command { downloads.pause(kind) }
    fun resumeDownload(kind: DownloadKind) = command {
        if (kind != DownloadKind.GAME || (p2pReady() && seedSlotFree())) downloads.resume(kind)
    }
    fun cancelDownload(kind: DownloadKind, purge: Boolean) = command {
        downloads.cancel(kind, purge) {
            (!purge || dialogs.confirm("将清理此任务拥有的下载缓存和临时文件，已下载的数据无法恢复。要继续吗？", "取消并清理临时文件")) && interactive
        }
    }
    fun startSeeding(mode: SeedMode, minutes: Int, gameRatio: Double, archiveRatio: Double, uploadMiB: Int) = command {
        val exe = game ?: return@command
        val selection = transfers.gameSelection
        fun allowed() = p2pReady() && seedSlotFree() && !downloads.occupied(DownloadKind.GAME) && exe == game && transfers.gameSelection == selection && seeds.uploadMiB == uploadMiB && seeds.canSeed(exe)
        if (!allowed()) return@command
        val receipt = withSeedReceipt(exe) { it }
        val goal = when (mode) {
            SeedMode.RATIO -> "本体目标 ${gameRatio}×；运行程序 ZIP 目标 ${archiveRatio}×。各自达标后停止，不互相抵扣。"
            SeedMode.TIMED -> "累计做种 $minutes 分钟后停止。"
            SeedMode.ALWAYS -> "启动器打开期间持续做种，直到手动停止计划。"
        }
        if (dialogs.confirm("授权分享这份安装的游戏本体和原始 ZIP？\n$exe\n\n$goal\n两项共用 ${uploadMiB} MiB/s 上传上限。其他节点和 tracker 可见你的 IP。下次打开启动器将继续未完成的任务。", "授权做种") && allowed()) {
            withSeedReceipt(exe) { current ->
                check(receipt == current) { "确认期间安装已更换，请再次核对做种来源。" }
                seeds.start(exe, mode, minutes, gameRatio, archiveRatio, uploadMiB)
            }
        }
    }
    fun controlSeedPart(part: SeedPart, action: PartAction) = command {
        val generation = seeds.planGeneration
        val exe = seeds.game ?: return@command
        val sharing = action == PartAction.ADD || action == PartAction.RESUME
        fun allowed() = interactive && generation == seeds.planGeneration && action in seeds.partState(part).actions &&
            (!sharing || (p2pReady() && !downloads.occupied(DownloadKind.GAME) && seeds.canSeed(exe)))
        if (!allowed()) return@command
        val approved = when (action) {
            PartAction.PURGE -> dialogs.confirm("仅撤销「${part.title}」的做种授权，并清零本计划中该项的累计上传记录。\n不会删除游戏本体或原始 ZIP，也不会清零另一项或共享计时。", "清除「${part.title}」做种记录")
            PartAction.ADD -> dialogs.confirm("只重新授权分享「${part.title}」？\n绑定的游戏：$exe\n仍使用此计划的目标与共享带宽上限。节点及 tracker 可见你的 IP；未完成的授权会在下次打开启动器时继续。", "重新授权做种")
            else -> true
        }
        if (approved && allowed()) seeds.act(part, action)
    }
    fun setUploadLimit(uploadMiB: Int) = command {
        if (p2pReady()) {
            seeds.updateLimit(uploadMiB)
            if (downloads.occupied(DownloadKind.GAME) && seeds.uploadMiB == uploadMiB)
                status = "当前游戏下载任务沿用创建时的上限；新建任务使用届时保存的上限。"
        }
    }

    fun setDownloadLimit(value: Int) = command {
        require(value in 0..2047)
        lib.set("downloadMiB", value.toString())
        downloadMiB = value
        status = "已保存 P2P 下载限速，对新任务生效。"
    }

    private fun launchFiles() = LaunchFiles(lib.engine?.takeIf { executable(it, adapter.binary) }, lib.game?.takeIf { executable(it, GAME) })

    fun launch() = command {
        if (!canLaunch) return@command
        when (firstLaunchGuide(lib) { dialogs.offerKeys(adapter) }) {
            DialogChoice.ACCEPT -> {
                guides.follow(adapter)
                page = Section.HOME
                launchTab = LaunchTab.KEYS
                return@command
            }
            DialogChoice.CANCEL -> return@command
            DialogChoice.ALTERNATIVE -> if (!interactive || !canLaunch) return@command
        }
        val files = launchFiles()
        if (files.engine == null) {
            check(!downloads.occupied(DownloadKind.ENGINE) || transfers.sameEngineTask(release)) {
                "已有其他转译器版本的下载，请先完成下载并选择需要的版本。"
            }
            catalogue.detectLarpGpu()
        }
        val p = launchFlow.begin(lib.destination, files, lookup)
        preparing(p) { checkLaunchRuntime(p, finalCheck = files.missing.isEmpty()) }
    }
    fun cancelAutomaticLaunch() = command { cancelPreparation() }
    private fun cancelPreparation() {
        if (preparation != null) {
            launchFlow.clear()
            status = "已取消自动启动；已有下载不受影响。"
        }
    }
    private fun current(p: LaunchAttempt) = preparation === p && interactive && !exiting
    private inline fun preparing(p: LaunchAttempt, action: () -> Unit) {
        if (!current(p)) return
        try { action() }
        catch (e: Exception) {
            if (current(p)) { launchFlow.clear(); reportFailure("自动启动", e) }
            else throw e
        }
    }
    private fun checkLaunchRuntime(p: LaunchAttempt, finalCheck: Boolean) {
        val files = launchFiles()
        p.move(LaunchStage.CHECK_SYSTEM, "正在检查系统 D3D12Core.dll，请稍候……")
        background({ SystemD3D12.check() }) { result ->
            preparing(p) {
                result.getOrThrow().issue?.let { error(it) }
                if (finalCheck) {
                    check(files == launchFiles() && !p.plan.original.replacedIn(files)) { "文件已变更，请核对后再启动。" }
                    if (adapter == VodkaAdapter) prepareVodka(p, files) else finishPreparation(files)
                } else {
                    p.move(LaunchStage.FILES)
                    launchFlow.wake()
                }
            }
        }
    }

    fun refreshRuntimes() = command { runtimes.refresh(engine, adapter) }

    fun installRuntimes(selected: List<EngineComponent>) = command {
        val exe = engine ?: return@command
        if (selected.isEmpty() || downloads.occupied(DownloadKind.RUNTIME)) return@command
        val local = adapter.inspect(exe)
        val names = selected.joinToString("、") { it.title }
        val note = if (EngineComponent.OptiScaler in selected)
            "OptiScaler 会安装 bin/dxgi.dll，游戏下次运行时加载。已有同名 DLL 将被替换，INI 设置保留。"
        else "不会更改画面偏好。"
        if (!dialogs.confirm("将从内置资源安装或修复以下组件。\n$names\n${local.folder}\n$note",
                "安装 $adapter 组件") || exe != engine || !interactive) return@command
        cancelPreparation()
        startRuntimeTask(local, names, RuntimeTransfer(local, selected))
    }

    private fun startRuntimeTask(local: LocalEngine, title: String, job: ManagedTransfer) {
        val dest = if (job is WebViewRuntime.Install) "Windows 共享组件" else local.folder.toString()
        check(downloads.start(DownloadKind.RUNTIME, "安装 $title", dest, job) {
            if (local.exe == engine && adapter == local.build.adapter) refreshRuntimes()
        }) { "已有运行库任务，请先在下载进度中处理。" }
        showDownloadCenter()
    }

    private fun prepareVodka(p: LaunchAttempt, files: LaunchFiles) {
        p.move(LaunchStage.CHECK_RUNTIME, "正在核对 VODKA、游戏目录和必需组件……")
        runtimes.check(files) { result ->
            preparing(p) {
                val requirements = result.getOrThrow()
                check(files == launchFiles() && adapter == VodkaAdapter) { "路径已变化，请重新启动。" }
                if (requirements.ready) return@preparing finishPreparation(files)
                check(!downloads.occupied(DownloadKind.RUNTIME)) { "请先在下载进度页完成已有的运行库任务。" }
                p.move(LaunchStage.CONFIRM, "正在确认必需组件……")
                val task = requirements.request(dialogs)
                if (!current(p)) return@preparing
                if (task == null) {
                    launchFlow.clear()
                    status = "已取消自动启动，可在安装必需组件后重试。"
                    return@preparing
                }
                check(files == launchFiles() && !downloads.occupied(DownloadKind.RUNTIME)) { "路径或任务已变化，请重新启动。" }
                p.move(LaunchStage.INSTALL_RUNTIME, "正在安装 ${task.title}，完成后自动打开 VODKA。")
                startRuntimeTask(requirements.local, task.title, task.job)
            }
        }
    }

    private fun advancePreparation(p: LaunchAttempt) {
        check(p.target == lib.destination) { "下载目录已变更，请核对后再启动。" }
        val files = launchFiles()
        p.move(LaunchStage.FILES)
        when (val step = p.plan.next(files, downloads.rows)) {
            LaunchFileStep.Ready -> checkLaunchRuntime(p, finalCheck = true)
            is LaunchFileStep.Blocked -> error(step.message)
            is LaunchFileStep.Pending -> {
                if (step.start.isEmpty()) {
                    p.move(LaunchStage.WAIT_FILES, "请等待${launchFileNames(files.missing)}下载和安装完成，随后打开 $adapter。")
                } else queueMissingFiles(p, step.start, files.missing)
            }
        }
    }

    private fun queueMissingFiles(p: LaunchAttempt, start: Set<DownloadKind>, allMissing: Set<DownloadKind>) {
        val engineNeeded = DownloadKind.ENGINE in start
        if (engineNeeded && catalogue.matching) {
            p.move(LaunchStage.MATCH_ENGINE, "正在匹配显卡和本地转译器版本……")
            return
        }
        val local = if (engineNeeded) catalogue.preferredLocal() else null
        val requested = if (local != null) start - DownloadKind.ENGINE else start
        val version = if (DownloadKind.ENGINE in requested) release else null
        if (DownloadKind.ENGINE in requested && version == null) {
            if (versions.isEmpty()) p.requestReleaseOnce(::discover)
            if (lookup) {
                p.move(LaunchStage.FETCH_RELEASE, "正在获取转译器版本，请稍候……")
            } else {
                launchFlow.clear()
                status = releaseMessage
                downloadTab = DownloadTab.LIST
                page = Section.DOWNLOADS
            }
            return
        }
        val gameNeeded = DownloadKind.GAME in requested
        if (gameNeeded) {
            if (!gate.available) {
                p.move(LaunchStage.WAIT_DOWNLOADER, sweepNotice)
                gate.startup(::downloaderSweepFailed)
                return
            }
            check(seedSlotFree()) { "请先结束下载中心的做种计划，再启动游戏文件下载。" }
        }
        val dir = game?.parent?.takeIf { gameNeeded && Files.isDirectory(it) }
        val limit = seeds.uploadMiB
        val down = downloadMiB
        val request = LaunchRequest(p.target, requested, allMissing, adapter, local, version, dir, limit)
        p.move(LaunchStage.CONFIRM, "请确认启动所需的文件……")
        val choice = request.confirm(dialogs, transfers)
        if (!current(p)) return
        if (choice == DialogChoice.CANCEL) { cancelPreparation(); return }

        // A modal dialog runs a nested event loop. Recheck the exact offer, including
        // the local candidate, before persisting a selection or starting any transfer.
        if (local != null) {
            check(!catalogue.matching && local == catalogue.preferredLocal() &&
                launchFiles().engine == null && !downloads.occupied(DownloadKind.ENGINE)) {
                "本地版本或下载已变化，请核对后再启动。"
            }
            if (choice == DialogChoice.ALTERNATIVE) {
                launchFlow.clear()
                selectInstalledEngine(local.exe)
                status = "已选用 ${local.label}，未开始下载。"
                return
            }
        }
        check(p.target == lib.destination && (version == null || version === release) &&
            (!gameNeeded || (gate.available && seedSlotFree() && limit == seeds.uploadMiB && down == downloadMiB &&
                dir == game?.parent?.takeIf { Files.isDirectory(it) })) &&
            p.plan.next(launchFiles(), downloads.rows) == LaunchFileStep.Pending(start)) {
            "确认期间文件、下载或配置已变化，请核对后再启动。"
        }
        if (local != null) selectInstalledEngine(local.exe)
        if (requested.isEmpty()) {
            p.move(LaunchStage.FILES)
            launchFlow.wake()
            return
        }
        for (kind in requested) {
            val started = when (kind) {
                DownloadKind.ENGINE -> startEngineDownload(checkNotNull(version))
                DownloadKind.GAME -> startGameDownload(p.target, limit, offerSeedPlan = false,
                    requested = if (dir == null) SeedPart.entries.toSet() else setOf(SeedPart.ARCHIVE), dir = dir)
                else -> error("Unexpected launch download")
            }
            check(started) { "未能创建${launchFileNames(setOf(kind))}任务，请查看下载中心。" }
            p.plan.watch(kind)
        }
        p.move(LaunchStage.WAIT_FILES, "请等待${launchFileNames(launchFiles().missing)}下载和安装完成，随后打开 $adapter。")
        showDownloadCenter()
        launchFlow.wake()
    }

    private fun finishPreparation(files: LaunchFiles) {
        check(!downloads.hasExternalWorking) { "已有外部任务正在运行。" }
        play = Play(adapter, checkNotNull(files.engine), checkNotNull(files.game), entry, store)
        launchFlow.clear()
        handoffStatus("启动前正在暂停传输并确认独立下载器已退出……")
        beginHandoff()
    }

    fun refreshData() = command { data.refresh() }

    private fun <T> manage(label: String, work: () -> T, done: (T) -> Unit) {
        cancelPreparation()
        managing = true
        busy = label
        background({ GameLock.use(dataDir, work) }) { result ->
            managing = false
            busy = null
            result.fold({ status = "操作完成。"; done(it) }) { reportFailure(label, it) }
            refreshData()
        }
    }

    fun changeProfile(id: String) = command {
        if (id == profileId || id !in profiles) return@command
        cancelPreparation()
        data.changeProfile(id)
    }
    fun backup() = command {
        val name = dialogs.nameBackup("立即备份", "", "创建备份") ?: return@command
        manage("正在备份", { store.backupNow(name) }) { status = "已备份到 $it" }
    }
    fun repairSaves() = command {
        val selected = store
        manage("正在检查并修复存档联接", { selected.repairInstalled(engineRoot, ::confirmOnUi) }) { result ->
            status = result.summary
            log(result.details)
            dialogs.message(result.details, "存档联接 · ${selected.id}")
        }
    }
    fun exportProgress(item: SaveSnapshot? = null) = command {
        val folder = dialogs.select(installDir.parent ?: installDir, "导出到启动器以外的位置", true) ?: return@command
        require(!folder.startsWith(installDir)) { "请将存档导出到启动器目录以外。" }
        manage("正在导出", { store.export(folder, item) }) { status = "已导出到 $it" }
    }
    fun importProgress(item: SaveSnapshot? = null) = command {
        val folder = item?.path ?: dialogs.select(installDir, "选择同时包含 saves 和 storage 的目录", true) ?: return@command
        val selected = store
        manage("核对两份进度", {
            if (item != null) selected.history.verify(item)
            selected.importPair(folder, item != null, ::compareOnUi)
        }) {}
    }
    fun renameBackup(item: SaveSnapshot, keep: Boolean = false) = command {
        val title = if (keep) "转为手动备份" else "重命名备份"
        val name = dialogs.nameBackup(title, item.name, "保存") ?: return@command
        manage(title, { store.history.rename(item, name, keep) }) { status = "已更新备份。" }
    }
    fun openBackup(item: SaveSnapshot) = command {
        manage("正在核对备份", { store.history.verify(item) }) { dialogs.openFolder(item.path) }
    }
    fun deleteBackup(item: SaveSnapshot) = command {
        if (!dialogs.confirm("将永久删除这份备份，当前游戏进度不受影响。\n${item.title}\n${item.time} · ${item.kind.title}\n${item.detail}", "删除备份？")) return@command
        manage("正在删除备份", { store.history.delete(item) }) { status = "已删除所选备份。" }
    }
    fun clearCache(info: CacheInfo) = command {
        if (!dialogs.confirm("仅清理 ${info.engine.build.adapter} · ${info.engine.label}\n${info.path}\n预计释放 ${info.size}。下次运行时将重新生成缓存。","清理缓存")) return@command
        manage("正在清理缓存", { data.cache.clear(info, game) }) {}
    }
    fun openSaves() = command { dialogs.openFolder(store.current) }
    fun openLogs() = command {
        val folder = localVersions.firstOrNull { it.exe == engine }?.folder?.resolve("logs") ?: error("请先选择完整包。")
        dialogs.openFolder(folder)
    }
    fun openGame() = command { dialogs.openFolder(lib.game?.parent ?: error("尚未选择文件，请先到启动页选择。")) }
}
