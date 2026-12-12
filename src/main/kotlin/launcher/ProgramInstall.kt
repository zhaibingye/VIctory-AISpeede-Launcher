// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal fun checkProgramDirectory(dir: Path) {
    require(dir.isAbsolute && dir.normalize() == dir && dir.parent != null &&
        !installDir.startsWith(dir) && !dir.startsWith(stateDir) &&
        listOf("tools", "app", "runtime").none { dir.startsWith(installDir.resolve(it)) } &&
        dir.none { it.toString().startsWith(".victory-", true) }) {
        "请选择独立的游戏程序目录，不能使用磁盘根、启动器或下载暂存目录。"
    }
    TorrentFiles.directories(dir, false)
}

/** A manually selected game is not an owned install. Copy only verified ZIP entries, never the
 * receipt or a hard link into a resumable workspace. Do not overwrite unrelated local files. */
internal fun publishProgram(o: TorrentOwnership, dir: Path, exe: Path, control: TransferControl, log: (String) -> Unit): Path {
    checkProgramDirectory(dir)
    require(exe == Path.of(GAME))
    val files = Files.walk(o.image).use { paths ->
        paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && it != o.image.resolve(TorrentPayload.RECEIPT) }
            .map { o.image.relativize(it) }.toList()
    }.sortedBy { it == exe } // the launcher must never see the entry point before its companions
    require(exe in files)
    for (rel in files) {
        control.checkpoint()
        val target = dir.resolve(rel)
        o.fingerprint(o.image.resolve(rel))
        TorrentFiles.directories(target.parent)
        if (!Files.notExists(target, NOFOLLOW_LINKS)) {
            TorrentFiles.file(target)
            require(rel == exe || Files.mismatch(o.image.resolve(rel), target) == -1L) {
                "程序包与现有文件冲突，未覆盖：$target"
            }
        }
    }
    control.beginCommit()
    for (rel in files) {
        val source = o.image.resolve(rel)
        val target = dir.resolve(rel)
        o.fingerprint(source)
        TorrentFiles.directories(target.parent, false)
        if (!Files.notExists(target, NOFOLLOW_LINKS)) {
            if (Files.mismatch(source, TorrentFiles.file(target)) == -1L) continue
            require(rel == exe) { "文件已更改，未覆盖：$target" }
        }
        val tmp = Files.createTempFile(target.parent, ".program-", ".tmp")
        try {
            Files.copy(source, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            if (rel == exe && Files.exists(target, NOFOLLOW_LINKS)) {
                val backup = target.resolveSibling("$GAME.${o.id}.bak")
                Files.move(TorrentFiles.file(target), backup)
                try { Files.move(tmp, target) }
                catch (e: Exception) {
                    try { Files.move(backup, target) } catch (restore: Exception) { e.addSuppressed(restore) }
                    throw e
                }
                log("原游戏入口已备份：$backup")
            } else Files.move(tmp, target)
        } finally { Files.deleteIfExists(tmp) }
    }
    try { o.remove { it.startsWith(o.image) } }
    catch (e: Exception) { log("程序已安装，暂存清理未完成：${e.message}") }
    return dir.resolve(exe)
}
