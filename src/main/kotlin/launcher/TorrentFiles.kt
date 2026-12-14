package launcher

import java.io.IOException
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale

/** BT payload names and workspace keys have different depth limits. */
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
