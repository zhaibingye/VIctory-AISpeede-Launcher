// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal data class CacheInfo(val engine: LocalEngine, val path: Path, val bytes: Long, val stamp: String?) {
    val size get() = if (bytes < 1024) "$bytes B" else "%.2f MiB".format(bytes / 1048576.0)
}

internal class EngineCache(private val data: Path, private val root: Path) {
    private fun record(path: Path) = data.resolve("Caches").resolve(releaseHash(TorrentFiles.key(path).toByteArray()))
    private fun identity(path: Path, engine: LocalEngine): String {
        TorrentFiles.directories(path, false)
        val token = Files.getAttribute(path, "user:VictoryCache", NOFOLLOW_LINKS) as ByteArray
        return "${releaseHash(token)}\n${engine.exe}\n${fileDigest(engine.exe)}"
    }

    fun register(plan: RuntimePlan) {
        val path = plan.cache
        require(path == plan.engine.cache(data))
        val file = record(path)
        if (Files.notExists(file, NOFOLLOW_LINKS)) {
            require(Files.newDirectoryStream(path).use { !it.iterator().hasNext() }) {
                "已有缓存来源不明，请先手动移出 $path。"
            }
            Files.setAttribute(path, "user:VictoryCache", java.util.UUID.randomUUID().toString().toByteArray(), NOFOLLOW_LINKS)
            TorrentFiles.save(file, identity(path, plan.engine))
        } else check(TorrentFiles.read(file) == identity(path, plan.engine)) { "程序或缓存目录已变更，请重新导入该版本。" }
    }

    fun inspect(engine: LocalEngine): CacheInfo {
        require(engine.build.adapter == DarnerAdapter || engine.managedBy(root))
        val path = engine.cache(data)
        if (Files.notExists(path, NOFOLLOW_LINKS)) return CacheInfo(engine, path, 0, null)
        val stamp = identity(path, engine)
        require(TorrentFiles.read(record(path)) == stamp) { "无法确认缓存归属：$path" }
        val bytes = inventoryTree(path).sumOf { p -> TorrentFiles.attrs(p).let { if (it.isRegularFile) it.size() else 0L } }
        return CacheInfo(engine, path, bytes, stamp)
    }

    fun clear(expected: CacheInfo, game: Path?) {
        val actual = inspect(expected.engine)
        require(expected == actual && actual.stamp != null && game?.startsWith(actual.path) != true) {
            "缓存已变化或与游戏目录重叠，请刷新。"
        }
        val paths = inventoryTree(actual.path)
        require(paths.none { it.fileName.toString().lowercase() in setOf(GAME, "saves", "storage", "backups") })
        for (p in paths.asReversed()) if (p != actual.path) {
            TorrentFiles.attrs(p)
            Files.delete(p)
        }
    }
}
