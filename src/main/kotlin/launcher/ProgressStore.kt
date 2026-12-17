// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.sun.nio.file.ExtendedOpenOption.*
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

internal object GameLock {
    fun <T> use(data: Path, work: () -> T): T {
        val path = LocalFiles.directories(data).resolve("game.lock")
        if (!Files.notExists(path, NOFOLLOW_LINKS)) LocalFiles.file(path)
        val file = try { FileChannel.open(path, CREATE, WRITE, NOFOLLOW_LINKS, NOSHARE_READ, NOSHARE_WRITE, NOSHARE_DELETE) }
        catch (e: IOException) { throw IOException("游戏或数据操作尚未结束，无法独占 $path。请先退出游戏。", e) }
        return file.use {
            val active = ProcessHandle.allProcesses().use { processes ->
                processes.anyMatch { process ->
                    val name = pathFrom(process.info().command().orElse(null))?.fileName?.toString()
                    // Legacy installations can still have junctions into the same library.
                    adapters.any { it.binary.equals(name, true) } || VODKA_CORE.equals(name, true) ||
                        "darner.exe".equals(name, true)
                }
            }
            require(!active) { "转译器仍在运行，请先退出游戏和官方界面。" }
            work()
        }
    }
}

private val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
internal fun uniqueName() = LocalDateTime.now().format(timestamp) + "-" + UUID.randomUUID().toString().take(8)
private fun missing(path: Path) = Files.notExists(path, NOFOLLOW_LINKS)

internal data class Manifest(val hash: String, val bytes: Long, val time: Long, val count: Int, val incomplete: Boolean) {
    val summary get() = "$count 个文件 · ${formatBytes(bytes)}" + if (count == 0) "" else " · ${java.util.Date(time)}"
}

internal data class SaveComparison(
    val current: Path, val existing: Manifest?, val source: Path, val incoming: Manifest,
    val restore: Boolean, val preserve: Path?
)

internal fun manifest(root: Path, copyTo: Path? = null, allowIncomplete: Boolean = false): Manifest? {
    if (missing(root)) return null
    LocalFiles.directories(root, false)
    val parts = saveParts.filterNot { missing(root.resolve(it)) }
    if (parts.isEmpty()) return null
    val incomplete = parts.size != saveParts.size
    require(!incomplete || allowIncomplete) {
        "存档不完整，需要同时包含 saves 和 storage。请在「数据管理」中恢复备份或导入完整存档。\n$root"
    }
    val list = sortedMapOf<String, String>()
    var bytes = 0L
    var time = 0L
    var count = 0
    for (name in parts) for (p in inventoryTree(root.resolve(name))) {
        val rel = root.relativize(p)
        val target = copyTo?.resolve(rel)
        val attrs = LocalFiles.attrs(p)
        if (attrs.isDirectory) {
            list[rel.toString()] = "dir"
            if (target != null) Files.createDirectory(target)
        } else {
            list[rel.toString()] = fileDigest(p)
            if (target != null) Files.copy(p, target, NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES)
            bytes += attrs.size()
            time = maxOf(time, attrs.lastModifiedTime().toMillis())
            count++
        }
    }
    val hash = releaseHash(list.entries.joinToString("\n") { "${it.key}\u0000${it.value}" }.toByteArray())
    return Manifest(hash, bytes, time, count, incomplete)
}

internal fun copyPair(from: Path, to: Path, expected: Manifest) {
    Files.createDirectory(to)
    check(manifest(from, to)?.hash == expected.hash && manifest(to)?.hash == expected.hash) {
        "复制期间存档发生变化，请关闭游戏再试。"
    }
}

internal data class SaveRepairResult(val repaired: Int, val healthy: Int, val issues: List<String>) {
    val summary get() = if (repaired + healthy + issues.size == 0) "未找到已安装的转译器，请先安装或导入版本。"
        else "已修复 $repaired 个版本，正常 $healthy 个，未处理 ${issues.size} 个。"
    val details get() = (listOf(summary) + issues).joinToString("\n\n")
}

