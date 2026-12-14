// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.FileTime
import java.util.concurrent.CancellationException

internal data class CacheProgress(val title: String, val phase: String, val done: Long = 0, val total: Long = 0)

/** One independent copy, made before the first launch. Never change a source file or link versions. */
internal class CacheInheritance(
    private val target: LocalEngine,
    private val id: String,
    private val progress: (CacheProgress) -> Unit,
    private val skip: () -> Boolean,
    private val log: (String) -> Unit,
    private val freeSpace: (Path) -> Long = { Files.getFileStore(it).usableSpace }
) {
    private val parts = listOf("shaders", "pipelines")
    // Only the two cache trees are walked. A nested "data" folder can be part of a blob store.
    private val excluded = setOf(GAME, "saves", "storage", "backups", "logs")
    private val transient = setOf("tmp", "part", "lock")
    private val stage = target.folder.resolve(".victory-cache-$id")
    private val owner = "user:VictoryCacheCopy"
    private data class Entry(val relative: Path, val size: Long, val modified: FileTime)
    private data class Source(val engine: LocalEngine, val version: LauncherVersion)

    init { require(id.matches(Regex("[0-9a-f]{64}"))) }

    private fun active() {
        if (skip()) throw CancellationException("已取消复制。")
    }

    // Only a private directory carrying this installation's marker is eligible for cleanup.
    fun cleanInterrupted() {
        if (Files.notExists(stage, NOFOLLOW_LINKS)) return
        LocalFiles.directories(stage, false)
        val marker = Files.getAttribute(stage, owner, NOFOLLOW_LINKS) as ByteArray
        require(marker.contentEquals(id.toByteArray())) { "暂存目录归属不明，已保留。" }
        removePrivateTree(stage)
    }

    fun copyFrom(installs: () -> List<LocalEngine>, registered: (LocalEngine) -> Boolean): LauncherVersion? {
        if (!emptyTarget()) return null
        active()
        progress(CacheProgress(target.build.title, "正在查找可继承的低版本缓存"))
        val peers = installs().filter { it.build == target.build && !it.changed && it.folder != target.folder }
        if (peers.isEmpty()) return null
        active()
        val version = target.cacheVersion() ?: return null
        val sources = peers.mapNotNull { engine ->
            active()
            try {
                if (!registered(engine)) return@mapNotNull null
                engine.cacheVersion()?.takeIf { it < version }?.let { Source(engine, it) }
            } catch (e: Exception) {
                log("跳过无法确认的缓存 ${engine.label} · ${e.message}")
                null
            }
        }.sortedWith(compareByDescending<Source> { it.version }.thenBy { it.engine.folder })
        for ((engine, previous) in sources) {
            active()
            val title = "${target.build.title}  v$previous → v$version"
            progress(CacheProgress(title, "正在统计缓存大小"))
            val files = try {
                entries(engine.cache)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("跳过无法读取的缓存 ${engine.label} · ${e.message}")
                continue
            }
            if (files.isEmpty()) continue
            val total = files.fold(0L) { size, file -> Math.addExact(size, file.size) }
            if (freeSpace(target.cache) < total) {
                log("磁盘空间不足，跳过缓存继承。需要 ${formatBytes(total)}。")
                return null
            }
            active()
            Files.createDirectory(stage)
            try {
                Files.setAttribute(stage, owner, id.toByteArray(), NOFOLLOW_LINKS)
                copyFiles(engine.cache, files, total, title)
                active()
                require(registered(engine) && registered(target) && emptyTarget()) { "缓存目录已变化。" }
                active()
                publish()
                log("已继承缓存 · $title · ${formatBytes(total)}")
                return previous
            } finally {
                runCatching { cleanInterrupted() }.onFailure { log("暂存目录保留至下次启动 · ${it.message}") }
            }
        }
        return null
    }

    private fun emptyTarget(): Boolean {
        LocalFiles.directories(target.cache, false)
        return Files.newDirectoryStream(target.cache).use { !it.iterator().hasNext() }
    }

    private fun entries(root: Path): List<Entry> {
        val result = mutableListOf<Entry>()
        fun visit(dir: Path) {
            active()
            Files.newDirectoryStream(dir).use { children ->
                for (file in children) {
                    active()
                    val attrs = LocalFiles.attrs(file) // refuse junctions, including nested ones
                    val name = file.fileName.toString().lowercase()
                    if (name in excluded) continue
                    if (attrs.isDirectory) visit(file)
                    else if (attrs.isRegularFile && attrs.size() > 0 && name.substringAfterLast('.', "") !in transient) {
                        result.add(Entry(root.relativize(file), attrs.size(), attrs.lastModifiedTime()))
                    }
                }
            }
        }
        for (name in parts) {
            val dir = root.resolve(name)
            if (!Files.notExists(dir, NOFOLLOW_LINKS)) visit(LocalFiles.directories(dir, false))
        }
        return result
    }

    private fun copyFiles(root: Path, files: List<Entry>, total: Long, title: String) {
        val buffer = ByteArray(256 * 1024)
        var lastUpdate = 0L
        var done = 0L
        var parent: Path? = null
        for (file in files) {
            active()
            val source = root.resolve(file.relative)
            val output = stage.resolve(file.relative)
            if (output.parent != parent) {
                LocalFiles.directories(source.parent, false)
                parent = LocalFiles.directories(output.parent)
            }
            val phase = if (file.relative.startsWith("shaders")) "正在复制着色器缓存" else "正在复制管线缓存"
            var count = 0L
            Files.newInputStream(source, NOFOLLOW_LINKS).use { input ->
                Files.newOutputStream(output, CREATE_NEW, NOFOLLOW_LINKS).use { out ->
                    while (true) {
                        active()
                        val n = input.read(buffer)
                        if (n < 0) break
                        count += n
                        check(count <= file.size) { "源文件大小已变化。" }
                        out.write(buffer, 0, n)
                        done += n
                        val now = System.nanoTime()
                        if (lastUpdate == 0L || now - lastUpdate >= 150_000_000L || done == total) {
                            progress(CacheProgress(title, phase, done, total))
                            lastUpdate = now
                        }
                    }
                }
            }
            check(count == file.size && LocalFiles.attrs(source).lastModifiedTime() == file.modified) { "源文件已变化。" }
            Files.setLastModifiedTime(output, file.modified)
        }
    }

    // Keep the registered root and its NTFS identity intact. Publish only complete directories.
    private fun publish() {
        val moved = mutableListOf<Path>()
        try {
            for (name in parts) {
                val part = stage.resolve(name)
                if (Files.exists(part, NOFOLLOW_LINKS)) {
                    LocalFiles.directories(part, false)
                    moved.add(Files.move(part, target.cache.resolve(name)))
                }
            }
        } catch (e: Exception) {
            for (path in moved.asReversed()) {
                try { Files.move(path, stage.resolve(path.fileName)) }
                catch (failure: Exception) { e.addSuppressed(failure) }
            }
            throw e
        }
    }
}
