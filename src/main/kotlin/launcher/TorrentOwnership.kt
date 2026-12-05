package launcher

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.util.UUID

internal class TorrentWritePending(val path: Path, cause: IOException) :
    IOException("暂存文件仍被占用，未确认写盘已结束：$path", cause)

/** Positive, per-destination ownership ledger. A filename that might be produced on the next run is NOT
 * deletion authority. Freeze actual, approved engine outputs at shutdown, then compare identities on purge.
 * The manifest is in launcher state, never inside either tree that it describes. All access is under install.lock. */
internal class TorrentOwnership private constructor(val record: Path, private val destination: Path, val id: String,
                                                    var ticket: String, private var compactJob: Boolean) {
    val job get() = torrentJobPath(record, id, compactJob)
    val work = destination.resolve(".victory-download-$id")
    val image = work.resolve("image")
    val scratch = work.resolve("entry")
    // Once publication is possible, originals can have hard links outside our trees. NEVER hand this
    // generation back to a download/repair session, even if somebody moves the published directory away.
    var sealed = false
    var prepared = false
    var partPlan: Map<SeedPart, TorrentIntent> = emptyMap()
    val seedMeta get() = job.resolve("game.torrent")
    val archiveMeta get() = job.resolve("archive.torrent")
    val seedManifest get() = job.resolve("seed.json")
    val seedClient get() = job.resolve("seed-client")
    private val owned = mutableMapOf<Path, String>()
    // A read-only receipt of published files, NOT deletion authority. Never walk or remove the install.
    private val published = JsonObject()
    private val writers = mutableMapOf<Path, Boolean>() // exact allowed native output -> isDirectory

    companion object {
        fun open(record: Path, dest: Path, ticket: String): TorrentOwnership {
            val json = if (Files.notExists(record, NOFOLLOW_LINKS)) null else
                JsonParser.parseString(TorrentFiles.read(record, 256L shl 20)).asJsonObject
            if (json == null) {
                val o = TorrentOwnership(record, dest, UUID.randomUUID().toString(), ticket, compactJob = true)
                check(Files.notExists(o.job, NOFOLLOW_LINKS) && Files.notExists(o.work, NOFOLLOW_LINKS)) { "Workspace collision" }
                return o
            }
            val version = json["version"].asInt
            require(json["destination"].asString == TorrentFiles.key(dest) && version in 1..2) { "Wrong torrent ownership record" }
            val id = UUID.fromString(json["id"].asString).toString()
            val assets = json.getAsJsonObject("assets")
            var compact = version == 2
            val short = torrentJobPath(record, id, true)
            if (!compact && Files.notExists(torrentJobPath(record, id, false), NOFOLLOW_LINKS) && !Files.notExists(short, NOFOLLOW_LINKS)) {
                // A crash between the same-volume rename and save must not hide the old ownership
                // stamps, or adopt an unrelated directory at the new path.
                val expected = requireNotNull(assets["job"]) { "Unknown compact qBittorrent workspace: $short" }
                require(TorrentFiles.attrs(short).let { it.isDirectory && torrentStamp(id, short, it) == expected.asString }) {
                    "Compact qBittorrent workspace identity changed: $short"
                }
                compact = true
            }
            val o = TorrentOwnership(record, dest, id, json["ticket"].asString, compact)
            o.sealed = json["sealed"]?.asBoolean ?: false
            o.prepared = json["prepared"]?.asBoolean ?: false
            json.getAsJsonObject("downloadParts")?.let { plan ->
                require(plan.size() == SeedPart.entries.size) { "Invalid paired task plan" }
                o.partPlan = SeedPart.entries.associateWith { TorrentIntent.valueOf(plan[it.name].asString) }
            }
            for ((key, stamp) in assets.entrySet()) {
                val rel = TorrentFiles.relative(key, workspaceKey = true)
                val root = when (rel.getName(0).toString()) { "work" -> o.work; "job" -> o.job; else -> error("Invalid asset root") }
                val path = if (rel.nameCount == 1) root else root.resolve(rel.subpath(1, rel.nameCount))
                require(o.owned.put(path, stamp.asString) == null) { "Duplicate torrent asset: $key" }
            }
            json.getAsJsonObject("published")?.entrySet()?.forEach { (k,v) -> o.published.add(k, v) }
            return o
        }
    }

    private fun root(p: Path): Path = when {
        p.normalize() != p -> error("Noncanonical torrent asset: $p")
        p.startsWith(work) -> work
        p.startsWith(job) -> job
        else -> error("Unconfined torrent asset: $p")
    }

    // JDK 17 does not expose the NTFS file ID. Dates alone can survive name tunnelling or an import.
    // Bind the actual inode to this generation. A hard-linked image file shares its source's mark.
    fun fingerprint(p: Path): String {
        root(p); TorrentFiles.directories(p.parent, false)
        return stamp(p, TorrentFiles.attrs(p)).also { require(it == owned[p]) { "Modified or unowned: $p" } }
    }

    private fun stamp(p: Path, attrs: BasicFileAttributes, markNew: Boolean = false): String =
        torrentStamp(id, p, attrs, markNew)


    fun save() {
        val assets = JsonObject()
        for ((p, s) in owned) {
            val r = root(p)
            val prefix = if (r == work) "work" else "job"
            val key = if (p == r) prefix else "$prefix/${r.relativize(p).toString().replace('\\','/')}"
            assets.addProperty(key, s)
        }
        TorrentFiles.save(record, JsonObject().apply {
            // Keep the generation/state header bounded: available() and orphan checks never read 'assets'.
            addProperty("version", if (compactJob) 2 else 1); addProperty("id", id); addProperty("sealed", sealed); addProperty("prepared", prepared)
            addProperty("ticket", ticket); addProperty("destination", TorrentFiles.key(destination)); add("assets", assets)
            if (partPlan.isNotEmpty()) add("downloadParts", JsonObject().apply { partPlan.forEach { (part, intent) -> addProperty(part.name, intent.name) } })
            if (!published.isEmpty) add("published", published)
        }.toString())
    }

    /** Called after preflight, before admitting any writers. Qt 6.10's Windows QLockFile can
     * create a long path but uses unprefixed Win32 deletion. Drop the redundant destination hash
     * from the profile path, leaving the ledger, UUID, and payload save paths unchanged. */
    fun compactProfile() {
        if (compactJob) return
        check(!sealed && writers.isEmpty())
        val old = job; val short = torrentJobPath(record, id, true)
        check(Files.notExists(short, NOFOLLOW_LINKS)) { "Workspace collision: $short" }
        val moved = !Files.notExists(old, NOFOLLOW_LINKS)
        if (moved) { fingerprint(old); Files.move(old, short) }
        for (p in owned.keys.filter { it.startsWith(old) }) {
            val stamp = owned.remove(p)!!
            if (moved) owned[short.resolve(old.relativize(p))] = stamp
        }
        compactJob = true; save()
    }

    /** Compatibility with ledgers that did not list Qt locks. Once the private client has stopped,
     * preserve a recognizable legacy lock outside the profile; never mark it as owned or delete it.
     * This also works if an earlier partial purge removed control.json but left the owned folders. */
    fun preserveLegacyLocks(log: (String) -> Unit) {
        if (compactJob) return
        requireClientStopped(job)
        for (p in qtSettingsLocks(job, id)) {
            if (p in owned || Files.notExists(p, NOFOLLOW_LINKS)) continue
            val file = TorrentFiles.file(p)
            var parent = p.parent
            while (parent != job.parent) { fingerprint(parent); parent = parent.parent }
            // A live Qt writer holds the lock with FILE_SHARE_READ only. No moving an occupied file.
            FileChannel.open(file, StandardOpenOption.READ, NOFOLLOW_LINKS, NOSHARE_WRITE).use { ch ->
                val bytes = Channels.newInputStream(ch).readNBytes(1025)
                val lines = bytes.toString(Charsets.UTF_8).split('\n')
                if (bytes.size > 1024 || lines.size != 6 || lines.last().isNotEmpty() ||
                    lines[0].toLongOrNull()?.let { it in 1L..0xffffffffL } != true || !lines[1].equals("qbittorrent", true)) return@use
                val backup = record.resolveSibling("preserved-qt-$id-${UUID.randomUUID()}-${p.fileName}")
                Files.move(file, backup) // same state volume, non-replacing; no deletion authority is granted
                log("已保留旧版下载器的残留锁文件：$backup")
            }
        }
    }

    /** Called only after createDirectory/createLink or non-replacing publication of an assembler output. */
    fun created(p: Path) {
        root(p); TorrentFiles.directories(p.parent, false)
        owned[p] = stamp(p, TorrentFiles.attrs(p), true)
    }

    fun mkdir(p: Path) {
        val r = root(p)
        if (p != r && p.parent !in owned) mkdir(p.parent)
        TorrentFiles.directories(p.parent, false)
        if (Files.notExists(p, NOFOLLOW_LINKS)) { Files.createDirectory(p); created(p) }
        else require(TorrentFiles.attrs(p).let { it.isDirectory && stamp(p, it) == owned[p] }) { "Unowned torrent folder: $p" }
    }

    /** MetadataReceived stops the torrent before payload download. A file already present at this gate
     * is reusable only if a previous attempt explicitly owned it, even when its name is in the torrent. */
    fun expectPayload(p: Path) {
        val r = root(p)
        require(r == work && p != r)
        var here = r
        for (part in r.relativize(p)) {
            here = here.resolve(part)
            if (Files.notExists(here, NOFOLLOW_LINKS)) break
            val a = TorrentFiles.attrs(here)
            require(a.isDirectory == (here != p) && here in owned && stamp(here, a) == owned[here]) {
                "Refusing pre-existing or modified payload path: $here"
            }
        }
        expect(p)
    }

    fun expect(p: Path, directory: Boolean = false) {
        val r = root(p)
        require(writers.putIfAbsent(p, directory).let { it == null || it == directory }) { "Conflicting torrent paths: $p" }
        if (p != r && writers[p.parent] != true) expect(p.parent, true)
    }

    /** Grant a writer slot on a re-added hash only after checking anything already at its
     * private backup path. A cancelled hash's old permission cannot bless a new user file. */
    fun admitRecord(p: Path) {
        require(p.startsWith(job))
        if (p in writers) return
        if (!Files.notExists(p, NOFOLLOW_LINKS)) fingerprint(p)
        expect(p)
    }

    fun retireRecord(p: Path) { require(p.startsWith(job)); writers.remove(p) }

    /** Visit for validation/observation only. Never follows reparse points and never deletes by walking. */
    private fun scan(r: Path, active: () -> Unit, problem: (Path, Exception) -> Unit = { _, e -> throw e },
                     visit: (Path, BasicFileAttributes) -> Unit) {
        TorrentFiles.directories(r.parent, false)
        if (Files.notExists(r, NOFOLLOW_LINKS)) return
        Files.walkFileTree(r, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                active()
                return try { visit(dir, TorrentFiles.attrs(dir)); FileVisitResult.CONTINUE }
                catch (e: Exception) { problem(dir, e); FileVisitResult.SKIP_SUBTREE }
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                active(); try { visit(file, TorrentFiles.attrs(file)) } catch (e: Exception) { problem(file, e) }
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, e: IOException): FileVisitResult {
                problem(file, e); return FileVisitResult.CONTINUE
            }
        })
    }

    fun verify(active: () -> Unit, roots: List<Path> = listOf(job, work), requireComplete: Boolean = false) {
        for (r in roots) {
            val missing = if (requireComplete) owned.keys.filter { it.startsWith(r) }.toMutableSet() else null
            scan(r, active) { p, a ->
                val expected = owned[p]
                require(expected != null && stamp(p, a) == expected) { "暂存文件与任务记录不符，未删除或接管：$p" }
                missing?.remove(p)
            }
            require(missing.isNullOrEmpty()) { "Files missing from staged image: ${missing?.first()}" }
        }
    }

    /** qBit may atomically rewrite its INI/fastresume and rename an incomplete download. Only these native
     * writer paths may change identity during this attempt, and only after a clean preflight. */
    fun freezeEngine(roots: List<Path> = listOf(job, work), liveStop: Boolean = false) {
        val errors = mutableListOf<String>()
        fun problem(p: Path, e: Exception) {
            if (e is TorrentWritePending) throw e
            if (errors.size < 8) errors += "$p: ${e.message}"
        }
        fun capture(p: Path, a: BasicFileAttributes) {
            val old = owned[p]
            if (old != null && a.isDirectory) require(stamp(p, a) == old) { "Workspace directory replaced" }
            else if (writers[p] == a.isDirectory) {
                // Ordinary payload files can grow, but an imported replacement is not a continuation.
                val nativeReplacement = p.startsWith(job) // Qt atomically replaces configuration and resume records
                val now = stamp(p, a, old == null || nativeReplacement)
                require(old == null || nativeReplacement || now.take(75) == old.take(75)) { "Payload identity changed" }
                owned[p] = now
            } else require(old != null && old == stamp(p, a)) { "Unrecognized qBittorrent output" }
        }
        for (r in roots) {
            try {
                scan(r, {}, ::problem) { p, a ->
                    if (liveStop && a.isRegularFile && writers[p] == false) {
                        // EE sets stoppedDL/stoppedUP before libtorrent's asynchronous disk flush.
                        // In particular NTFS can change last-write time when the last writer closes.
                        val guard = try { FileChannel.open(p, StandardOpenOption.READ, NOFOLLOW_LINKS, NOSHARE_WRITE, NOSHARE_DELETE) }
                        catch (e: IOException) { throw TorrentWritePending(p, e) }
                        guard.use { capture(p, TorrentFiles.attrs(p)) }
                    } else capture(p, a)
                }
            } catch (e: Exception) { problem(r, e) }
        }
        // Do not leave stale deletion authority for renamed/removed files.
        owned.keys.removeIf { p -> p in writers && roots.any { p.startsWith(it) } && Files.notExists(p, NOFOLLOW_LINKS) }
        save()
        if (errors.isNotEmpty()) throw IOException(errors.joinToString("; "))
    }

    /** The hash has stopped (or disappeared). Revoke write slots before trusting the pause or
     * deleting anything. If a native handle still has access, retry the snapshot or close the client. */
    fun quiesce(root: Path) {
        if (writers.keys.none { it.startsWith(root) }) return
        var waiting = false
        try { freezeEngine(listOf(root), liveStop = true) }
        catch (e: TorrentWritePending) { waiting = true; throw e }
        finally { if (!waiting) writers.keys.removeIf { it.startsWith(root) } }
    }

    /** Delete only positively owned leaves and EMPTY directories, checking every ancestor from the volume.
     * Continue independent paths even when one task component was modified or replaced by a junction. */
    fun remove(active: () -> Unit = {}, selected: (Path) -> Boolean) {
        val errors = mutableListOf<String>()
        val archive = work.resolve("archive")
        for (p in owned.keys.filter(selected).sortedByDescending { it.nameCount }) {
            active() // Already-removed paths are harmless on retry, even if we don't reach save().
            try {
                // Positive ownership alone is NOT authority to unlink a committed user's ZIP.
                require(!sealed || !p.startsWith(archive) || !p.fileName.toString().equals(SeedInstall.ZIP, true)) {
                    "Preserving the published install's original ZIP: $p"
                }
                val r = root(p)
                TorrentFiles.directories(r.parent, false)
                var cur = r
                while (cur != p && !Files.notExists(cur, NOFOLLOW_LINKS)) {
                    val a = TorrentFiles.attrs(cur)
                    require(a.isDirectory && stamp(cur, a) == owned[cur]) { "Workspace folder changed: $cur" }
                    cur = cur.resolve(cur.relativize(p).getName(0))
                }
                if (cur == p && !Files.notExists(p, NOFOLLOW_LINKS)) {
                    require(stamp(p, TorrentFiles.attrs(p)) == owned[p]) { "Modified or replaced (preserved): $p" }
                    Files.delete(p) // nonrecursive; a foreign child prevents deleting its parent
                }
                owned.remove(p)
            } catch (e: Exception) { if (errors.size < 8) errors += "${p}: ${e.message}" }
        }
        save()
        if (errors.isNotEmpty()) throw IOException("Some torrent files were preserved: ${errors.joinToString("; ")}")
    }

    fun forgetPublishedImage() {
        owned.entries.removeIf { (p, s) ->
            if (!p.startsWith(image)) false else {
                if (prepared && sealed && s.startsWith("f:")) published.addProperty(image.relativize(p).toString().replace('\\', '/'), s)
                true
            }
        }
        save()
    }

    /** Frames are unique and never reopened. Their directory ownership is persisted BEFORE spawn,
     * even when a crashed native client never got its chance to freeze individual configuration files. */
    fun requireSeedClientsStopped() {
        if (Files.notExists(seedClient, NOFOLLOW_LINKS)) return
        fingerprint(seedClient)
        for (p in owned.keys) if (p.parent == seedClient && !Files.notExists(p, NOFOLLOW_LINKS)) { fingerprint(p); requireClientStopped(p) }
    }

    fun verifyPublished(final: Path, active: () -> Unit) {
        require(prepared && sealed && !published.isEmpty) { "缺少已发布安装的文件清单" }
        for ((raw, stamp) in published.entrySet()) {
            active(); val p = final.resolve(TorrentFiles.relative(raw, workspaceKey = true))
            require(torrentStamp(id, TorrentFiles.file(p)) == stamp.asString) { "安装文件已变更，已停用做种：$p" }
        }
    }
}

