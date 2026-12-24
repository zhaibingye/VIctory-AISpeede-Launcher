// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import javax.swing.Timer

internal data class ArchiveSet(val format: String, val stem: String, val parts: List<Path>) {
    val first get() = parts.first()
    fun destination(parent: Path): Path {
        require(first.root == parent.root) { "请在压缩包所在的磁盘上选择解压位置。" }
        val base = stem.trim().trimEnd('.').ifEmpty { "解压文件" }
        return (0..999).asSequence().map { parent.resolve(if (it == 0) base else "$base ($it)") }
            .firstOrNull { Files.notExists(it, NOFOLLOW_LINKS) } ?: error("没有可用的新文件夹名称。")
    }
}

private val numbered = Regex("""(.+)\.(zip|7z)\.(\d{3,5})""", RegexOption.IGNORE_CASE)
private val rarParts = Regex("""(.+)\.part(\d{1,5})\.rar""", RegexOption.IGNORE_CASE)
private val oldParts = Regex("""(.+)\.([rz])(\d{2,5})""", RegexOption.IGNORE_CASE)

internal fun archiveSet(input: Path): ArchiveSet {
    val file = input.toAbsolutePath().normalize()
    require(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "请选择一个本地 ZIP、7z、RAR 文件或其中一卷。" }
    require(listOf(dataDir, toolsDir, engineRoot, installDir.resolve("app"), installDir.resolve("runtime")).none(file::startsWith)
        && file.none { it.toString().startsWith(".victory-download-", true) }) {
        "不能处理启动器管理的安装文件、下载任务或存档。请选择独立下载的压缩包。"
    }
    val name = file.fileName.toString()
    val dir = file.parent
    fun volumes(prefix: String, suffix: String, width: Int, first: Int): List<Path> {
        val pattern = Regex(Regex.escape(prefix) + """(\d{1,5})""" + Regex.escape(suffix), RegexOption.IGNORE_CASE)
        val found = sortedMapOf<Int, Path>()
        Files.newDirectoryStream(dir).use { files ->
            for (p in files) {
                val digits = pattern.matchEntire(p.fileName.toString())?.groupValues?.get(1) ?: continue
                val index = digits.toInt()
                require(index in first..9999 && found.put(index, p) == null) { "存在同号分卷或分卷编号不受支持。请单独存放同一组分卷。" }
            }
        }
        if (found.isEmpty()) return emptyList()
        return (first..found.lastKey()).map { i ->
            found[i] ?: error("缺少分卷 $prefix${i.toString().padStart(width, '0')}$suffix，请补齐后重试。")
        }
    }
    numbered.matchEntire(name)?.let {
        val (stem, type, n) = it.destructured
        return ArchiveSet(type.lowercase() + ".001", stem, volumes("$stem.$type.", "", n.length, 1))
    }
    rarParts.matchEntire(name)?.let {
        val (stem, n) = it.destructured
        return ArchiveSet("rar", stem, volumes("$stem.part", ".rar", n.length, 1))
    }
    val old = oldParts.matchEntire(name)
    val stem = old?.groupValues?.get(1) ?: name.substringBeforeLast('.')
    val type = when (old?.groupValues?.get(2)?.lowercase()) {
        "r" -> "rar"
        "z" -> "zip"
        else -> name.substringAfterLast('.').lowercase()
    }
    require(type in listOf("zip", "7z", "rar")) { "支持 ZIP、7z、RAR 及分卷。请勿选择自解压 EXE。" }
    val main = if (old == null) file else dir.resolve("$stem.$type")
    require(Files.isRegularFile(main, NOFOLLOW_LINKS)) { "缺少 ${main.fileName}，请把同一组分卷放在一起。" }
    val more = when (type) {
        "rar" -> volumes("$stem.r", "", 2, 0)
        "zip" -> volumes("$stem.z", "", 2, 1)
        else -> emptyList()
    }
    return ArchiveSet(type, stem, listOf(main) + more)
}

internal data class UnpackProgress(val phase: String, val packed: Long = 0, val total: Long = 0,
    val stable: Long = 0, val extreme: Long = 0, val done: Long = 0, val released: Long = 0,
    val free: Long = 0, val pid: Long = 0, val detail: String = "") {
    val terminal get() = phase in setOf("error", "password", "lost", "done", "leftover", "stopped")
    val complete get() = phase in setOf("done", "leftover")
    fun required(fast: Boolean) = if (fast) extreme else stable
    companion object {
        fun parse(record: String): UnpackProgress {
            val v = record.split('\t', limit = 10)
            require(v.size == 10)
            val n = v.subList(1, 9).map { it.toLong().also { number -> require(number >= 0) } }
            return UnpackProgress(v.first(), n[0], n[1], n[2], n[3], n[4], n[5], n[6], n[7], v.last())
        }
    }
}

