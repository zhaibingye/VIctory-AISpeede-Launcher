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

private val pair = listOf("saves", "storage")
private val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
private fun uniqueName() = LocalDateTime.now().format(timestamp) + "-" + UUID.randomUUID().toString().take(8)
private fun missing(path: Path) = Files.notExists(path, NOFOLLOW_LINKS)
private fun isLink(path: Path) = !missing(path) && (Files.getAttribute(path, "dos:attributes", NOFOLLOW_LINKS) as Int) and 0x400 != 0

internal fun createJunction(link: Path, target: Path) {
    require(missing(link))
    LocalFiles.directories(link.parent, false)
    LocalFiles.directories(target, false)
    val ps = Path.of(System.getenv("SystemRoot"), "System32/WindowsPowerShell/v1.0/powershell.exe")
    val command = ProcessBuilder(ps.toString(), "-NoProfile", "-NonInteractive", "-Command",
        "\$ErrorActionPreference='Stop'; New-Item -ItemType Junction -Path \$env:LINK_DEST -Target \$env:LINK_SOURCE | Out-Null")
    command.environment().putAll(mapOf("LINK_DEST" to link.toString(), "LINK_SOURCE" to target.toString()))
    val process = command.redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0 && isLink(link) && Files.isSameFile(link, target)) {
        "无法建立存档目录联接，请使用本地 NTFS 目录：$link\n$output"
    }
}

private data class Manifest(val hash: String, val bytes: Long, val time: Long, val count: Int) {
    val summary get() = "$count 个文件 · $bytes 字节" + if (count == 0) "" else " · ${java.util.Date(time)}"
}

