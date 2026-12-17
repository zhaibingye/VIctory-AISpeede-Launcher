// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal val saveParts = listOf("saves", "storage")

// Re-importing a renamed program must not offer to import its junctions as local data.
internal fun hasIndependentProgress(folder: Path) = saveParts.all { name ->
    runCatching { LocalFiles.directories(folder.resolve(name), false) }.isSuccess
}

private fun isLink(path: Path) = !Files.notExists(path, NOFOLLOW_LINKS) &&
    (Files.getAttribute(path, "dos:attributes", NOFOLLOW_LINKS) as Int) and 0x400 != 0

private fun junctionCommand(script: String, paths: Map<String, Path>): String {
    val ps = Path.of(System.getenv("SystemRoot"), "System32/WindowsPowerShell/v1.0/powershell.exe")
    val command = ProcessBuilder(ps.toString(), "-NoProfile", "-NonInteractive", "-Command",
        "\$ErrorActionPreference='Stop'; [Console]::OutputEncoding = [Text.UTF8Encoding]::new(\$false); $script")
    paths.forEach { (key, path) -> command.environment()[key] = path.toString() }
    val process = command.redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    check(process.waitFor() == 0) { "无法处理存档联接，请检查目录权限和 NTFS 支持。\n$output" }
    return output
}

internal fun createJunction(link: Path, target: Path) {
    require(Files.notExists(link, NOFOLLOW_LINKS))
    LocalFiles.directories(link.parent, false)
    LocalFiles.directories(target, false)
    junctionCommand("New-Item -ItemType Junction -Path \$env:LINK_DEST -Target \$env:LINK_SOURCE | Out-Null",
        mapOf("LINK_DEST" to link, "LINK_SOURCE" to target))
    check(isLink(link) && Files.isSameFile(link, target)) { "无法建立存档目录联接：$link" }
}

// Read the direct targets together. A reparse bit or equality after following a chain
// cannot tell an owned junction from a symlink or an alias through another directory.
private fun linkedProfile(folder: Path, names: List<String>, library: Path): Path? {
    if (names.isEmpty()) return null
    val inputs = names.associate { "LINK_$it" to folder.resolve(it) }
    val script = inputs.keys.joinToString("; ") { key ->
        "\$item = Get-Item -Force -LiteralPath \$env:$key; " +
            "if (\$item.LinkType -eq 'Junction') { \$item.Target } else { '-' }"
    }
    val targets = junctionCommand(script, inputs).trimEnd('\r', '\n').lines()
    require(targets.size == names.size) { "无法识别存档联接，已保留原目录。\n$folder" }
    val profiles = names.zip(targets).map { (name, text) ->
        val link = folder.resolve(name)
        val target = pathFrom(text)
        require(target != null && target.isAbsolute && target == target.normalize() &&
            target.parent?.parent == library && target.fileName == Path.of(name)) {
            "存档联接未指向本机存档库中的对应目录，已保留原联接。请核对目标后再试。\n$link\n$text"
        }
        val profile = target.parent
        TorrentFiles.relative(profile.fileName.toString())
        require(!profile.fileName.toString().startsWith('.') && Files.isSameFile(link, LocalFiles.directories(target, false))) {
            "存档联接目标异常，已保留原联接。\n$link"
        }
        profile
    }
    require(profiles.distinct().size == 1) { "saves 和 storage 指向不同档案，已保留两份进度。\n$folder" }
    return profiles.first()
}

/** Actual disk state, independent of the optional per-path binding record. */
internal class SaveLinks(private val folder: Path, private val current: Path) {
    private val present = saveParts.filterNot { Files.notExists(folder.resolve(it), NOFOLLOW_LINKS) }
    private val links = present.filter { isLink(folder.resolve(it)) }
    val local = present - links
    val bound = linkedProfile(folder, links, current.parent)
    private val changes = if (bound == current) saveParts - links else saveParts
    val intact get() = changes.isEmpty()

    fun install(junction: (Path, Path) -> Unit, commit: (previous: Path) -> Unit) {
        val stage = Files.createTempDirectory(folder, ".binding-")
        val previous = Files.createDirectory(stage.resolve("previous"))
        val moved = mutableListOf<String>()
        val installed = mutableListOf<String>()
        try {
            for (name in changes) junction(stage.resolve(name), current.resolve(name))
            for (name in changes) {
                val link = folder.resolve(name)
                if (name in present) {
                    Files.move(link, previous.resolve(name))
                    moved.add(name)
                    if (name in links) check(isLink(previous.resolve(name)) &&
                        Files.isSameFile(previous.resolve(name), checkNotNull(bound).resolve(name)))
                }
                Files.move(stage.resolve(name), link)
                installed.add(name)
            }
            for (name in saveParts) {
                val link = folder.resolve(name)
                check(isLink(link) && Files.isSameFile(link, current.resolve(name))) { "存档联接核对失败：$link" }
            }
            commit(previous)
        } catch (failure: Exception) {
            try {
                for (name in installed.asReversed()) Files.move(folder.resolve(name), stage.resolve(name))
                for (name in moved.asReversed()) Files.move(previous.resolve(name), folder.resolve(name))
                // Never recursively clean a failed rollback, even if the path looks familiar.
                for (name in changes) {
                    val pending = stage.resolve(name)
                    if (isLink(pending) && Files.isSameFile(pending, current.resolve(name))) Files.delete(pending)
                }
                Files.delete(previous)
                Files.delete(stage)
            } catch (rollback: Exception) {
                failure.addSuppressed(rollback)
                throw IllegalStateException("存档修复中断，原目录或临时文件需要核对。请保留以下位置。\n$folder\n$stage", failure)
            }
            throw failure
        }
        for (name in moved) {
            val old = previous.resolve(name)
            if (name in links) Files.delete(old) else removePrivateTree(old)
        }
        Files.delete(previous)
        Files.delete(stage)
    }
}
