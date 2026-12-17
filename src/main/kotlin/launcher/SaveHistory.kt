// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

internal val exitBackupError get() = dataDir.resolve("exit-backup-error.txt")

// jpackage on Windows can insert a second launcher process before the JVM.
// Only the guard owning this installation's game.lock may invoke the worker.
internal fun exitBackup(args: Array<String>): Int {
    if (args.size != 4) return 2
    val guard = generateSequence(ProcessHandle.current().parent().orElse(null)) { it.parent().orElse(null) }
        .take(2).firstOrNull { it.pid() == args[1].toLongOrNull() } ?: return 2
    if (pathFrom(guard.info().command().orElse(null)) != toolsDir.resolve("launch-game.exe")) return 2
    return try {
        val store = ProgressStore(dataDir, args[2])
        val warnings = mutableListOf<String>()
        store.warn = { warnings.add(it) }
        store.automaticBackup(afterExit = true, origin = args[3])
        if (warnings.isNotEmpty()) LocalFiles.save(exitBackupError, warnings.distinct().joinToString("\n").take(3500))
        0
    } catch (e: Exception) {
        // The next interactive launch reports the failure. No jpackage error
        // dialog should block the headless worker while the guard holds the lock.
        val recorded = runCatching {
            LocalFiles.save(exitBackupError, "退出备份失败。已保留原有备份。\n${e.message.orEmpty()}".take(3500))
        }.isSuccess
        if (recorded) 0 else 1
    }
}

internal const val SAVE_LIMIT = 3
internal const val SAVE_NAME_LIMIT = 48
internal enum class BackupKind(val title: String) {
    AUTO("自动备份"), MANUAL("手动备份"), BEFORE("操作前备份")
}

internal data class SaveSnapshot(
    val path: Path, val kind: BackupKind, val name: String, val time: String,
    val origin: String, val reason: String, val bytes: Long, val count: Int, val hash: String
) {
    val title get() = name.ifBlank { time }
    val detail get() = "${origin.ifBlank { "来源未知" }}  ·  ${formatBytes(bytes)}  ·  $count 个文件"
}

internal fun saveName(input: String): String = input.trim().also { name ->
    require(name.length <= SAVE_NAME_LIMIT && name.none { it.isISOControl() }) { "备份名称请使用不超过 $SAVE_NAME_LIMIT 个字符的单行文字。" }
}

private val batch = Regex("""\d{8}-\d{6}-\d{3}-[a-f0-9]{8}(-v3)?""")
private val stamp = DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss-SSS").withResolverStyle(java.time.format.ResolverStyle.STRICT)
private val display = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
private const val META = "backup.json"

// Only original VIctory batches have no metadata. Never reinterpret a damaged new
// manual backup as a legacy auto backup just because its JSON is missing.
internal class SaveHistory(private val root: Path) {
    private fun read(path: Path): SaveSnapshot {
        val key = path.fileName.toString()
        require(path.parent == root && batch.matches(key))
        val time = LocalDateTime.parse(key.take(19), stamp).format(display)
        LocalFiles.directories(path, false)
        val digest = LocalFiles.read(path.resolve("sha256"))
        require(digest.matches(Regex("[0-9a-f]{64}")))
        val meta = path.resolve(META)
        val legacy = Files.notExists(meta, NOFOLLOW_LINKS)
        val expected = (saveParts + "sha256").toMutableSet()
        if (!legacy) expected.add(META)
        require(Files.newDirectoryStream(path).use { files -> files.map { it.fileName.toString() }.toSet() == expected })
        for (name in saveParts) require(LocalFiles.attrs(path.resolve(name)).isDirectory)
        if (legacy) {
            require(!key.endsWith("-v3"))
            val info = checkNotNull(manifest(path))
            require(info.hash == digest)
            return SaveSnapshot(path, BackupKind.AUTO, "", time, "", "旧版备份", info.bytes, info.count, digest)
        }
        val json = JsonParser.parseString(LocalFiles.read(meta)).asJsonObject
        require(json["hash"].asString == digest && json["createdAt"].asString == time)
        return SaveSnapshot(path, BackupKind.valueOf(json["type"].asString), saveName(json["name"].asString),
            time, json["origin"].asString, json["reason"].asString, json["bytes"].asLong, json["count"].asInt, digest)
            .also { require(it.count >= 0 && it.bytes >= 0) }
    }

    fun list(warn: (String) -> Unit = {}): List<SaveSnapshot> {
        if (Files.notExists(root, NOFOLLOW_LINKS)) return emptyList()
        return Files.newDirectoryStream(LocalFiles.directories(root, false)).use { dirs ->
            dirs.filter { batch.matches(it.fileName.toString()) }.mapNotNull { path ->
                try { read(path) } catch (e: Exception) {
                    warn("备份无法读取，已保留原目录。$path  ${e.message.orEmpty()}")
                    null
                }
            }.sortedByDescending { it.path.fileName.toString() }
        }
    }

    fun verify(item: SaveSnapshot): Manifest {
        check(read(item.path) == item) { "备份信息已变化，请刷新后重试。" }
        val actual = checkNotNull(manifest(item.path))
        check(actual.hash == item.hash && actual.count == item.count && actual.bytes == item.bytes) {
            "备份内容已变化，已保留原文件。\n${item.path}"
        }
        return actual
    }

    private fun write(item: SaveSnapshot) {
        val json = JsonObject().apply {
            addProperty("name", saveName(item.name))
            addProperty("type", item.kind.name)
            addProperty("createdAt", item.time)
            addProperty("origin", item.origin)
            addProperty("reason", item.reason)
            addProperty("count", item.count)
            addProperty("bytes", item.bytes)
            addProperty("hash", item.hash)
        }
        LocalFiles.save(item.path.resolve(META), json.toString())
    }

    fun rename(item: SaveSnapshot, name: String, keep: Boolean = false) {
        verify(item)
        write(item.copy(name = saveName(name), kind = if (keep) BackupKind.MANUAL else item.kind))
    }

    fun delete(item: SaveSnapshot) {
        verify(item)
        removePrivateTree(item.path)
    }

    fun create(source: Path, info: Manifest, kind: BackupKind, reason: String,
               origin: String = "", name: String = "", warn: (String) -> Unit = {}): Path {
        require(!info.incomplete)
        val stage = Files.createTempDirectory(LocalFiles.directories(root), ".backup-")
        val folder = stage.resolve("snapshot")
        val key = uniqueName() + "-v3"
        try {
            copyPair(source, folder, info)
            LocalFiles.save(folder.resolve("sha256"), info.hash)
            write(SaveSnapshot(folder, kind, name, LocalDateTime.parse(key.take(19), stamp).format(display),
                origin, reason, info.bytes, info.count, info.hash))
            Files.move(folder, root.resolve(key))
        } finally {
            removePrivateTree(stage)
        }
        val saved = read(root.resolve(key))
        verify(saved)
        if (kind != BackupKind.MANUAL) {
            // Keep the just-published snapshot even after a system clock adjustment.
            var remaining = SAVE_LIMIT - 1
            for (old in list(warn)) {
                if (old.kind != kind || old.path == saved.path) continue
                try {
                    if (remaining > 0) {
                        verify(old)
                        remaining--
                    } else delete(old)
                } catch (e: Exception) {
                    warn("未清理备份 ${old.path}。 ${e.message.orEmpty()}")
                }
            }
        }
        return saved.path
    }
}