internal fun torrentJobPath(record: Path, id: String, compact: Boolean): Path =
    record.resolveSibling(if (compact) id else "${record.fileName.toString().substringBefore('.')}-$id")

internal fun torrentStamp(id: String, p: Path, attrs: BasicFileAttributes = TorrentFiles.attrs(p), markNew: Boolean = false): String {
    require(attrs.isDirectory || attrs.isRegularFile)
    val view = Files.getFileAttributeView(p, UserDefinedFileAttributeView::class.java, NOFOLLOW_LINKS)
        ?: throw IOException("Workspace needs a local volume with persistent file attributes: $p")
    var a = attrs
    val marks = view.list()
    // On JDK 17 Windows the ADS name is appended AFTER the base-path long-name prefix decision.
    // A ~240-char path plus the old long stream name can fail with ERROR_PATH_NOT_FOUND. Short
    // for new generations; existing installer/legacy recovery marks retain exactly their identity.
    val mark = if ("VictoryTorrentOwner2" in marks) "VictoryTorrentOwner2" else "VTO2"
    val token = if (mark in marks) {
        require(view.size(mark) == 73) { "Invalid ownership mark: $p" }
        val b = ByteBuffer.allocate(73); require(view.read(mark, b) == 73)
        String(b.array(), Charsets.US_ASCII).also { require(it.startsWith("$id:")) { "Another job owns $p" } }
    } else {
        require(markNew) { "Unowned torrent asset: $p" }
        val t = "$id:${UUID.randomUUID()}"
        require(view.write(mark, ByteBuffer.wrap(t.toByteArray(Charsets.US_ASCII))) == 73) { "Cannot mark $p" }
        a = TorrentFiles.attrs(p); t
    }
    val identity = "$token:${a.creationTime()}:${a.fileKey()}"
    return if (a.isDirectory) "d:$identity" else "f:$identity:${a.size()}:${a.lastModifiedTime()}"
}

