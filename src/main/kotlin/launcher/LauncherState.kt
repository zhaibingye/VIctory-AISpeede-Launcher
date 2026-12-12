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

internal enum class Section { HOME, DOWNLOADS, DATA, ABOUT, DONATE }
internal enum class LaunchTab(val title: String) { START("启动"), GUIDE("新手指南"), KEYS("按键教程") }
internal enum class DownloadTab(val title: String) { LIST("下载列表"), PROGRESS("下载进度"), SETTINGS("下载设置") }

/** All callbacks are on the EDT. A successful drain stays sealed through the translator handshake and exit.
 * The injected sweep completes asynchronously, including when neither center appears to be working. */
internal class PrivateTransferGate(
    private val downloads: DownloadCenter,
    private val quiesceSeeds: (() -> Unit) -> Unit,
    private val restoreSeeds: () -> Unit,
    private val sweep: ((Throwable?) -> Unit) -> Unit,
) {
    private var afterStartup: (() -> Unit)? = null
    private var verified by mutableStateOf(false)
    var checking by mutableStateOf(false)
        private set
    var sealed by mutableStateOf(false)
        private set
    val available get() = verified && !sealed

    fun startup(onFailure: (Throwable) -> Unit) {
        if (checking || sealed || verified) return
        checking = true
        sweep { error ->
            checking = false
            if (sealed) {
                // The new barrier needs a fresh, post-drain sweep. Never let this older one run out of order.
                val next = afterStartup; afterStartup = null; next?.invoke()
            } else {
                verified = error == null
                if (error != null) onFailure(error) else restore()
            }
        }
    }

    /** Only a confirmed exit may accept an incomplete disk operation. It still waits for every
     * worker and cannot waive the private process sweep. A game handoff requires both to succeed. */
    fun seal(acceptIncompleteDrain: (String) -> Boolean = { false }, done: (Throwable?) -> Unit) {
        check(!sealed && !downloads.closing)
        sealed = true; verified = false
        var pending = 2
        var drainError: Throwable? = null
        fun verify() {
            verifySealed { stopError ->
                val failure = drainError
                if (stopError != null) {
                    failure?.let(stopError::addSuppressed)
                    done(stopError)
                } else done(failure?.takeUnless { acceptIncompleteDrain(it.message.orEmpty()) })
            }
        }
        fun drained() {
            if (--pending == 0) { if (checking) afterStartup = ::verify else verify() }
        }
        quiesceSeeds(::drained)
        downloads.pauseForExit(onFailure = { drainError = IllegalStateException(it); drained() }, onReady = ::drained)
    }

    fun verifySealed(done: (Throwable?) -> Unit) {
        check(sealed && !checking)
        checking = true
        sweep { error -> checking = false; verified = error == null; done(error) }
    }

    fun reopen() {
        check(sealed && !checking)
        downloads.reopen(); sealed = false
        if (verified) restore()
    }

    private fun restore() { if (!downloads.occupied(DownloadKind.GAME)) restoreSeeds() }
}

internal class LauncherState(val lib: Library, val dialogs: HostDialogs, val onExit: () -> Unit) {
    private val workers = Executors.newCachedThreadPool { work -> Thread(work, "victory-worker").apply { isDaemon = false } }
    private var disposed = false
    private var started = false
    private var exiting = false
    private var finishing = false
    private var lookupRevision = 0
    private var engineSelection = 0L
    private var gameSelection = 0L
    private class Play(val adapter: TranslatorAdapter, val exe: Path, val game: Path, val entry: Choice, val store: ProgressStore) {
        @Volatile var detach = false
    }
    private var play: Play? = null
    private class Preparation(val target: Path, val plan: LaunchFilePlan, var askedForRelease: Boolean) {
        var checked = false
        var confirming = false
        var queued = false
        var phases = emptyMap<DownloadKind, DownloadPhase>()
    }
    private var preparation: Preparation? = null // EDT only
    var preparingMessage by mutableStateOf<String?>(null)
        private set
    val canLaunch get() = interactive && busy == null && preparingMessage == null && !downloads.hasExternalWorking
    private var transferFailures = emptySet<DownloadKind>()
    val downloads = DownloadCenter(::log, ::transferChanged)
    val seeds = SeedCenter(toolsDir, stateDir, ::log)
    private val gate = PrivateTransferGate(downloads, seeds::quiesce, ::restoreSeeding) { done ->
        background({ PrivateQbit.ensureStopped(toolsDir, stateDir) }) { done(it.exceptionOrNull()) }
    }
    var seedingExpanded by mutableStateOf(false)
    var launchTab by mutableStateOf(LaunchTab.START)
    val guides by lazy { GuideReader(adapter) }
    var downloadTab by mutableStateOf(DownloadTab.LIST)
    var downloadMiB by mutableStateOf(lib.get("downloadMiB").toIntOrNull()?.takeIf { it in 0..2047 } ?: 0)
        private set
    var localVersions by mutableStateOf(emptyList<LocalEngine>())
        private set
    var scanning by mutableStateOf(false)
        private set
    private var scanRevision = 0
    private var replacement: LauncherUpdateStatus.Ready? = null