internal class UnpackController(private val app: LauncherState, private val home: Path = dataDir.resolve("Unpack"),
                                private val worker: Path = toolsDir.resolve("unpack.exe")) {
    private val record = home.resolve("selection")
    private val checkpoint = home.resolve("checkpoint")
    private val status = home.resolve("status")
    private val pause = home.resolve("pause")
    private val stop = home.resolve("stop")
    private val timer = Timer(380) { poll() }
    private var child: Process? = null
    private var attached: ProcessHandle? = null
    private var sample = 0L
    private var previous = 0L
    var speed by mutableStateOf(0L)
        private set
    var archive by mutableStateOf<ArchiveSet?>(null)
        private set
    var destination by mutableStateOf<Path?>(null)
        private set
    var progress by mutableStateOf<UnpackProgress?>(null)
        private set
    var fast by mutableStateOf(false)
    var running by mutableStateOf(false)
        private set
    var resumable by mutableStateOf(false)
        private set
    var expanded by mutableStateOf(app.lib.get("unpack.intro") != "hidden")
        private set
    var message by mutableStateOf("")
        private set
    val busy get() = running || progress?.phase in setOf("opening", "testing", "paused", "stopping")
    val active get() = child?.isAlive == true || attached?.isAlive == true
    val game: Path? get() {
        val now = progress?.takeIf { it.complete && it.detail.isNotEmpty() } ?: return null
        val dir = destination ?: return null
        return pathFrom(now.detail)?.let { dir.resolve(it).normalize() }?.takeIf { it.startsWith(dir) && executable(it, GAME) }
    }

    private fun attempt(action: () -> Unit) {
        try { message = ""; action() }
        catch (e: Exception) { message = e.message ?: "解压任务失败。请检查文件路径。" }
    }
    fun toggleIntro() = attempt {
        app.lib.set("unpack.intro", if (expanded) "hidden" else "visible")
        expanded = !expanded
    }
    fun restore() = attempt {
        if (!Files.isRegularFile(record, NOFOLLOW_LINKS)) return@attempt
        val lines = LocalFiles.read(record, 4L * 1024 * 1024).lines()
        require(lines.size >= 5)
        val parts = lines.drop(4).map { Path.of(it) }
        require(parts.all { it.isAbsolute } && parts.size <= 10000)
        archive = ArchiveSet(lines[0], lines[1], parts)
        destination = Path.of(lines[2])
        fast = lines[3] == "extreme"
        val last = readStatus()
        progress = last
        if (last != null && !last.terminal) {
            attached = ProcessHandle.of(last.pid).orElse(null)?.takeIf {
                pathFrom(it.info().command().orElse(null)) == worker
            }
        }
        resumable = Files.isRegularFile(checkpoint, NOFOLLOW_LINKS) && last?.complete != true
        if (active) {
            running = resumable || last?.phase in setOf("running", "stopping")
            timer.start()
        } else if (last?.terminal != true) interrupted()
    }
    private fun readStatus() = if (Files.isRegularFile(status, NOFOLLOW_LINKS))
        UnpackProgress.parse(LocalFiles.read(status, 65536)) else null

    // The worker holds this file exclusively, including when this UI has been restarted.
    private fun requireIdle() {
        val lock = home.resolve("worker.lock")
        if (Files.exists(lock, NOFOLLOW_LINKS)) {
            check(runCatching { Files.newInputStream(LocalFiles.file(lock), NOFOLLOW_LINKS).use {} }.isSuccess) {
                "后台解压任务尚未结束，请稍后重试。"
            }
        }
    }

    private fun interrupted() {
        running = false
        val lost = resumable && LocalFiles.read(checkpoint).endsWith(" 1")
        progress = UnpackProgress(if (lost) "lost" else "error", detail = when {
            lost -> "极限模式在解压途中中断。请保留已解压文件，重新下载原压缩包。"
            resumable -> "解压中断，可以核对已完成的文件并继续。"
            else -> "上次分析未完成。请重新分析压缩包。"
        })
    }
    private fun poll() {
        val alive = active
        val next = runCatching {
            val p = readStatus()
            if (p?.phase == "ready" && !running) p.copy(free = destination!!.parent.toFile().usableSpace) else p
        }.getOrNull()
        if (next != null) {
            val now = System.currentTimeMillis()
            if (next.phase != progress?.phase || next.done < previous) {
                sample = now; previous = next.done; speed = 0
            } else if (now - sample >= 1000) {
                speed = (next.done - previous) * 1000 / (now - sample)
                sample = now; previous = next.done
            }
            progress = next
        }
        if (!alive) {
            timer.stop()
            running = false
            resumable = Files.isRegularFile(checkpoint, NOFOLLOW_LINKS) && next?.complete != true
            if (next?.terminal != true) attempt { interrupted() }
        }
    }
    fun select() = attempt {
        app.dialogs.select(archive?.first?.parent ?: app.lib.destination, "选择压缩包或任意分卷", false)?.let { choose(it) }
    }
    fun choose(path: Path) = attempt {
        if (busy || resumable || progress?.phase == "ready") return@attempt
        val selected = archiveSet(path)
        val folder = selected.destination(selected.first.parent)
        archive = selected; destination = folder
        fast = false; progress = null
        analyze()
    }
    fun changeDestination() = attempt {
        val source = archive ?: return@attempt
        if (busy || resumable) return@attempt
        val parent = app.dialogs.select(destination!!.parent, "选择父目录，工具会新建解压文件夹", true) ?: return@attempt
        val folder = source.destination(parent)
        if (folder == destination) return@attempt
        destination = folder
        if (progress?.phase == "ready") saveSelection()
    }
    private fun saveSelection() {
        val a = checkNotNull(archive)
        val fields = listOf(a.format, a.stem, destination.toString(), if (fast) "extreme" else "stable") + a.parts.map { it.toString() }
        LocalFiles.save(record, fields.joinToString("\n"))
    }
    fun analyze(text: String = "") = attempt {
        if (active || busy) return@attempt
        val source = archive ?: return@attempt
        val passwords = text.lines().filter(String::isNotEmpty).distinct()
        require(passwords.size <= 64 && passwords.all { it.length <= 1024 && '\u0000' !in it }) { "最多可尝试 64 个密码，每个不超过 1024 个字符。" }
        require(archiveSet(source.first) == source) { "分卷列表已变化，请检查原下载文件。" }
        require(Files.isRegularFile(worker) && Files.isRegularFile(worker.resolveSibling("7z.dll"))) { "缺少解压引擎，请使用完整的启动器安装包。" }
        LocalFiles.directories(home)
        requireIdle()
        listOf(status, pause, stop).forEach { Files.deleteIfExists(it) }
        if (!resumable) Files.deleteIfExists(checkpoint)
        saveSelection()
        val request = listOf(if (resumable) "resume" else "new", source.format, destination, source.parts.size) +
            source.parts + passwords.size + passwords
        val proc = ProcessBuilder(worker.toString(), "--unpack").directory(home.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        child = proc; attached = null
        progress = UnpackProgress("opening")
        timer.start()
        try {
            proc.outputStream.write(request.joinToString("\n", postfix = "\n").toByteArray())
            proc.outputStream.flush()
        } catch (e: Exception) { proc.outputStream.close(); throw e }
    }
    fun launch() = attempt {
        val a = archive ?: return@attempt
        val p = progress ?: return@attempt
        if (running || p.phase != "ready" || p.free < p.required(fast)) return@attempt
        val warning = if (fast) "极限模式中途断电或强制关闭，可能需要重新下载。" else "如需中断，请使用「停止并保留进度」。"
        val volumes = if (a.parts.size == 1) "此压缩包" else "全部 ${a.parts.size} 个分卷"
        if (app.dialogs.choose("${a.first}\n\n将解压到 $destination\n工具会逐步删除${volumes}的原始数据，无法还原压缩包。$warning",
                "确认原地解压", "解压并释放空间") != DialogChoice.ACCEPT) return@attempt
        val proc = child ?: return@attempt
        check(proc.isAlive && progress?.phase == "ready") { "分析结果已过期，请重新选择。" }
        saveSelection()
        val mode = if (fast) "GO EXTREME" else "GO STABLE"
        val location = if (resumable) "" else "\t$destination"
        proc.outputStream.use { it.write("$mode$location\n".toByteArray()) }
        running = true
    }
    fun pauseOrResume() = attempt {
        if (!active || !running) return@attempt
        if (Files.exists(pause)) Files.delete(pause) else LocalFiles.save(pause, "1")
    }
    fun requestStop() = attempt {
        if (active) LocalFiles.save(stop, "1")
    }
    fun open() = attempt { app.dialogs.openFolder(checkNotNull(destination)) }
    private fun closeScan() {
        if (running) return
        child?.outputStream?.close()
        if (child?.isAlive == true) check(child!!.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) { "仍在结束分析，请稍后再试。" }
        timer.stop()
    }
    fun clear() = attempt {
        if (busy) return@attempt
        if (resumable && !app.dialogs.confirm("放弃后将失去本次续解记录，可能需要重新下载。已解压的文件和剩余原包会留在原处。", "放弃续解记录？")) return@attempt
        closeScan()
        if (Files.exists(home, NOFOLLOW_LINKS)) {
            LocalFiles.directories(home, false)
            requireIdle()
            listOf(record,checkpoint,status,pause,stop).forEach { Files.deleteIfExists(it) }
        }
        archive=null; destination=null; progress=null; resumable=false; fast=false
    }
    fun dispose() {
        timer.stop()
        if (!running) try {
            if (progress?.phase == "testing") requestStop()
            child?.outputStream?.close()
        } catch (_: java.io.IOException) { /* The helper may have already closed the pipe. */ }
    }
}
