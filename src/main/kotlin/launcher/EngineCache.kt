// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal data class CacheInfo(val engine: LocalEngine, val path: Path, val bytes: Long, val stamp: String?,
                             val inheritedFrom: String? = null) {
    val size get() = formatBytes(bytes)
}

internal class EngineCache(private val data: Path, private val root: Path) {
    private fun record(path: Path) = data.resolve("Caches").resolve(releaseHash(TorrentFiles.key(path).toByteArray()))
    private fun origin(path: Path) = record(path).let { it.resolveSibling("${it.fileName}.origin") }
    private fun empty(path: Path) = Files.newDirectoryStream(path).use { !it.iterator().hasNext() }
    private fun program(engine: LocalEngine) = "${engine.exe}\n${fileDigest(engine.exe)}"
    private fun identity(path: Path, engine: LocalEngine): String {
        LocalFiles.directories(path, false)
        val token = Files.getAttribute(path, "user:VictoryCache", NOFOLLOW_LINKS) as ByteArray
        return "${releaseHash(token)}\n${program(engine)}"
    }

    // The existing registration survives a clear. A registered cache is never populated again,
    // including registrations from releases that predate inheritance.
    fun register(plan: RuntimePlan): Boolean {
        val path = plan.cache
        require(path == plan.engine.cache)
        val file = record(path)
        LocalFiles.directories(path, false)
        val first = Files.notExists(file, NOFOLLOW_LINKS)
        if (!first) {
            val existing = LocalFiles.read(file)
            if (runCatching { identity(path, plan.engine) }.getOrNull() == existing) return false
            // Manually deleting the whole cache also removes its NTFS marker. Re-register
            // only an empty replacement for the same program, without seeding it again.
            check(empty(path) && existing.substringAfter('\n') == program(plan.engine)) {
                "程序或缓存目录已变更，请重新导入该版本。"
            }
        }
        require(empty(path)) { "已有缓存来源不明，请先手动移出 $path。" }
        Files.setAttribute(path, "user:VictoryCache", java.util.UUID.randomUUID().toString().toByteArray(), NOFOLLOW_LINKS)
        LocalFiles.save(file, identity(path, plan.engine))
        return first
    }

    private fun registered(engine: LocalEngine): String {
        require(engine.managedBy(root) && !engine.changed)
        val stamp = identity(engine.cache, engine)
        require(LocalFiles.read(record(engine.cache)) == stamp) { "无法确认缓存归属：${engine.cache}" }
        return stamp
    }

    // Caller holds GameLock, after the old game and any previous launcher have exited.
    fun prepare(plan: RuntimePlan, progress: (CacheProgress) -> Unit = {}, skip: () -> Boolean = { false },
                log: (String) -> Unit = {}) {
        val target = plan.engine
        require(target.managedBy(root) && !target.changed && plan.cache == target.cache)
        LocalFiles.directories(plan.cache, false)
        if (Files.notExists(record(plan.cache), NOFOLLOW_LINKS) && !empty(plan.cache)) {
            log("保留已有的未登记缓存，不自动继承或清理。")
            return
        }
        val first = register(plan)
        try {
            val id = LocalFiles.read(record(plan.cache)).substringBefore('\n')
            val job = CacheInheritance(target, id, progress, skip, log)
            if (!first) {
                job.cleanInterrupted()
                return
            }
            val source = job.copyFrom({ localEngines(target.build.adapter, root) }) { candidate ->
                if (!Files.isRegularFile(record(candidate.cache), NOFOLLOW_LINKS)) false
                else {
                    registered(candidate)
                    true
                }
            } ?: return
            runCatching { LocalFiles.save(origin(plan.cache), "$id\n$source") }
                .onFailure { log("已继承缓存，未能记录来源。${it.message}") }
        } catch (e: Exception) {
            log("已跳过缓存继承，继续启动。${e.message.orEmpty()}")
        }
    }

    fun inspect(engine: LocalEngine): CacheInfo {
        require(engine.managedBy(root) && !engine.changed)
        val path = engine.cache
        if (Files.notExists(path, NOFOLLOW_LINKS)) return CacheInfo(engine, path, 0, null)
        val stamp = registered(engine)
        val source = runCatching {
            if (Files.notExists(origin(path), NOFOLLOW_LINKS)) return@runCatching null
            val lines = LocalFiles.read(origin(path)).lines()
            if (lines.size == 2 && lines[0] == stamp.substringBefore('\n'))
                LauncherVersion.parse(lines[1])?.let { "v$it" } else null
        }.getOrNull()
        val bytes = inventoryTree(path).sumOf { p -> LocalFiles.attrs(p).let { if (it.isRegularFile) it.size() else 0L } }
        return CacheInfo(engine, path, bytes, stamp, source)
    }

    fun clear(expected: CacheInfo, game: Path?) {
        if (expected.engine.build.adapter == VodkaAdapter) VodkaPackage.verify(expected.engine, root)
        val actual = inspect(expected.engine)
        require(expected == actual && actual.stamp != null && game?.startsWith(actual.path) != true) {
            "缓存已变化或与游戏目录重叠，请刷新。"
        }
        val paths = inventoryTree(actual.path)
        require(paths.none { it.fileName.toString().lowercase() in setOf(GAME, "saves", "storage", "backups") })
        for (p in paths.asReversed()) if (p != actual.path) {
            LocalFiles.attrs(p)
            Files.delete(p)
        }
        if (actual.inheritedFrom != null) Files.delete(LocalFiles.file(origin(actual.path)))
    }
}
