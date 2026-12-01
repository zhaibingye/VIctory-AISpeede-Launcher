package launcher

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

/** The installer only targets local Windows filesystems. Never follow a junction (not just symlinks). */
internal object TorrentFiles {
    private val device = Regex("(?i)(CON|PRN|AUX|NUL|CLOCK\\$|CONIN\\$|CONOUT\\$|(?:COM|LPT)[0-9¹²³])")
    private val alias = Regex("~[0-9]", RegexOption.IGNORE_CASE)

    fun relative(raw: String, workspaceKey: Boolean = false): Path {
        val parts = raw.replace('\\', '/').split('/')
        val maxDepth = if (workspaceKey) 258 else 128 // a ZIP overlay may be below a game subdirectory
        val maxLength = if (workspaceKey) 16448 else 8192
        require(parts.size in 1..maxDepth && raw.length <= maxLength) { "Invalid payload path length" }
        for (s in parts) {
            require(s.isNotEmpty() && s != "." && s != ".." && !s.endsWith('.') && !s.endsWith(' ') &&
                s.length <= 255 && s.none { it.code < 32 || it in "<>:\"|?*" } &&
                !device.matches(s.substringBefore('.').trimEnd(' ')) && !alias.containsMatchIn(s)) {
                "Unsafe Windows payload path: $raw"
            }
        }
        return Path.of(parts.first(), *parts.drop(1).toTypedArray())
    }

    fun key(p: Path): String = p.toString().replace('\\', '/').lowercase(Locale.ROOT)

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

internal data class TorrentEntry(val rel: Path, val size: Long)

internal fun checkedCopy(input: java.io.InputStream, target: Path, size: Long, active: () -> Unit,
                         progress: (Long) -> Unit = {}, opened: () -> Unit = {}) {
    val buffer = ByteArray(256 * 1024)
    var count = 0L
    Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { out ->
        opened()
        while (true) {
            active()
            val n = input.read(buffer)
            if (n < 0) break
            count = Math.addExact(count, n.toLong())
            if (count > size) throw IOException("Entry exceeds its declared size: $target")
            out.write(buffer, 0, n)
            progress(count)
        }
    }
    if (count != size) throw IOException("Truncated entry: $target")
}