private fun manifest(root: Path, copyTo: Path? = null): Manifest? {
    if (missing(root)) return null
    LocalFiles.directories(root, false)
    if (pair.all { missing(root.resolve(it)) }) return null
    require(pair.all { !missing(root.resolve(it)) }) { "存档不完整，必须同时包含 saves 和 storage：$root" }
    val list = sortedMapOf<String, String>()
    var bytes = 0L
    var time = 0L
    var count = 0
    for (name in pair) for (p in inventoryTree(root.resolve(name))) {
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
    return Manifest(hash, bytes, time, count)
}

private fun copyPair(from: Path, to: Path, expected: Manifest) {
    Files.createDirectory(to)
    check(manifest(from, to)?.hash == expected.hash && manifest(to)?.hash == expected.hash) {
        "复制期间存档发生变化，请关闭游戏再试。"
    }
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
                        pair.all { LocalFiles.attrs(dir.resolve(it)).isDirectory }
                }.getOrDefault(false)) names.add(name)
            }
        }
        return names.toList().sorted()
    }

    fun lastBackup(): Path? {
        if (missing(backups)) return null
        return Files.newDirectoryStream(LocalFiles.directories(backups, false)).use { children ->
            children.filter { !it.fileName.toString().startsWith(".") && Files.isRegularFile(it.resolve("sha256"), NOFOLLOW_LINKS) }
                .maxByOrNull { it.fileName.toString() }
        }
    }

    private fun readCurrent(): Manifest? {
        val result = manifest(current)
        check(result != null || missing(initialized)) { "统一存档库已丢失，请先从备份恢复：$current" }
        return result
    }

    private fun backup(source: Path, info: Manifest, force: Boolean = false): Path {
        val root = LocalFiles.directories(backups)
        val previous = lastBackup()
        if (!force && previous != null && LocalFiles.read(previous.resolve("sha256")) == info.hash &&
            manifest(previous)?.hash == info.hash) return previous
        val stage = Files.createTempDirectory(root, ".backup-")
        val folder = stage.resolve("snapshot")
        copyPair(source, folder, info)
        LocalFiles.save(folder.resolve("sha256"), info.hash)
        val result = Files.move(folder, root.resolve(uniqueName()))
        Files.delete(stage)
        return result
    }

    fun backupNow(): Path = backup(current, checkNotNull(readCurrent()) { "尚无统一存档。" }, true)

    fun export(parent: Path): Path {
        require(!parent.startsWith(data)) { "请选择启动器数据目录以外的位置。" }
        val output = LocalFiles.directories(parent, false).resolve("$TITLE_ID-${uniqueName()}")
        val info = checkNotNull(readCurrent()) { "尚无统一存档。" }
        copyPair(current, output, info)
        LocalFiles.save(output.resolve("sha256"), info.hash)
        return output
    }

    // A paired swap renames the parent, so both junctions always refer to the same generation.
    private fun replace(source: Path, info: Manifest, expected: Manifest?) {
        // The user compared these contents. Do not overwrite a different generation.
        val previous = manifest(current)
        check(previous?.hash == expected?.hash) { "当前存档已变化，请重新核对两份进度。" }
        if (previous != null) backup(current, previous)
        val root = LocalFiles.directories(current.parent)
        val stage = Files.createTempDirectory(root, ".switch-")
        val next = stage.resolve("next")
        val old = stage.resolve("previous")
        copyPair(source, next, info)
        check(manifest(current)?.hash == expected?.hash) { "存档在准备替换时发生变化，已保留当前进度。" }
        if (!missing(current)) {
            require(Files.newDirectoryStream(current).use { entries -> entries.all { it.fileName.toString() in pair } })
            Files.move(current, old)
        }
        try { Files.move(next, current) }
        catch (failure: Exception) {
            if (!missing(old)) Files.move(old, current)
            throw failure
        }
        if (!missing(old)) removePrivateTree(old)
        Files.delete(stage)
    }

    fun importPair(source: Path, restore: Boolean, confirm: (String) -> Boolean) {
        val info = checkNotNull(manifest(source)) { "请选择包含 saves 和 storage 的目录。" }
        if (restore || !missing(source.resolve("sha256")))
            require(LocalFiles.read(source.resolve("sha256")) == info.hash) { "备份校验失败，保留当前进度。" }
        val existing = if (restore) manifest(current) else readCurrent()
        if (!confirm("选中进度：$source\n${info.summary}\n当前进度：$current\n${existing?.summary ?: "尚无存档"}\n将先备份，再整对替换，不合并文件。继续吗？")) return
        val verified = backup(source, info)
        replace(verified, info, existing)
        LocalFiles.save(initialized, TITLE_ID)
    }

    fun bind(plan: RuntimePlan, confirm: (String) -> Boolean) {
        val profile = plan.profile
        LocalFiles.directories(profile, false)
        for (path in listOf(profile.parent, profile)) require(missing(path.resolve("import-pending"))) {
            "检测到未完成的存档导入，请先备份并处理 $path 下的 import-pending。"
        }
        val key = releaseHash(TorrentFiles.key(profile).toByteArray())
        val record = registry.resolve("$key.txt")
        val prior = if (!missing(record)) LocalFiles.read(record) else null
        var existing = readCurrent()
        check(id == "main" || existing != null) { "当前档案 $id 没有可用进度，请先导入或恢复存档。" }
        if (prior != null) {
            val bound = Path.of(prior)
            require(bound.parent == current.parent && bound.normalize() == bound) {
                "存档库位置已变化，未改动旧联接。请在新副本中导入或恢复完整备份。原位置：$bound，当前位置：$current"
            }
            for (name in pair) {
                val link = profile.resolve(name)
                val target = LocalFiles.directories(bound.resolve(name), false)
                check(isLink(link) && Files.isSameFile(link, target)) { "存档联接丢失或被替换，已停止启动：$link" }
            }
            if (bound == current) {
                backup(current, checkNotNull(existing))
                return
            }
            ProgressStore(data, bound.fileName.toString()).backupNow()
        }
        val local = if (prior == null) manifest(profile) else null
        if (existing != null && existing.count > 0 && local != null) backup(current, existing)
        if (local != null) {
            val snapshot = backup(profile, local)
            if (existing == null || existing.count == 0) replace(snapshot, local, existing)
            else if (local.count > 0 && local.hash != existing.hash) {
                check(confirm("两份进度均已备份。\n统一库：$current\n${existing.summary}\n本地：$profile\n${local.summary}\n继续使用统一库？如需本地进度，请取消后在数据管理中导入上面的本地目录。")) {
                    "未接入存档，保留了两份进度。"
                }
            }
        }
        if (manifest(current) == null) for (name in pair) LocalFiles.directories(current.resolve(name))
        existing = checkNotNull(manifest(current))
        backup(current, existing)
        LocalFiles.save(initialized, TITLE_ID)

        val stage = Files.createTempDirectory(profile, ".binding-")
        val moved = mutableListOf<String>()
        val installed = mutableListOf<String>()
        try {
            for (name in pair) junction(stage.resolve(name), current.resolve(name))
            for (name in pair) {
                val link = profile.resolve(name)
                if (!missing(link)) {
                    Files.move(link, stage.resolve("old-$name"))
                    moved.add(name)
                }
                Files.move(stage.resolve(name), link)
                installed.add(name)
                check(isLink(link) && Files.isSameFile(link, current.resolve(name)))
            }
            LocalFiles.save(record, current.toString())
        } catch (failure: Exception) {
            for (name in installed.asReversed()) Files.move(profile.resolve(name), stage.resolve(name))
            for (name in moved.asReversed()) Files.move(stage.resolve("old-$name"), profile.resolve(name))
            throw failure
        } finally {
            for (name in pair) {
                val pending = stage.resolve(name)
                if (isLink(pending) && Files.isSameFile(pending, current.resolve(name))) Files.delete(pending)
            }
        }
        for (name in moved) {
            val old = stage.resolve("old-$name")
            if (prior == null) removePrivateTree(old) else Files.delete(old)
        }
        Files.delete(stage)
    }
}