    private var currentPage by mutableStateOf(Section.HOME)
    var page: Section
        get() = currentPage
        set(value) { ui { currentPage = value } }
    private var logVisible by mutableStateOf(false)
    var showLogs: Boolean
        get() = logVisible
        set(value) { ui { logVisible = value } }

    var status by mutableStateOf(if (lib.ready) "就绪" else "可导入已有文件，或点击「启动游戏」自动准备。")
        private set
    var busy by mutableStateOf<String?>(null) // ONLY the launch/exit handoff, never an ordinary download
        private set
    var lookup by mutableStateOf(false)
        private set
    var downloadPriority by mutableStateOf(DownloadPriority.from(lib.get(DOWNLOAD_PRIORITY)))
        private set
    var versions by mutableStateOf(emptyList<Release>())
        private set
    var release by mutableStateOf<Release?>(null)
        private set
    var releaseMessage by mutableStateOf("正在读取 GitHub 正式版本……")
        private set
    var releaseLookupFailed by mutableStateOf(false)
        private set
    var launcherUpdate by mutableStateOf<LauncherUpdateStatus>(LauncherUpdateStatus.Idle)
        private set
    val canCheckLauncherUpdate get() = launcherUpdate != LauncherUpdateStatus.Checking &&
        launcherUpdate !is LauncherUpdateStatus.Ready &&
        !downloads.closing && !downloads.occupied(DownloadKind.LAUNCHER)
    val canInstallLauncherUpdate get() = launcherUpdate is LauncherUpdateStatus.Available && canCheckLauncherUpdate

