// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes

/** Shared file operations for local Windows volumes. Never follow a junction. */
internal object LocalFiles {
    fun attrs(p: Path): BasicFileAttributes {
        val a = Files.readAttributes(p, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        val flags = Files.getAttribute(p, "dos:attributes", NOFOLLOW_LINKS) as Int
        require(flags and 0x400 == 0 && !a.isSymbolicLink && !a.isOther) { "Reparse/special path refused: $p" }
        return a
    }

    fun file(p: Path): Path {
        directories(p.parent, false)
        require(attrs(p).isRegularFile) { "Not a regular file: $p" }
        return p
    }

    /** Walk from the volume root; a lexical startsWith() alone misses parent junctions. */
    fun directories(input: Path, create: Boolean = true): Path {
        val p = input.toAbsolutePath().normalize()
        var here = requireNotNull(p.root)
        require(!here.toString().startsWith("\\\\")) { "Use a local installation drive" }
        require(attrs(here).isDirectory) { "Invalid installation volume" }
        for (part in p) {
            here = here.resolve(part)
            if (create && Files.notExists(here, NOFOLLOW_LINKS)) {
                try { Files.createDirectory(here) } catch (_: FileAlreadyExistsException) { /* check below */ }
            }
            require(attrs(here).isDirectory) { "Not a normal directory: $here" }
        }
        return p
    }

    /** Only for launcher metadata in its dedicated, locked state directory. */
    fun save(p: Path, content: String) {
        directories(p.parent)
        if (Files.exists(p, NOFOLLOW_LINKS)) file(p)
        val temp = Files.createTempFile(p.parent, "control-", ".tmp")
        try {
            Files.writeString(temp, content, UTF_8, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, NOFOLLOW_LINKS)
            Files.move(temp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally { Files.deleteIfExists(temp) }
    }

    fun read(p: Path, max: Long = 16384): String {
        require(Files.size(file(p)) <= max) { "Oversized installer metadata: $p" }
        val bytes = Files.newInputStream(p, NOFOLLOW_LINKS).use { it.readNBytes(Math.toIntExact(max + 1)) }
        require(bytes.size <= max) { "Oversized installer metadata: $p" }
        return String(bytes, UTF_8)
    }
}

// Audit the entire tree before any deletion. Never traverse even a Windows junction.
internal fun inventoryTree(root: Path): List<Path> {
    LocalFiles.directories(root, false)
    val paths = mutableListOf<Path>()
    fun visit(dir: Path) {
        paths.add(dir)
        Files.newDirectoryStream(dir).use { children ->
            for (child in children) {
                val attrs = LocalFiles.attrs(child)
                if (attrs.isDirectory) visit(child) else {
                    require(attrs.isRegularFile)
                    paths.add(child)
                }
            }
        }
    }
    visit(root)
    return paths
}

internal fun removePrivateTree(root: Path) {
    for (p in inventoryTree(root).asReversed()) {
        LocalFiles.attrs(p)
        Files.delete(p)
    }
}