internal class ProgressStore(private val data: Path, val id: String = "main",
                             private val junction: (Path,Path) -> Unit = ::createJunction) {
    init { require(TorrentFiles.relative(id).nameCount == 1) }
    val current = data.resolve("Saves/$TITLE_ID/$id")
    val backups = data.resolve("Backups/$TITLE_ID/$id")
    private val registry = data.resolve("Bindings")
    private val initialized = registry.resolve("$id.initialized")

    fun profiles(): List<String> {
        val home = current.parent
        val names = linkedSetOf("main", id)
        if (!missing(home)) Files.newDirectoryStream(LocalFiles.directories(home, false)).use { dirs ->
            for (dir in dirs) {
                val name = dir.fileName.toString()
                if (!name.startsWith('.') && runCatching {
                    TorrentFiles.relative(name)
                    LocalFiles.attrs(dir).isDirectory &&
                        saveParts.all { LocalFiles.attrs(dir.resolve(it)).isDirectory }
                }.getOrDefault(false)) names.add(name)
            }
        }
        return names.toList().sorted()
    }

    val history = SaveHistory(backups)
    var warn: (String) -> Unit = {}
    fun lastBackup(): Path? = history.list(warn).firstOrNull()?.path

    private fun readCurrent(): Manifest? {
        val result = manifest(current)
        check(result != null || (missing(initialized) && lastBackup() == null)) {
            "找不到统一存档。请在「数据管理」中恢复备份或导入完整存档。\n$current"
        }
        return result
    }

    private fun knownOrigin(info: Manifest) =
        history.list().firstOrNull { it.hash == info.hash && it.origin.isNotBlank() }?.origin.orEmpty()

    private fun protect(source: Path, info: Manifest, reason: String): Path {
        val last = history.list().firstOrNull { it.kind == BackupKind.BEFORE }
        if (last != null && last.hash == info.hash && runCatching { history.verify(last) }.isSuccess) return last.path
        return history.create(source, info, BackupKind.BEFORE, reason, knownOrigin(info), warn = warn)
    }

    fun automaticBackup(afterExit: Boolean, origin: String = ""): Path? {
        val info = readCurrent() ?: return null
        if (info.count == 0 || info.bytes == 0L) return null
        if (afterExit) {
            Thread.sleep(500)
            check(manifest(current)?.hash == info.hash) { "退出后存档仍在写入，已跳过本次备份。" }
        }
        val last = history.list(warn).firstOrNull { it.kind != BackupKind.BEFORE }
        if (last != null && last.hash == info.hash && runCatching { history.verify(last) }.isSuccess) return null
        return history.create(current, info, BackupKind.AUTO, if (afterExit) "退出后" else "启动前",
            if (afterExit) origin else knownOrigin(info), warn = warn)
    }

    fun backupNow(name: String = ""): Path {
        val info = checkNotNull(readCurrent()) { "尚无统一存档。" }
        return history.create(current, info, BackupKind.MANUAL, "立即备份", knownOrigin(info), saveName(name))
    }

    fun export(parent: Path, item: SaveSnapshot? = null): Path {
        require(!parent.startsWith(data)) { "请选择启动器数据目录以外的位置。" }
        val output = LocalFiles.directories(parent, false).resolve("$TITLE_ID-${uniqueName()}")
        val info = if (item == null) checkNotNull(readCurrent()) { "尚无统一存档。" } else history.verify(item)
        copyPair(item?.path ?: current, output, info)
        LocalFiles.save(output.resolve("sha256"), info.hash)
        return output
    }

    // A paired swap renames the parent, so both junctions always refer to the same generation.
    private fun replace(source: Path, info: Manifest, expected: Manifest?, preserve: Path? = null, reason: String = "接入前") {
        // The user compared these contents. Do not overwrite a different generation.
        val previous = manifest(current, allowIncomplete = preserve != null)
        check(previous?.hash == expected?.hash) { "当前存档已变化，请重新核对两份进度。" }
        val root = LocalFiles.directories(current.parent)
        val stage = Files.createTempDirectory(root, ".switch-")
        val next = stage.resolve("next")
        val old = preserve ?: stage.resolve("previous")
        // The selected snapshot may be the oldest pre-operation backup. Stage it
        // before publishing (and rotating) the snapshot of the current progress.
        copyPair(source, next, info)
        if (previous != null && !previous.incomplete && previous.count > 0 && previous.hash != info.hash)
            protect(current, previous, reason)
        check(manifest(current, allowIncomplete = preserve != null)?.hash == expected?.hash) {
            "存档在准备替换时发生变化，已保留当前进度。"
        }
        if (!missing(current)) {
            require(Files.newDirectoryStream(current).use { entries -> entries.all { it.fileName.toString() in saveParts } })
            Files.move(current, old)
        }
        try { Files.move(next, current) }
        catch (failure: Exception) {
            if (!missing(old)) Files.move(old, current)
            throw failure
        }
        if (preserve == null && !missing(old)) removePrivateTree(old)
        Files.delete(stage)
    }

    fun importPair(source: Path, restore: Boolean, confirm: (SaveComparison) -> Boolean) {
        if (restore) require(source.parent == backups) { "请选择当前档案的备份。" }
        val info = checkNotNull(manifest(source)) { "请选择包含 saves 和 storage 的目录。" }
        if (restore || !missing(source.resolve("sha256")))
            require(LocalFiles.read(source.resolve("sha256")) == info.hash) { "备份校验失败，保留当前进度。" }
        // Only explicit recovery accepts an incomplete destination. Keep its original
        // directory intact and separate from verified, restorable snapshots.
        val existing = manifest(current, allowIncomplete = true)
        val preserve = if (existing?.incomplete == true) backups.resolve("incomplete-${uniqueName()}") else null
        if (!confirm(SaveComparison(current, existing, source, info, restore, preserve))) return
        if (existing?.hash == info.hash) return
        check(manifest(current, allowIncomplete = true)?.hash == existing?.hash) { "当前存档已变化，请重新核对两份进度。" }
        // External originals are left in place. Only the progress being replaced
        // uses an undo slot; the incoming pair is verified again in staging.
        replace(source, info, existing, preserve, if (restore) "恢复前" else "导入前")
        LocalFiles.save(initialized, TITLE_ID)
    }

    fun bind(plan: RuntimePlan, confirm: (String) -> Boolean) {
        connect(plan.profile, confirm)
        automaticBackup(afterExit = false)
    }

    // Like launch, the caller holds GameLock. No game, cache or runtime setup is needed.
    fun repairInstalled(root: Path, confirm: (String) -> Boolean): SaveRepairResult {
        checkNotNull(readCurrent()) { "当前档案还没有存档。请先启动一次游戏或导入进度。" }
        var repaired = 0
        var healthy = 0
        val issues = mutableListOf<String>()
        for (adapter in adapters) {
            val engines = try { localEngines(adapter, root) { issues.add(it) } }
            catch (e: Exception) {
                issues.add("${adapter.title} 扫描失败\n${e.message}")
                continue
            }
            for (engine in engines) try {
                check(!engine.changed) { "转译器文件已变化，请重新导入完整目录。" }
                LocalFiles.directories(engine.folder, false)
                LocalFiles.directories(engine.profile)
                if (connect(engine.profile, confirm, manual = true)) repaired++ else healthy++
            } catch (e: Exception) {
                issues.add("${adapter.title} · ${engine.label}\n${e.message ?: e}")
            }
        }
        return SaveRepairResult(repaired, healthy, issues)
    }

    private fun localProgress(folder: Path, links: SaveLinks): Manifest? {
        if (links.local.isEmpty()) return null
        if (links.local.size == saveParts.size) return checkNotNull(manifest(folder))
        val only = LocalFiles.directories(folder.resolve(links.local.single()), false)
        require(Files.newDirectoryStream(only).use { !it.iterator().hasNext() }) {
            "本地存档不完整，已保留原目录。请先备份并核对 saves 和 storage。\n$folder"
        }
        return null
    }

    // A path can be reused by a fresh install. Never use its old record to decide
    // what to move, which save to back up, or which files are safe to remove.
    private fun connect(profile: Path, confirm: (String) -> Boolean, manual: Boolean = false): Boolean {
        LocalFiles.directories(profile, false)
        for (path in listOf(profile.parent, profile)) require(missing(path.resolve("import-pending"))) {
            "检测到未完成的存档导入，请先备份并处理 $path 下的 import-pending。"
        }
        val key = releaseHash(TorrentFiles.key(profile).toByteArray())
        val record = registry.resolve("$key.txt")
        val prior = if (!missing(record)) LocalFiles.read(record) else null
        val existing = readCurrent()
        val links = SaveLinks(profile, current)
        val bound = links.bound
        val firstMain = !manual && id == "main" && (prior == null || (bound != null && bound != current))
        check(existing != null || firstMain) {
            "档案 $id 没有可用进度，请在「数据管理」中导入或恢复存档。\n$current"
        }
        if (bound != null && bound != current) {
            // Switching links leaves the other library intact. Never spend an
            // undo slot simply for changing profiles or repairing links.
            checkNotNull(manifest(bound)) { "原档案不完整，已保留原联接。\n$bound" }
        }
        val local = localProgress(profile, links)
        if (local != null && local.count > 0 && local.hash != existing?.hash) {
            if (existing != null && existing.count > 0) protect(current, existing, "进度冲突前")
            val snapshot = protect(profile, local, "本地进度")
            if (existing == null || existing.count == 0) {
                check(!manual || confirm("当前档案 $id 为空。已备份本地进度，是否导入并接入该档案？\n$profile\n${local.summary}")) {
                    "已保留本地进度。\n$profile"
                }
                replace(snapshot, local, existing)
            } else {
                check(confirm("两份进度均已备份。\n统一库：$current\n${existing.summary}\n本地：$profile\n${local.summary}\n继续使用统一库？如需本地进度，请取消后在数据管理中导入上面的本地目录。")) {
                    "未接入存档，保留了两份进度。"
                }
                check(manifest(current)?.hash == existing.hash) { "确认期间统一存档已变化，请重新核对。" }
            }
        } else if (existing == null) {
            for (name in saveParts) LocalFiles.directories(current.resolve(name))
        }
        if (missing(initialized)) LocalFiles.save(initialized, TITLE_ID)
        if (links.intact) {
            if (prior == current.toString()) return false
            LocalFiles.save(record, current.toString())
        } else {
            links.install(junction) { previous ->
                check(localProgress(previous, links)?.hash == local?.hash) {
                    "接入期间本地存档已变化，已保留原目录。请重新核对。"
                }
                LocalFiles.save(record, current.toString())
            }
        }
        return true
    }
}
