// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.sun.nio.file.ExtendedOpenOption
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.Properties
import java.util.UUID

internal fun releaseHash(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
internal fun releaseCheck(ok: Boolean, message: () -> String) { if (!ok) throw IOException(message()) }
private val windows = FileSystems.getDefault().separator == "\\"
internal enum class ReleaseWorkspaceKind(val prefix: String, val ownerStream: String) {
    ENGINE(".victory-engine-", "VIctoryReleaseOwner1"), // compatible with existing translator transfer records
    // JDK 17 appends the stream name after the Windows long-path prefix decision.
    // Keep it short for the deeper notice paths in the portable launcher bundle.
    LAUNCHER(".victory-update-", "VRO1")
}

/** NOFOLLOW alone does not reject every Windows reparse tag (e.g. mount points). */
internal fun releaseAttrs(path: Path): BasicFileAttributes {
    val a = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    val reparse = windows && (Files.getAttribute(path, "dos:attributes", NOFOLLOW_LINKS) as Int and 0x400 != 0)
    releaseCheck(!reparse && !a.isOther && !a.isSymbolicLink) { "Reparse/special path refused: $path" }
    return a
}

internal fun releaseDirs(path: Path, create: Boolean = false) {
    var here = requireNotNull(path.root)
    releaseCheck(!here.toString().startsWith("\\\\")) { "Use a local installation drive" }
    releaseCheck(releaseAttrs(here).isDirectory) { "Not a local directory: $here" }
    for (part in path) {
        here = here.resolve(part)
        if (create && Files.notExists(here, NOFOLLOW_LINKS)) {
            try { Files.createDirectory(here) } catch (_: FileAlreadyExistsException) { /* validate below */ }
        }
        releaseCheck(releaseAttrs(here).isDirectory) { "Not a directory: $here" }
    }
}

/** On the supported Windows runtime pin the physical file against replacement/mutation while using it. */
internal fun releaseChannel(path: Path, write: Boolean, create: Boolean = false): FileChannel {
    val options = mutableSetOf<OpenOption>(READ, NOFOLLOW_LINKS)
    if (write) options += WRITE
    if (create) options += CREATE_NEW
    if (windows) { options += ExtendedOpenOption.NOSHARE_DELETE; options += ExtendedOpenOption.NOSHARE_WRITE }
    return FileChannel.open(path, options)
}

/** Durable index in per-user launcher state, never in the user-chosen installation directory.
 * The permanent, empty per-key lock inode must not be unlinked on unlock (split-lock race).
 * A new handler explicitly claims a generation. A stale paused handler cannot purge that claim. */
internal class ReleaseIndex(private val home: Path, private val root: Path, release: Release,
                            private val kind: ReleaseWorkspaceKind) {
    companion object {
        /** Covers "cancel and keep" and restarts with no live DownloadCenter row. Never infer
         * ownership from a directory prefix. Match the current root and version before purging. */
        fun clearLauncherProgress(home: Path, root: Path) {
            if (Files.notExists(home, NOFOLLOW_LINKS)) return
            releaseDirs(home)
            for (record in Files.newDirectoryStream(home, "*.properties").use { it.toList() }) {
                val attrs = releaseAttrs(record)
                if (!attrs.isRegularFile || attrs.size() > 32768) continue
                val state = Properties().apply { Files.newInputStream(record, READ, NOFOLLOW_LINKS).use { load(it) } }
                val version = state.getProperty("launcher.version")?.let(LauncherVersion::parse) ?: continue
                val index = ReleaseIndex(home, root, LauncherUpdates.Candidate(version).release, ReleaseWorkspaceKind.LAUNCHER)
                if (record != index.record) continue
                index.locked {
                    index.claim = state.getProperty("claim") ?: throw IOException("缺少更新任务标识。")
                    index.purge()
                }
            }
        }
    }

    private val pathKey = if (windows) root.toString().lowercase(Locale.ROOT) else root.toString()
    private val key = releaseHash("$pathKey\u0000${release.tag}\u0000${release.name}".toByteArray(UTF_8))
    private val record = home.resolve("$key.properties")
    private var claim: String? = null

    fun <T> locked(body: () -> T): T {
        releaseDirs(home, create = true)
        val lock = home.resolve("$key.lock")
        if (Files.exists(lock, NOFOLLOW_LINKS)) releaseCheck(releaseAttrs(lock).isRegularFile) { "Invalid transfer lock" }
        val options = mutableSetOf<OpenOption>(CREATE, WRITE, NOFOLLOW_LINKS)
        if (windows) options += ExtendedOpenOption.NOSHARE_DELETE
        FileChannel.open(lock, options).use { channel ->
            val lease = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            if (lease == null) throw IOException("Another launcher is already using this release transfer")
            lease.use { return body() }
        }
    }

    private fun load(): Properties? {
        if (Files.notExists(record, NOFOLLOW_LINKS)) return null
        val attrs = releaseAttrs(record)
        releaseCheck(attrs.isRegularFile && attrs.size() <= 32768) { "Invalid release transfer record" }
        return Properties().apply { Files.newInputStream(record, READ, NOFOLLOW_LINKS).use { load(it) } }
    }

    fun save(p: Properties) {
        val tmp = Files.createTempFile(home, "$key-", ".tmp")
        try {
            Files.newOutputStream(tmp, WRITE, NOFOLLOW_LINKS).use { p.store(it, "VIctory release transfer v1") }
            Files.move(tmp, record, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
    }

    private fun workspace(p: Properties): ReleaseWorkspace {
        val token = p.getProperty("owner") ?: throw IOException("Missing workspace identity")
        releaseCheck(runCatching { UUID.fromString(token).toString() }.getOrNull() == token) { "Invalid workspace identity" }
        val secret = p.getProperty("secret") ?: throw IOException("Missing transfer ownership record")
        return ReleaseWorkspace(root.resolve(kind.prefix + token), secret, p, kind.ownerStream)
    }

    fun acquire(): ReleaseWorkspace {
        val previous = load()
        if (claim != null) releaseCheck(previous?.getProperty("claim") == claim) { "This release task was reclaimed by another installer" }
        val retained = previous?.let(::workspace)?.takeUnless { Files.notExists(it.dir, NOFOLLOW_LINKS) }
        // A crash (or failed index unlink) after deleting the workspace leaves no files to resume.
        // Allocate a fresh generation; don't recreate the old path or adopt a replacement.
        val w = retained ?: createWorkspace()
        if (retained != null) w.check(w.dir, true)
        val next = UUID.randomUUID().toString()
        w.state.setProperty("claim", next)
        try { save(w.state) } catch (e: IOException) {
            if (retained == null) try { w.remove(w.dir) } catch (t: Exception) { e.addSuppressed(t) }
            throw e
        }
        claim = next
        return w
    }

    private fun createWorkspace(): ReleaseWorkspace {
        releaseCheck(Files.getFileStore(root).supportsFileAttributeView(UserDefinedFileAttributeView::class.java)) {
            "请选择支持持久文件标识的本地 NTFS 安装盘"
        }
        val p = Properties().apply {
            setProperty("owner", UUID.randomUUID().toString())
            setProperty("secret", UUID.randomUUID().toString())
        }
        return workspace(p).also { it.mkdir(it.dir) }
    }

    fun purge() {
        if (claim == null) return
        val p = load() ?: return
        releaseCheck(p.getProperty("claim") == claim) { "Release transfer belongs to a newer task; nothing removed" }
        val w = workspace(p)
        if (!Files.notExists(w.dir, NOFOLLOW_LINKS)) w.remove(w.dir)
        Files.delete(record); claim = null
    }
}

/** Private, random staging generation. NTFS file IDs are not exposed by JDK 17. Use an
 * NTFS user attribute bound to the secret generation, original relative path AND creation time.
 * Refuse filesystems without durable user attributes rather than trust a directory name. */
internal class ReleaseWorkspace(val dir: Path, private val token: String, val state: Properties, private val ownerStream: String) {
    private fun stamp(p: Path, a: BasicFileAttributes) = releaseHash(
        "$token\u0000${dir.relativize(p)}\u0000${a.creationTime()}\u0000${a.fileKey()}".toByteArray(UTF_8)).toByteArray(UTF_8)
    private fun attrsView(p: Path) = Files.getFileAttributeView(p, UserDefinedFileAttributeView::class.java, NOFOLLOW_LINKS)
        ?: throw IOException("This filesystem cannot safely identify resumable release files: $p")

    fun check(p: Path, directory: Boolean) {
        releaseCheck(p.startsWith(dir)) { "Path outside transfer" }
        releaseDirs(dir.parent)
        if (p != dir) {
            ownEntry(dir, true)
            var here = dir
            for (part in dir.relativize(p.parent)) {
                if (part.toString().isEmpty()) continue
                here = here.resolve(part); ownEntry(here, true)
            }
        }
        ownEntry(p, directory)
    }

    private fun ownEntry(p: Path, directory: Boolean) {
        val a = releaseAttrs(p)
        releaseCheck(if (directory) a.isDirectory else a.isRegularFile) { "Unexpected staging entry: $p" }
        val expected = stamp(p, a)
        val view = attrsView(p)
        val buf = ByteBuffer.allocate(expected.size)
        releaseCheck(view.size(ownerStream) == expected.size && view.read(ownerStream, buf) == expected.size &&
            buf.array().contentEquals(expected)) { "Transfer ownership changed: $p" }
    }

    private fun mark(p: Path) {
        val mark = stamp(p, releaseAttrs(p))
        releaseCheck(attrsView(p).write(ownerStream, ByteBuffer.wrap(mark)) == mark.size) { "Could not mark transfer entry: $p" }
    }

    fun mkdir(p: Path) {
        if (p == dir) releaseDirs(p.parent) else check(p.parent, true)
        Files.createDirectory(p); mark(p)
    }

    /** CREATE_NEW and write through the SAME file handle; never reopen a newly created output by name. */
    fun writer(p: Path, create: Boolean): FileChannel {
        check(p.parent, true)
        if (!create) check(p, false)
        val channel = releaseChannel(p, write = true, create = create)
        try {
            if (create) mark(p)
            check(p, false)
            return channel
        } catch (t: Throwable) { channel.close(); throw t }
    }

    /** Never recurse into unverified directories. Preflight EVERYTHING before the first deletion,
     * then act only on that positive list (children first), rechecking identities at use. */
    fun inventory(top: Path, checkpoint: () -> Unit = {}): List<Pair<Path, Boolean>> {
        val list = mutableListOf<Pair<Path, Boolean>>()
        fun visit(p: Path, depth: Int) {
            checkpoint()
            releaseCheck(depth <= 103 && list.size <= 250_000) { "Unexpected staging tree size" }
            val directory = releaseAttrs(p).isDirectory
            check(p, directory)
            list.add(p to directory)
            if (directory) Files.newDirectoryStream(p).use { entries -> entries.forEach { visit(it, depth + 1) } }
        }
        check(dir, true); visit(top, 0)
        return list
    }

    fun remove(top: Path, checkpoint: () -> Unit = {}) {
        for ((p, directory) in inventory(top, checkpoint).asReversed()) {
            checkpoint(); check(p, directory); Files.delete(p)
        }
    }
}