    var logs by mutableStateOf("")
        private set
    var destination by mutableStateOf(lib.destination)
        private set
    var engine by mutableStateOf(lib.engine)
        private set
    var game by mutableStateOf(lib.game)
        private set
    var adapter by mutableStateOf(lib.adapter)
        private set
    var entry by mutableStateOf(larpEntry.selected(lib))
        private set
    var profileId by mutableStateOf(lib.get("profile").ifBlank { "main" })
        private set
    val store get() = ProgressStore(dataDir, profileId)
    var lastBackup by mutableStateOf("暂无备份")
        private set
    private val cache = EngineCache(dataDir, engineRoot)
    var caches by mutableStateOf(emptyList<CacheInfo>())
        private set
    private var engineTask: Pair<Release,Long>? = null
    private var managing by mutableStateOf(false)
    private val interactive get() = !disposed && !finishing && !gate.sealed && !managing
    private fun ui(action: () -> Unit) {
        if (!EventQueue.isDispatchThread()) { EventQueue.invokeLater { ui(action) }; return }
        if (!disposed) try { action() } catch (e: Exception) { reportFailure("操作", e) }
    }
    private fun command(action: () -> Unit) = ui { if (interactive) action() }
    private fun <T> background(work: () -> T, done: (Result<T>) -> Unit) = workers.execute {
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
            gate.startup(::downloaderSweepFailed)
            discover(); refreshEngines(); refreshData()
        }
    }
    private val sweepNotice = "正在核查独立 qBittorrent。核查结束后请重试。"
    private fun restoreSeeding() {
        seeds.restore()
        if (status == sweepNotice) status = "已完成下载器核查，可以重试。"
        schedulePreparation()
    }
    private fun downloaderSweepFailed(error: Throwable) {
        clearPreparation()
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
        clearPreparation()
        handoffStatus("正在安全退出并保存传输进度……")
        val p = play
        if (p != null) {
            // Already sealed: use the outstanding drain/sweep/prepare/play callback; never launch a second barrier.
            p.detach = true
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

    private fun runPlay(p: Play) {
        handoffStatus("正在核对存档并备份，随后等待游戏窗口。请留意官方控制台。")
        background({
            val plan = GameLock.use(dataDir) {
                val selected = planLaunch(p.adapter, p.exe, p.game, p.entry, confirmChange = ::confirmOnUi)
                cache.register(selected)
                p.store.bind(selected, ::confirmOnUi)
                selected
            }
            if (!p.detach) runEngine(plan, p)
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
        val failures = downloads.rows.filter { it.phase == DownloadPhase.FAILED }.associateBy { it.kind }
        val fresh = failures.keys - transferFailures
        transferFailures = failures.keys
        if (interactive && fresh.isNotEmpty()) status = "未完成：${failures.getValue(fresh.first()).title}。请查看下载中心。"
        val p = preparation ?: return
        val phases = downloads.rows.filter { it.kind == DownloadKind.ENGINE || it.kind == DownloadKind.GAME }
            .associate { it.kind to it.phase }
        if (p.phases != phases) {
            p.phases = phases
            schedulePreparation()
        }
    }
    fun showDownloadCenter() = command { downloadTab = DownloadTab.PROGRESS; page = Section.DOWNLOADS }
    private fun refreshPaths() {
        destination = lib.destination; engine = lib.engine; game = lib.game
        refreshEngines()
    }

    fun refreshEngines() = command {
        val revision = ++scanRevision
        val type = adapter
        val imports = lib.imports
        scanning = true
        background({ localEngines(type, imports) }) { result ->
            if (revision != scanRevision) return@background
            scanning = false
            localVersions = result.getOrElse { log("扫描转译器失败：${it.message}"); emptyList() }
        }
    }

    fun selectEngine(entry: LocalEngine) = command {
        if (entry !in localVersions || busy != null) return@command
        cancelPreparation()
        selectInstalledEngine(entry.exe)
    }

    fun selectAdapter(type: TranslatorAdapter) = command {
        if (adapter == type) return@command
        cancelPreparation()
        engineSelection++
        lib.set("translator", type.id)
        adapter = type
        guides.follow(type)
        localVersions = emptyList()
        refreshPaths()
        lookup = false
        discover()
        status = "已切换到 ${adapter.title}。"
    }

    fun selectRelease(version: Release) = command {
        if (!lookup && versions.any { it === version } && version != release) {
            cancelPreparation()
            engineSelection++
            lib.set("${adapter.id}.variant", requireNotNull(version.build).variant)
            release = version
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
            if (adapter == LarpAdapter && !original.managedBy(engineRoot) &&
                !dialogs.confirm("将完整包的程序和脚本复制到 $engineRoot。原包保持不动，游戏、存档与缓存不随包复制。请只导入可信的官方包。","导入 LarpCity")) return@command
            val source = if (adapter == LarpAdapter) original.folder.resolve("data/$TITLE_ID")
                else local.resolve("darner/data/$TITLE_ID")
            val copyProgress = !original.managedBy(engineRoot) && Files.isDirectory(source.resolve("saves")) &&
                dialogs.confirm("发现原有存档：$source\n是否查看并导入？之后也可在数据管理中单独导入。", "发现已有进度")
            engineSelection++
            manage("正在导入转译器", {
                val copy = importEngine(original)
                if (copyProgress) store.importPair(source, false, ::confirmOnUi)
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
        gameSelection++
        status = if (lib.ready) "文件已就绪。" else "已保存选择。缺失文件可在启动时补齐。"
    }
    fun changeDirectory() = command {
        cancelPreparation()
        val path = dialogs.select(lib.destination, "选择下载和安装的父目录", true) ?: return@command
        if (interactive) { lib.set("destination", path.toString()); refreshPaths() }
    }
    fun resetDirectory() = command { cancelPreparation(); lib.set("destination", ""); refreshPaths() }

    fun setDownloadPriority(choice: Choice) = command {
        if (choice !in downloadPriorityOption.choices) return@command
        lib.set(DOWNLOAD_PRIORITY, choice.value)
        downloadPriority = DownloadPriority.from(choice.value)
    }

    fun discover() = command {
        if (lookup) return@command
        val priority = downloadPriority.resolved()
        val revision = ++lookupRevision
        val repo = adapter
        lookup = true; release = null; versions = emptyList(); releaseLookupFailed = false
        releaseMessage = "正在检查正式版本……"
        background({ Releases.history(repo, ::log, priority) }) { result ->
            if (revision != lookupRevision) return@background
            lookup = false
            versions = result.getOrDefault(emptyList())
            val variant = lib.get("${repo.id}.variant")
            release = versions.firstOrNull { it.build?.variant == variant } ?: versions.firstOrNull()
            releaseLookupFailed = result.isFailure
            releaseMessage = result.fold(
                { "最新版本：${it.first().tag}" },
                { "版本检查失败：${it.message}\n可重试或在启动页选择本地转译器。" })
            schedulePreparation()
        }
    }
    fun checkLauncherUpdate() = command {
        if (!canCheckLauncherUpdate) return@command
        launcherUpdate = LauncherUpdateStatus.Checking
        val priority = downloadPriority.resolved()
        background({ LauncherUpdates.check(installDir, priority = priority) }) { result ->
            launcherUpdate = result.getOrElse { error ->
                LauncherUpdateStatus.Failed((error.localizedMessage ?: error).toString()).also { log(it.message) }
            }
        }
    }

    fun installLauncherUpdate() = command {
        val offer = launcherUpdate as? LauncherUpdateStatus.Available ?: return@command
        if (!canInstallLauncherUpdate) return@command
        val update = offer.candidate
        val target = offer.target
        val priority = downloadPriority.resolved()
        if (!dialogs.confirm("下载启动器 v${update.version}？\n\n${routeNotice(priority)}\n下载完成后再次确认，才会在当前目录覆盖更新：\n$target", "下载启动器更新")) return@command
        if (!interactive || launcherUpdate !== offer || !canInstallLauncherUpdate) return@command
        val image = LauncherUpdateImage(update)
        val job = image.transfer(installDir, priority = priority)
        if (downloads.start(DownloadKind.LAUNCHER, "启动器更新 · v${update.version}", target.toString(), job) { exe ->
            val ready = LauncherUpdateStatus.Ready(update.version, exe, image.manifestHash)
            launcherUpdate = ready
            status = ready.message
            EventQueue.invokeLater { if (preparation == null) applyLauncherUpdate() }
        }) showDownloadCenter()
    }

    fun applyLauncherUpdate() = command {
        val ready = launcherUpdate as? LauncherUpdateStatus.Ready ?: return@command
        if (preparation != null || exiting) return@command
        if (dialogs.confirm("立即更新至 v${ready.version}？\n\n将暂停传输、退出启动器并在当前目录替换程序文件，完成后自动重启。配置、游戏和转译器不变。\n$installDir\n取消后本次会话仍可在下载列表更新，退出时清理暂存。", "确认覆盖更新") &&
            interactive && !exiting && launcherUpdate === ready && preparation == null) {
            replacement = ready
            beginExit()
        }
    }

    fun openReleasePage(launcher: Boolean) = command {
        val repo = if (launcher) LAUNCHER_REPOSITORY else "https://github.com/${adapter.repo}"
        Desktop.getDesktop().browse(URI("$repo/releases"))
    }

    fun installEngine() = command {
        val version = release ?: return@command
        val dest = engineRoot; val selection = engineSelection
        val priority = downloadPriority.resolved()
        if (downloads.occupied(DownloadKind.ENGINE) || !dialogs.confirm(
            "下载并安装 ${version.name}？\n安装父目录：$dest\n不同版本分开保存，不改写旧版。\n\n" +
            releaseDownloadNotice(version, priority),
            "确认转译器下载")) return@command
        if (!interactive || version !== release || selection != engineSelection) return@command
        if (startEngineDownload(version, priority, selection)) showDownloadCenter()
    }

    private fun routeNotice(priority: DownloadPriority) =
        "每轮按「${priority.describe()}」下载同一版本，最多 $RELEASE_ROUNDS 轮。\n不核对发布方的 SHA-256，请确认你信任下载来源。"

    private fun releaseDownloadNotice(version: Release, priority: DownloadPriority) =
        "${version.label}\n${routeNotice(priority)}"

    private fun startEngineDownload(version: Release, priority: DownloadPriority, selection: Long = engineSelection): Boolean {
        require(version.build?.adapter == adapter)
        return downloads.start(DownloadKind.ENGINE, "安装 ${version.label}", engineRoot.toString(),
            Releases.transfer(version, engineRoot, priority)) { exe ->
            log("转译器已安装：$exe")
            if (interactive) {
                status = "${version.label} 已安装。"
                if (engineSelection == selection && version.build?.adapter == adapter) selectInstalledEngine(exe)
                else refreshEngines()
            }
        }.also { if (it) engineTask = version to selection }
    }

    private fun selectInstalledEngine(exe: Path) {
        val selected = adapter.inspect(exe)
        require(adapter != LarpAdapter || selected.managedBy(engineRoot))
        lib.select(exe)
        refreshPaths()
        engineSelection++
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
        val selection = gameSelection
        val dir = game?.parent?.takeIf { part == SeedPart.ARCHIVE && Files.isDirectory(it) }
        val limit = seeds.uploadMiB
        val down = downloadMiB
        val detail = when {
            part == SeedPart.GAME -> "只下载游戏文件。主程序 ZIP 已就绪时自动组装。"
            dir != null -> "只下载主程序，保留 ZIP 并自动解压到：\n$dir\n若已有同名游戏入口，将先备份再替换。"
            else -> "只下载并保留主程序 ZIP。已下载本体时自动组装；如有本地本体，请先在启动页选择程序目录。"
        }
        if (!dialogs.confirm("$detail\n下载位置：$dest\n\n${gameDownloadNotice(limit)}", "确认目录与 P2P 传输")) return@command
        if (!p2pReady() || !seedSlotFree() || downloads.occupied(DownloadKind.GAME) || dest != lib.destination ||
            limit != seeds.uploadMiB || down != downloadMiB || selection != gameSelection) return@command
        if (startGameDownload(dest, limit, selection, true, setOf(part), dir)) showDownloadCenter()
    }

    private fun gameDownloadNotice(limit: Int) =
        "将启用 BitTorrent：节点和 tracker 可见你的 IP，下载期间会上传，共用 $limit MiB/s 上传上限。安装后默认不做种。\n请仅获取和分享有权使用及分发的内容。"

    private fun startGameDownload(dest: Path, limit: Int, selection: Long = gameSelection, offerSeedPlan: Boolean,
                                  requested: Set<SeedPart> = SeedPart.entries.toSet(), dir: Path? = null): Boolean {
        dir?.let(::checkProgramDirectory)
        val torrents = Torrents.withLimits(toolsDir, stateDir, limit, downloadMiB)
        val job = torrents.transfer(dest, requested, dir)
        return downloads.start(DownloadKind.GAME, "游戏资源", dest.toString(), job) { result ->
            if (!executable(result, GAME)) {
                status = if (Files.isDirectory(result)) "游戏文件已就绪，可下载游戏主程序。" else "主程序 ZIP 已保留，下载本体后会自动组装。"
                log("$status\n$result")
            } else {
                log("游戏已安装：$result")
                if (gameSelection == selection) {
                    lib.set("game", result.toString())
                    refreshPaths()
                    if (dir != null) torrents.retainedZip?.let { lib.set("importedProgramArchive", "$result\n$it") }
                }
                if (offerSeedPlan && dir == null && preparation == null)
                    EventQueue.invokeLater { command { if (preparation == null) offerSeedSettings(result) } }
            }
        }
    }
    /** Only used for revealing the ZIP folder, never for ownership, cleanup or seed authorization. */
    fun archiveFor(exe: Path): Path? {
        SeedInstall.archivePath(stateDir, exe)?.let { return it }
        val saved = lib.get("importedProgramArchive").split('\n')
        if (saved.size != 2 || pathFrom(saved.first()) != exe) return null
        return pathFrom(saved.last())?.takeIf {
            it.isAbsolute && it.fileName.toString().equals(SeedInstall.ZIP, true) && Files.isRegularFile(it)
        }
    }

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
                "添加「${part.title}」至当前任务？\n$target\n两项完成后将自动组装。\n${gameDownloadNotice(seeds.uploadMiB)}", "确认 P2P 传输")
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
        val selection = gameSelection
        fun allowed() = p2pReady() && seedSlotFree() && !downloads.occupied(DownloadKind.GAME) && exe == game && gameSelection == selection && seeds.uploadMiB == uploadMiB && seeds.canSeed(exe)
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
        if (!executable(engine, adapter.binary) && downloads.occupied(DownloadKind.ENGINE)) {
            check(engineTask == (release to engineSelection)) { "已有其他转译器版本的下载，请先完成下载并选择需要的版本。" }
        }
        if (!executable(engine, adapter.binary) && localVersions.isNotEmpty()) {
            val local = localVersions.first()
            if (dialogs.confirm("发现本地转译器 ${local.label}：\n${local.exe}\n是否选用此版本并继续启动？", "选用本地转译器")) {
                if (!canLaunch || local !in localVersions) return@command
                selectInstalledEngine(local.exe)
            } else {
                launchTab = LaunchTab.START
                status = "请在启动页选择要使用的转译器，或在下载列表安装其他版本。"
                return@command
            }
        }
        val files = launchFiles()
        val p = Preparation(lib.destination, LaunchFilePlan(files), askedForRelease = lookup)
        preparation = p
        preparing(p) { checkLaunchRuntime(p, finalCheck = files.missing.isEmpty()) }
    }
    fun cancelAutomaticLaunch() = command { cancelPreparation() }
    private fun cancelPreparation() {
        if (preparation != null) {
            clearPreparation()
            status = "已取消自动启动；已有下载不受影响。"
        }
    }
    private fun clearPreparation() { preparation = null; preparingMessage = null }
    private fun current(p: Preparation) = preparation === p && interactive && !exiting
    private inline fun preparing(p: Preparation, action: () -> Unit) {
        if (!current(p)) return
        try { action() }
        catch (e: Exception) {
            if (current(p)) { clearPreparation(); reportFailure("自动启动", e) }
            else throw e
        }
    }
    private fun checkLaunchRuntime(p: Preparation, finalCheck: Boolean) {
        p.checked = false
        val files = launchFiles()
        preparingMessage = "正在检查系统 D3D12Core.dll，请稍候……"
        background({ SystemD3D12.check() }) { result ->
            preparing(p) {
                result.getOrThrow().issue?.let { error(it) }
                if (finalCheck) {
                    check(files == launchFiles() && !p.plan.original.replacedIn(files)) { "文件已变更，请核对后再启动。" }
                    finishPreparation(files)
                } else {
                    p.checked = true
                    schedulePreparation()
                }
            }
        }
    }

    private fun schedulePreparation() {
        val p = preparation?.takeIf { it.checked && !it.confirming && !it.queued } ?: return
        p.queued = true
        EventQueue.invokeLater { ui {
            p.queued = false
            preparing(p) { advancePreparation(p) }
        } }
    }

    private fun advancePreparation(p: Preparation) {
        check(p.target == lib.destination) { "下载目录已变更，请核对后再启动。" }
        val files = launchFiles()
        when (val step = p.plan.next(files, downloads.rows)) {
            LaunchFileStep.Ready -> checkLaunchRuntime(p, finalCheck = true)
            is LaunchFileStep.Blocked -> error(step.message)
            is LaunchFileStep.Pending -> {
                if (step.start.isEmpty()) {
                    preparingMessage = "请等待${launchFileNames(files.missing)}下载和安装完成，随后自动启动游戏。"
                } else queueMissingFiles(p, step.start, files.missing)
            }
        }
    }

    private fun queueMissingFiles(p: Preparation, start: Set<DownloadKind>, allMissing: Set<DownloadKind>) {
        val gameNeeded = DownloadKind.GAME in start
        val engineNeeded = DownloadKind.ENGINE in start
        val version = release.takeIf { engineNeeded }
        if (engineNeeded && version == null) {
            if (!p.askedForRelease) { p.askedForRelease = true; discover() }
            if (!lookup) { downloadTab = DownloadTab.LIST; page = Section.DOWNLOADS; error(releaseMessage) }
            preparingMessage = "正在获取转译器版本，请稍候……"
            return
        }
        if (gameNeeded) {
            if (!gate.available) {
                preparingMessage = sweepNotice
                gate.startup(::downloaderSweepFailed)
                return
            }
            check(seedSlotFree()) { "请先结束下载中心的做种计划，再启动游戏文件下载。" }
        }
        val dir = game?.parent?.takeIf { gameNeeded && Files.isDirectory(it) }
        val limit = seeds.uploadMiB
        val down = downloadMiB
        val priority = downloadPriority.resolved()
        val message = buildString {
            val names = launchFileNames(start, programOnly = dir != null)
            appendLine("需要下载${names}。")
            if (gameNeeded) appendLine("游戏目录：${dir ?: p.target}")
            if (engineNeeded) appendLine("转译器目录：$engineRoot")
            if (dir != null) appendLine("主程序 ZIP 将保留并自动解压到：$dir")
            appendLine("已有文件不会被覆盖。请保持启动器打开；${launchFileNames(allMissing, programOnly = dir != null)}全部安装完成后将自动启动游戏。")
            if (version != null) appendLine("\n转译器：${version.tag} · ${version.name}\n${releaseDownloadNotice(version, priority)}")
            if (gameNeeded) appendLine("\n${gameDownloadNotice(limit)}")
        }
        preparingMessage = "请确认下载文件和保存位置……"
        p.confirming = true
        val approved = try { dialogs.confirm(message, "确认下载并自动启动") } finally { p.confirming = false }
        if (!current(p)) return
        if (!approved) { cancelPreparation(); return }
        check(p.target == lib.destination && (!engineNeeded || version === release) &&
            (!gameNeeded || (gate.available && seedSlotFree() && limit == seeds.uploadMiB && down == downloadMiB)) &&
            p.plan.next(launchFiles(), downloads.rows) == LaunchFileStep.Pending(start)) {
            "确认期间文件、下载或配置已变化，请核对后再启动。"
        }
        for (kind in start) {
            val started = when (kind) {
                DownloadKind.ENGINE -> startEngineDownload(checkNotNull(version), priority)
                DownloadKind.GAME -> startGameDownload(p.target, limit, offerSeedPlan = false,
                    requested = if (dir == null) SeedPart.entries.toSet() else setOf(SeedPart.ARCHIVE), dir = dir)
                else -> error("Unexpected launch download")
            }
            check(started) { "未能创建${launchFileNames(setOf(kind))}任务，请查看下载中心。" }
            p.plan.watch(kind)
        }
        preparingMessage = "请等待${launchFileNames(launchFiles().missing)}下载和安装完成，随后自动启动游戏。"
        showDownloadCenter()
        schedulePreparation()
    }

    private fun finishPreparation(files: LaunchFiles) {
        check(!downloads.hasExternalWorking) { "已有外部任务正在运行。" }
        play = Play(adapter, checkNotNull(files.engine), checkNotNull(files.game), entry, store)
        clearPreparation()
        handoffStatus("启动前正在暂停传输并确认独立下载器已退出……")
        beginHandoff()
    }

    private fun runEngine(plan: RuntimePlan, play: Play) {
        val builder = ProcessBuilder(toolsDir.resolve("launch-game.exe").toString(), plan.engine.exe.toString(),
            plan.entry, dataDir.resolve("game.lock").toString()).redirectErrorStream(true)
        val temp = TorrentFiles.directories(dataDir.resolve("Temp"))
        builder.environment().putAll(mapOf("TMP" to temp.toString(), "TEMP" to temp.toString()))
        plan.configure(builder.environment())
        val process = builder.start()
        // Closing the pipe detaches the UI. The native guard keeps the exclusive save lease.
        val output = StringBuilder()
        process.inputStream.bufferedReader().use { pipe ->
            while (!play.detach) {
                if (!pipe.ready() && process.isAlive) {
                    Thread.sleep(100)
                    continue
                }
                val line = pipe.readLine() ?: break
                log(line)
                if (line == "READY") return
                if (line == "TIMEOUT") ui {
                    handoffStatus("尚未确认游戏窗口。请查看官方控制台，关闭游戏及脚本窗口后可重试。")
                }
                output.appendLine(line)
            }
        }
        if (!play.detach) error("未确认游戏窗口，请查看官方控制台和日志：${plan.logs}\n$output")
    }

    private var dataRevision = 0
    fun refreshData() = command {
        val revision = ++dataRevision
        val selected = store
        val imports = lib.imports
        background({
            val last = selected.lastBackup()?.fileName?.toString()?.take(15)?.let {
                it.replace(Regex("""(\d{4})(\d\d)(\d\d)-(\d\d)(\d\d)(\d\d)"""), "$1-$2-$3 $4:$5:$6")
            } ?: "暂无备份"
            val rows = adapters.flatMap { localEngines(it, imports) }.mapNotNull { engine ->
                runCatching { cache.inspect(engine) }.onFailure { log("无法核对缓存 ${engine.label}：${it.message}") }.getOrNull()
            }
            last to rows
        }) { result ->
            if (revision == dataRevision) result.onSuccess { (last, rows) -> lastBackup = last; caches = rows }
                .onFailure { log("读取数据失败：${it.message}") }
        }
    }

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

    fun changeProfile(main: Boolean) = command {
        val profiles = dataDir.resolve("Darner/data/$TITLE_ID/profiles")
        val id = if (main) "main" else {
            val path = dialogs.select(profiles, "选择 Darner 已有的玩家档案目录", true) ?: return@command
            require(path.parent == profiles && path.fileName.toString() != "main") { "请选择 $profiles 内的档案。" }
            TorrentFiles.directories(path, false)
            path.fileName.toString()
        }
        cancelPreparation()
        lib.set("profile", id)
        profileId = id
        refreshData()
    }
    fun backup() = command { manage("正在备份", { store.backupNow() }) { status = "已备份到 $it" } }
    fun exportProgress() = command {
        val folder = dialogs.select(installDir.parent ?: installDir, "导出到启动器以外的位置", true) ?: return@command
        require(!folder.startsWith(installDir)) { "请将存档导出到启动器目录以外。" }
        manage("正在导出", { store.export(folder) }) { status = "已导出到 $it" }
    }
    fun importProgress(restore: Boolean) = command {
        val folder = dialogs.select(if (restore) store.backups else installDir,
            "选择同时包含 saves 和 storage 的目录", true) ?: return@command
        if (restore) require(folder.parent == store.backups) { "请选择当前档案的备份批次。" }
        manage("核对两份进度", { store.importPair(folder, restore, ::confirmOnUi) }) {}
    }
    fun clearCache(info: CacheInfo) = command {
        if (!dialogs.confirm("仅清理 ${info.engine.build.adapter} · ${info.engine.label}\n${info.path}\n预计释放 ${info.size}。下次运行时将重新生成缓存。","清理缓存")) return@command
        manage("正在清理缓存", { cache.clear(info, game) }) {}
    }
    fun openSaves() = command { dialogs.openFolder(store.current) }
    fun openLogs() = command {
        val folder = if (adapter == DarnerAdapter) dataDir.resolve("Darner/logs") else
            localVersions.firstOrNull { it.exe == engine }?.folder?.resolve("logs") ?: error("请先选择完整包。")
        dialogs.openFolder(folder)
    }
    fun openGame() = command { dialogs.openFolder(lib.game?.parent ?: error("尚未选择文件，请先到启动页选择。")) }
}
