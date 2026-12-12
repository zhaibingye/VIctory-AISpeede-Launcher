// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal fun engineDirectory(root: Path, tag: String): Path {
    val slug = tag.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64)
    return root.resolve("version-$slug-${releaseHash(tag.toByteArray()).take(16)}")
}

internal data class LocalEngine(val exe: Path, val label: String, val folder: Path) {
    fun matches(tag: String) = label.equals(tag, ignoreCase = true) ||
        folder.parent?.let { folder == engineDirectory(it, tag) } == true
}

/** Inspect names only. Never execute a discovered binary, follow junctions, or walk a game/BT tree. */
internal fun localEngines(roots: List<Path>, selected: Path?): List<LocalEngine> {
    val found = linkedMapOf<Path, LocalEngine>()
    val packaged = Regex("version-(.+)-[0-9a-f]{16}")
    val portable = Regex("""Victory-AISpeed-XSS-beta[.](\d+[.]\d+[.]\d+)-windows-x64""", RegexOption.IGNORE_CASE)
    fun remember(exe: Path, folder: Path) {
        val name = folder.fileName?.toString() ?: folder.toString()
        val label = packaged.matchEntire(name)?.groupValues?.get(1)
            ?: portable.matchEntire(name)?.let { "v${it.groupValues[1]}-beta" } ?: name
        found.putIfAbsent(exe, LocalEngine(exe, label, folder))
    }
    for (root in roots.distinct().sortedByDescending { it.nameCount }) {
        var budget = 4096
        fun visit(dir: Path, folder: Path?, depth: Int) {
            try {
                if (!TorrentFiles.attrs(dir).isDirectory) return
                val exe = dir.resolve(ENGINE)
                if (Files.isRegularFile(exe, NOFOLLOW_LINKS) && TorrentFiles.attrs(exe).isRegularFile) {
                    remember(exe, folder ?: dir)
                    if (folder != null) return
                }
                if (depth == 0) return
                Files.newDirectoryStream(dir).use { children ->
                    for (child in children) {
                        if (--budget < 0) break
                        val name = child.fileName.toString()
                        if (name.startsWith('.') || name.equals(SeedInstall.NAME, true) ||
                            name.lowercase() in setOf("runtime", "tools", "third-party-notices")) continue
                        if (Files.isDirectory(child, NOFOLLOW_LINKS)) {
                            val managed = packaged.matches(name) || portable.matches(name)
                            if (dir.parent != null || managed) visit(child, if (managed) child else folder ?: child, depth - 1)
                        }
                    }
                }
            } catch (_: java.io.IOException) { /* inaccessible version */ }
              catch (_: IllegalArgumentException) { /* reparse point */ }
        }
        visit(root, null, 4)
    }
    if (executable(selected, ENGINE)) remember(checkNotNull(selected), selected.parent)
    return found.values.sortedByDescending { it.label.replace(Regex("[0-9]+")) { n -> n.value.padStart(10, '0') } }
}
