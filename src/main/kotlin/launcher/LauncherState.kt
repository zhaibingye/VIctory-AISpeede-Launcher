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

internal enum class Section { HOME, DOWNLOADS, DATA, ABOUT }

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

    fun seal(done: (Throwable?) -> Unit) {
        check(!sealed && !downloads.closing)
        sealed = true; verified = false
        var pending = 2
        var drainError: Throwable? = null
        fun verify() {
            verifySealed { stopError ->
                if (stopError != null) drainError?.let(stopError::addSuppressed)
                done(stopError ?: drainError)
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
    private var askedAboutDriver = false
    private var probeRevision = 0
    private var engineSelection = 0L
    private var gameSelection = 0L
    private var locatingSaves = false
    @Volatile private var playChild: ProcessHandle? = null

    // Only the play monitor may be detached on explicit close. Never target victory.exe or the DLSS helper.
    private class Play(val exe: Path, val args: List<String>, val sr: Boolean, val fg: Boolean) {
        @Volatile var detach = false
        @Volatile var helper: Process? = null
    }
    private var play: Play? = null
    private var waitingOnDriver = false
    private var transferFailures = emptySet<DownloadKind>()
    val downloads = DownloadCenter(::log, ::transferChanged)
    val seeds = SeedCenter(toolsDir, stateDir, ::log)
    private val gate = PrivateTransferGate(downloads, seeds::quiesce, ::restoreSeeding) { done ->
        background({ PrivateQbit.ensureStopped(toolsDir, stateDir) }) { done(it.exceptionOrNull()) }
    }
    var seedingExpanded by mutableStateOf(false)
    var downloadCenterRequest by mutableStateOf(0)
        private set

    private var currentPage by mutableStateOf(if (lib.ready) Section.HOME else Section.DOWNLOADS)
    var page: Section
        get() = currentPage
        set(value) { ui { currentPage = value } }
    private var logVisible by mutableStateOf(false)
    var showLogs: Boolean
        get() = logVisible
        set(value) { ui { logVisible = value } }

    var status by mutableStateOf(if (currentPage == Section.HOME) "就绪" else "请下载或选择已有文件，再进入启动页。")
        private set
    var busy by mutableStateOf<String?>(null) // ONLY the launch/exit handoff, never an ordinary download
        private set
    var lookup by mutableStateOf(false)
        private set
    var release by mutableStateOf<Release?>(null)
        private set
    var releaseMessage by mutableStateOf("正在读取 GitHub 发布信息（含预发布）……")
        private set
    var releaseLookupFailed by mutableStateOf(false)
        private set
    var launcherUpdate by mutableStateOf<LauncherUpdateStatus>(LauncherUpdateStatus.Idle)
        private set
    private val updateParent = installDir.parent ?: installDir
    val canCheckLauncherUpdate get() = launcherUpdate != LauncherUpdateStatus.Checking &&
        !downloads.closing && !downloads.occupied(DownloadKind.LAUNCHER)
    val canInstallLauncherUpdate get() = launcherUpdate is LauncherUpdateStatus.Available && canCheckLauncherUpdate

    var gpu by mutableStateOf<GpuReport?>(null)
        private set
    var logs by mutableStateOf("")
        private set
    var destination by mutableStateOf(lib.destination)
        private set
    var engine by mutableStateOf(lib.engine)
        private set
    var game by mutableStateOf(lib.game)
        private set
    private var choices by mutableStateOf(options.associateWith { it.selected(lib) })
    private val savedFrame get() = FrameGeneration.from(choices.getValue(fg))
    private val frameGeneration get() = savedFrame.effective(gpu)
    val graphicsHint: String get() = buildList {
        val report = gpu
        add(if (report == null) "正在检测设备，暂不提供手选插帧后端。"
            else Graphics.review(report, selected(sr).value, frameGeneration.backend ?: "default")
                ?: "当前选项已通过初筛，最终功能支持由转译器在实际设备上确认。")
        val device = report?.frameGenerationGpu
        if (device?.nvCandidate(true) == true) {
            if (device.hags == "off") add("DLSS 插帧需要开启 Windows 的硬件加速 GPU 调度；重新检测后可更新选项。")
            else if (device.maxDlssFrameGeneration > 2) add("DLSS 的 2–6× 为请求倍率，实际倍率由驱动和转译器确认。")
        }
        if (report != null && savedFrame != frameGeneration) {
            add("已保存的「${savedFrame.label}」不适用于本次检测的设备，改为跟随转译器，不覆盖 F1 设置。")
        }
    }.joinToString("\n")

    private val interactive get() = !disposed && !finishing && !gate.sealed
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
            gate.startup { reportFailure("核查独立 qBittorrent", it) }
            discover(); beginProbe(prompt = true)
        }
    }
    private val sweepNotice = "正在核查独立 qBittorrent。核查结束后请重试。"
    private fun restoreSeeding() {
        seeds.restore()
        if (status == sweepNotice) status = "已完成下载器核查，可以重试。"
    }
    // Startup/recovery failure is fail-closed. A subsequent explicit action retries the sweep, not the operation.
    private fun p2pReady(): Boolean {
        if (!interactive) return false
        if (gate.available) return true
        status = sweepNotice
        gate.startup { reportFailure("核查独立 qBittorrent", it) }
        return false
    }
    private fun handoffStatus(text: String) { busy = text; status = text }

    fun requestClose() = ui {
        if (exiting || finishing) return@ui
        val launching = play
        val question = when {
            launching != null -> "退出启动器？已启动的转译器不会被终止；若尚未启动，将取消启动。"
            downloads.hasWorking || seeds.working -> "退出时将暂停下载和做种，保留进度及做种计划；已接受的清理、安装收尾和外部任务需先完成。是否退出？"
            else -> null
        }
        if (question != null && !dialogs.confirm(question, "退出启动器")) return@ui
        if (!disposed && !exiting && !finishing && (play == null || play === launching)) beginExit()
    }

    // Unexpected disposal follows the same drain, never interrupts WUA/commit/purge or disposes a live seed store.
    fun dispose() = ui { if (!exiting && !finishing) beginExit() }

    private fun beginExit() {
        exiting = true
        handoffStatus("正在安全退出并保存传输进度……")
        val p = play
        if (p != null) {
            // Already sealed: use the outstanding drain/sweep/prepare/play callback; never launch a second barrier.
            p.detach = true
            p.helper?.let { monitor -> workers.execute { monitor.destroy() } }
        } else beginHandoff()
    }

    private fun beginHandoff() {
        gate.seal { error ->
            when {
                error != null -> abortHandoff("停止传输", error)
                exiting -> finishSealed()
                else -> runPlay(checkNotNull(play))
            }
        }
    }
    private fun abortHandoff(what: String, e: Throwable) {
        play = null; exiting = false; busy = null
        gate.reopen() // if the sweep failed, no restore/producer until a new successful verification
        beginProbe(false)
        reportFailure(what, e)
    }
    private fun runPlay(p: Play) {
        handoffStatus("等待游戏窗口（请留意转译器控制台提示）……")
        background({
            if (!p.detach) Translator.checkDlss(p.exe, p.sr, p.fg, ::log)
            if (!p.detach) runEngine(p.exe, p.args, p)
        }) { result ->
            val error = result.exceptionOrNull()
            if (!exiting && error != null) abortHandoff("启动游戏", error)
            else {
                exiting = true; handoffStatus("正在确认独立下载器已退出……")
                gate.verifySealed { if (it == null) finishSealed() else abortHandoff("退出前核查", it) }
            }
        }
    }
    private fun finishSealed() {
        check(gate.sealed && !downloads.hasWorking && !seeds.working)
        finishing = true; handoffStatus("正在结束版本检查和设备查询……")
        seeds.dispose(); downloads.dispose()
        // No irreversible job/monitor/sweep is using this pool now. Bound network/probe timeouts permit drain.
        workers.shutdownNow()
        Thread({
            while (!workers.awaitTermination(1, TimeUnit.SECONDS)) { /* off EDT */ }
            EventQueue.invokeLater { disposed = true; onExit() }
        }, "victory-exit").apply { isDaemon = false; start() }
    }

    private fun transferChanged() {
        val failures = downloads.rows.filter { it.phase == DownloadPhase.FAILED }.associateBy { it.kind }
        val fresh = failures.keys - transferFailures
        transferFailures = failures.keys
        if (interactive && fresh.isNotEmpty()) status = "未完成：${failures.getValue(fresh.first()).title}。请查看下载中心。"
        // Re-probe after either success or failure: WUA can change device state even on an error.
        val driver = downloads.occupied(DownloadKind.DRIVER)
        val finishedDriver = waitingOnDriver && !driver
        waitingOnDriver = driver
        if (finishedDriver && interactive) beginProbe(prompt = false, logResult = true)
    }
    private fun refreshPaths() { destination = lib.destination; engine = lib.engine; game = lib.game }
    fun selected(opt: Option): Choice = if (opt == fg) frameGeneration.choice else choices.getValue(opt)
    fun availableChoices(opt: Option): List<Choice> =
        if (opt == fg) FrameGeneration.entries.filter { it.available(gpu, savedFrame) }.map { it.choice } else opt.choices

    fun setOption(opt: Option, choice: Choice) = command {
        if (choice !in availableChoices(opt)) return@command
        lib.set(opt.key, choice.value); choices = choices + (opt to opt.selected(lib))
    }
    fun choose(engine: Boolean) = command {
        val name = if (engine) ENGINE else GAME
        if (!engine) dialogs.message("请先把主程序压缩包中的 $GAME 放入游戏本体的程序文件目录，与游戏数据放在一起。\n然后选择该目录或入口文件；不要把孤立的可执行文件当成本体。", "选择本体前")
        if (!interactive) return@command
        val current = (if (engine) lib.engine else lib.game)?.parent ?: lib.destination
        val path = dialogs.select(current, "选择 $name 或它的所在目录", false) ?: return@command
        if (!interactive) return@command
        val exe = if (Files.isDirectory(path)) path.resolve(name) else path
        require(executable(exe, name)) { "此位置没有有效的 $name。请打开包含该文件的目录。" }
        lib.set(if (engine) "engine" else "game", exe.toString()); refreshPaths()
        if (engine) { engineSelection++; beginProbe(false) } else gameSelection++
        if (lib.ready) status = "文件已就绪。"
    }
    fun changeDirectory() = command {
        val path = dialogs.select(lib.destination, "选择下载和安装的父目录", true) ?: return@command
        if (interactive) { lib.set("destination", path.toString()); refreshPaths() }
    }
    fun resetDirectory() = command { lib.set("destination", ""); refreshPaths() }

    fun discover() = command {
        if (lookup) return@command
        lookup = true; release = null; releaseLookupFailed = false
        releaseMessage = "正在检查正式版与预发布版本……"
        background({ Releases.latest(::log) }) { result ->
            lookup = false; release = result.getOrNull(); releaseLookupFailed = result.isFailure
            releaseMessage = result.fold(
                { "${it.tag}  ·  ${if (it.prerelease) "预发布" else "正式版"}${if (it.fromCloud) " · 备用网盘" else ""}\n${it.name}" },
                { "版本检查失败：${it.message}\n请点击「检查最新版本」手动重试；仍可导入已有文件。" })
        }
    }
    fun checkLauncherUpdate() = command {
        if (!canCheckLauncherUpdate) return@command
        launcherUpdate = LauncherUpdateStatus.Checking
        background({ LauncherUpdates.check(updateParent, cloud = CloudReleaseSource.official) }) { result ->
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
        val downloadOrder = if (update.fromCloud) "将从备用网盘下载。" else
            "先尝试 GitHub 官方源一次，再尝试 gh 代理一次；两者失败后尝试网盘上的同一版本。"
        val proxyNotice = if (update.proxyChecksum) "\nGitHub 下载的 SHA-256 来自 gh-proxy.com，不能独立确认发布者。" else ""
        if (!dialogs.confirm("安装启动器 v${update.version}？\n\n新版将保存到：\n$target\n\n" +
                "$downloadOrder 网盘包不查 SHA-256，仍检查文件长度、ZIP 和版本。$proxyNotice\n旧版、游戏和存档不会被覆盖。",
            "确认更新启动器")) return@command
        if (!interactive || launcherUpdate !== offer || !canInstallLauncherUpdate) return@command
        val job = LauncherUpdateImage(update, lib.portableSettings()).transfer(updateParent, cloud = CloudReleaseSource.official)
        downloads.start(DownloadKind.LAUNCHER, "启动器更新 · v${update.version}", target.toString(), job) { exe ->
            val installed = LauncherUpdateStatus.Installed(update.version, exe)
            launcherUpdate = installed
            log("新版启动器已校验并安装：$exe")
            if (interactive) status = installed.message
        }
    }

    fun openManualDownload() = command { Desktop.getDesktop().browse(URI(MANUAL_DOWNLOAD_URL)) }

    fun openNewLauncherFolder(exe: Path) = command {
        val installed = (launcherUpdate as? LauncherUpdateStatus.Installed)?.exe == exe ||
            downloads.rows.any { it.kind == DownloadKind.LAUNCHER && it.installedPath == exe }
        if (installed) {
            releaseDirs(exe.parent)
            Desktop.getDesktop().open(exe.parent.toFile())
        }
    }

    fun probe() = command { beginProbe(false) }
    private fun beginProbe(prompt: Boolean, logResult: Boolean = false) {
        val revision = ++probeRevision
        val exe = lib.engine; gpu = null
        if (!interactive || downloads.occupied(DownloadKind.DRIVER)) return
        background({ Graphics.detect(toolsDir, exe) }) { result ->
            if (revision != probeRevision || exe != lib.engine) return@background
            gpu = result.getOrThrow()
            val report = checkNotNull(gpu)
            if (logResult) log("重新检测：\n${report.summary}")
            if (interactive && prompt && report.needsRepair && !askedAboutDriver) {
                askedAboutDriver = true; offerRepair(report)
            }
        }
    }

    fun repair() = command { gpu?.let(::offerRepair) }
    private fun offerRepair(report: GpuReport) {
        if (!interactive || downloads.occupied(DownloadKind.DRIVER) || !report.needsRepair) return
        if (report.gpu?.driverCandidate() != true) {
            dialogs.message("当前显卡报告低于 SM 6.6，无法确认此型号可通过驱动修复。请核对厂商规格或切换兼容显卡，再重新检测。"); return
        }
        if (!dialogs.confirm("当前显卡报告 Shader Model 低于 6.6。\n是否通过 Windows Update 查找并安装唯一匹配的较新显示驱动？\nWindows 可能请求管理员授权，屏幕可能短暂闪烁。不会自动重启。", "授权驱动更新")) return
        if (!interactive || gpu !== report || downloads.occupied(DownloadKind.DRIVER)) return
        downloads.external(DownloadKind.DRIVER, "检查并更新显示驱动", "Windows Update · ${report.gpu.name}", { meter ->
            val result = Graphics.repair(report, { meter(TransferMeter("显示驱动", it)) }, ::log)
            log(result.message)
            meter(TransferMeter("显示驱动", "安装完成", detail = result.message))
        }) {} // transferChanged re-probes after the slot is released
    }

    fun installEngine() = command {
        val version = release ?: return@command
        val dest = lib.destination; val selection = engineSelection
        if (downloads.occupied(DownloadKind.ENGINE) || !dialogs.confirm(
            "下载并校验 ${version.name}？\n安装父目录：$dest\n不同版本分开保存，不改写旧版。\n\n" +
                if (version.fromCloud) "将从备用网盘下载，不查 SHA-256；仍检查文件长度和 ZIP。" else
                    "先尝试 GitHub 官方与 gh 代理。优先用官方 SHA-256，无法取得则可接受代理校验值。两者失败后从网盘下载同一版本，不查 SHA-256。",
            "确认转译器下载")) return@command
        if (!interactive || version !== release || dest != lib.destination) return@command
        downloads.start(DownloadKind.ENGINE, "安装转译器 · ${version.tag}", dest.toString(), Releases.transfer(version, dest)) { exe ->
            log("转译器已校验并安装：$exe")
            if (interactive) {
                status = "转译器 ${version.tag} 已安装。"
                if (engineSelection == selection) selectInstalledEngine(exe)
            }
        }
    }

    private fun selectInstalledEngine(exe: Path) {
        require(executable(exe, ENGINE)) { "找不到已安装的转译器：$exe" }
        lib.set("engine", exe.toString()); refreshPaths(); engineSelection++
        beginProbe(false)
    }
    private fun completedEngine(exe: Path) =
        downloads.rows.any { it.kind == DownloadKind.ENGINE && it.phase == DownloadPhase.DONE && it.installedPath == exe }

    fun useCompletedEngine(exe: Path) = command {
        if (!completedEngine(exe)) return@command
        if (engine != exe || !executable(exe, ENGINE)) selectInstalledEngine(exe)
        page = Section.HOME
    }
    fun openCompletedEngine(exe: Path) = command {
        if (completedEngine(exe)) Desktop.getDesktop().open(exe.parent.toFile())
    }

    private fun seedSlotFree() = !seeds.activePlan && !seeds.working
    fun installGame() = command {
        val dest = lib.destination; val selection = gameSelection
        if (!p2pReady() || !seedSlotFree() || downloads.occupied(DownloadKind.GAME)) return@command
        val limit = seeds.uploadMiB
        if (!dialogs.confirm("本体及运行程序 ZIP 将下载至：\n$dest\n\n将启用 BitTorrent：节点和 tracker 可见你的 IP，下载期间会上传，共用 ${limit} MiB/s 上传上限。安装后默认不继续做种。\n请仅获取和分享有权使用及分发的内容。已有同名目录不会覆盖。是否继续？", "确认目录与 P2P 传输")) return@command
        if (!p2pReady() || !seedSlotFree() || downloads.occupied(DownloadKind.GAME) || dest != lib.destination || limit != seeds.uploadMiB) return@command
        val job = Torrents.withUploadLimit(toolsDir, stateDir, seeds.uploadMiB).transfer(dest)
        downloads.start(DownloadKind.GAME, "下载并安装游戏及运行程序 ZIP", dest.toString(), job) { exe ->
            log("游戏已安装：$exe")
            try { if (gameSelection == selection) { lib.set("game", exe.toString()); refreshPaths() } }
            finally { EventQueue.invokeLater { command { offerSeedSettings(exe) } } }
        }
    }
    private fun offerSeedSettings(exe: Path) {
        val zip = SeedInstall.archivePath(stateDir, exe)
        val retained = if (zip != null) "游戏本体和运行程序 ZIP 已安装。原始 ZIP 保留于：\n$zip" else "游戏已安装。未能确认此安装保留的原始 ZIP；不会使用不完整的做种来源。"
        val selection = if (game == exe) "" else "\n当前游戏选择未更改。如需分享此次安装，请先选择 $exe。"
        if (dialogs.confirm("$retained$selection\n\n自愿做种可将游戏本体和原始 ZIP 分享给其他下载者，帮助他们更快完成下载。节点和 tracker 可见你的 IP，并会占用上传带宽。仅分享有权分发的内容。\n\n是否查看做种设置？打开设置不会授权上传；取消不会启用做种。", "安装完成 · 自愿分享") && interactive) {
            page = Section.DOWNLOADS; seedingExpanded = true; downloadCenterRequest++
        }
    }
    /** Scope commands to the captured installation, not the download directory currently shown in settings. */
    fun controlPart(part: SeedPart, action: PartAction) = command {
        val kind = DownloadKind.GAME
        val target = downloads.rows.firstOrNull { it.kind == kind }?.target ?: return@command
        if (!p2pReady() || !seedSlotFree()) return@command
        downloads.part(kind, part, action) {
            val approved = action != PartAction.PURGE || dialogs.confirm(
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

    fun getDlss() = command {
        val exe = lib.engine
        if (!executable(exe, ENGINE)) { dialogs.message("请先选择转译器。"); return@command }
        if (downloads.occupied(DownloadKind.DLSS) || !dialogs.confirm("将运行已选转译器的 get-dlss，从其配置的来源安装 NVIDIA 组件。是否继续？", "安装 DLSS 组件")) return@command
        if (!interactive || lib.engine != exe) return@command
        downloads.external(DownloadKind.DLSS, "安装 DLSS 组件", "由所选转译器配置决定：$exe", { meter ->
            meter(TransferMeter("DLSS 组件", "正在启动 get-dlss"))
            runEngine(checkNotNull(exe), listOf("get-dlss"), null) { meter(TransferMeter("DLSS 组件", "转译器正在执行 get-dlss；等待退出状态")) }
        }) { beginProbe(false) }
    }
    fun launch() = command {
        if (!lib.ready) { page = Section.DOWNLOADS; status = "缺少转译器或游戏入口，请先下载或选择已有文件。"; refreshPaths(); return@command }
        fun allowed() = p2pReady() && !downloads.hasExternalWorking && playChild?.isAlive != true
        check(playChild?.isAlive != true) { "上一次启动的进程仍在运行，请查看它的窗口，不要重复启动。" }
        if (!allowed()) return@command
        val report = gpu ?: run { status = "正在检测设备，请稍候。"; return@command }
        if (report.needsRepair) { offerRepair(report); return@command }
        val exe = checkNotNull(lib.engine); val gameExe = checkNotNull(lib.game)
        val frame = frameGeneration
        val args = playArguments(gameExe, frame, ::selected)
        val srMode = selected(sr).value
        val warning = Graphics.review(report, srMode, frame.backend ?: "default")
        if (warning != null) {
            if (srMode in setOf("dlss", "fsr") || frame.backend in setOf("dlss", "fsr")) { dialogs.message(warning); return@command }
            if (!dialogs.confirm("$warning\n是否使用当前设置，让转译器自行检测？", "未确认设备能力")) return@command
        }
        if (!allowed() || gpu !== report || !lib.ready || exe != lib.engine || gameExe != lib.game ||
            args != playArguments(gameExe, frameGeneration, ::selected)) return@command
        play = Play(exe, args, srMode == "dlss", frame.backend == "dlss")
        handoffStatus("启动前正在暂停传输并确认独立下载器已退出……"); beginHandoff()
    }

    private fun runEngine(exe: Path, args: List<String>, play: Play?, onStarted: () -> Unit = {}) {
        val process = ProcessBuilder(listOf(toolsDir.resolve("launch-game.exe").toString(), exe.toString()) + args)
            .redirectErrorStream(true).start()
        play?.helper = process
        try {
            if (play?.detach == true) { process.destroy(); return }
            val out = StringBuilder()
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { line ->
                if (line.startsWith("PID=")) line.substringAfter('=').toLongOrNull()?.let { pid ->
                    if (play != null) playChild = ProcessHandle.of(pid).orElse(null)
                    onStarted()
                }
                out.appendLine(line); if (out.length > 4096) out.delete(0, out.length - 4096)
                log(line)
            } }
            check(process.waitFor() == 0) { "未确认操作成功，请检查转译器窗口及运行日志。\n$out" }
        } finally {
            // Only this bundled monitor; never terminate the independent translator/console.
            if (process.isAlive) {
                if (play != null) process.destroy()
                process.waitFor() // get-dlss may still be installing; never detach it on a stream error
            }
            play?.helper = null
        }
    }
    fun openSaves() = command {
        if (locatingSaves) return@command
        val exe = lib.engine; locatingSaves = true
        background({ Translator.saves(exe) }) { result ->
            locatingSaves = false
            if (interactive) result.fold(dialogs::openFolder) { reportFailure("定位存档目录", it) }
        }
    }
    fun openDlss() = command { dialogs.openFolder(configuredFolder("VICTORY_STREAMLINE_DIR", local.resolve("victory/nvidia-sdk/Streamline/bin/x64"), lib.engine)) }
    fun openLogs() = command { dialogs.openFolder(local.resolve("victory/logs")) }
    fun openGame() = command { dialogs.openFolder(lib.game?.parent ?: error("尚未选择文件，请先到下载页导入。")) }
}
