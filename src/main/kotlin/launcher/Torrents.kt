package launcher

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.net.URI
import com.sun.nio.file.ExtendedOpenOption
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.util.UUID
import java.util.concurrent.CancellationException

/** Installs below destination (a parent directory). Never merges with an existing user-owned installation. */
class Torrents internal constructor(val tools: Path, val state: Path, gameHash: String = SeedInstall.HASH,
    archiveHash: String = SeedInstall.ARCHIVE_HASH,
    private val openSession: (Path, Path, String, () -> Unit) -> TorrentSession) : AutoCloseable {
    constructor(tools: Path, state: Path) : this(tools, state, openSession = TorrentClient.Companion::start)
    companion object {
        fun withLimits(tools: Path, state: Path, uploadMiB: Int, downloadMiB: Int): Torrents {
            require(uploadMiB in 1..2047 && downloadMiB in 0..2047)
            return Torrents(tools, state) { exe, job, id, active -> TorrentClient.startWithLimits(exe, job, id, uploadMiB, downloadMiB, active) }
        }
    }
    @Volatile internal var retainedZip: Path? = null
        private set
    @Volatile private var closed = false
    @Volatile private var live: TorrentSession? = null
    override fun close() { closed = true; live?.close() }

    private val game = TorrentPartItem(SeedPart.GAME, gameHash, SeedInstall.NAME, "game", "游戏本体")
    private val archive = TorrentPartItem(SeedPart.ARCHIVE, archiveHash, SeedInstall.ZIP, "archive", "运行程序压缩包")
    init { require(gameHash != archiveHash && listOf(gameHash, archiveHash).all { it.matches(Regex("[0-9a-f]{40}")) }) }
    private val pair = listOf(game, archive)

    internal fun transfer(destination: Path, requested: Set<SeedPart>? = null, programDir: Path? = null): SplitTransfer {
        require(requested == null || requested.isNotEmpty())
        require(programDir == null || requested == setOf(SeedPart.ARCHIVE))
        return Job(destination.toAbsolutePath().normalize(), requested, programDir)
    }
    fun install(destination: Path, log: (String) -> Unit): Path = transfer(destination).run(TransferControl({}), log)

    private inner class Job(val dest: Path, requested: Set<SeedPart>?, val programDir: Path?) : SplitTransfer {
        private val parts = TorrentParts(requested, programDir != null)
        val standalone get() = programDir != null
        override fun partStates() = parts.states()
        override fun requestPart(part: SeedPart, action: PartAction) = parts.request(part, action)
        private val ticket = UUID.randomUUID().toString()
        private var attached = false
        private val home = state.toAbsolutePath().normalize().resolve("torrent-install-v2")
        private val final = dest.resolve(game.name)
        private val key = SeedInstall.key(dest) + if (standalone) "-program" else ""
        private val record = home.resolve("$key.json")

        private fun <T> locked(body: () -> T): T {
            require(!dest.startsWith(home) && !home.startsWith(final) && !tools.toAbsolutePath().normalize().startsWith(final)) { "Installation overlaps launcher files" }
            return torrentInstallLock(home, true, body)
        }

        override fun run(control: TransferControl, log: (String) -> Unit): Path = locked {
            fun active() {
                control.checkpoint()
                if (closed || Thread.currentThread().isInterrupted) throw CancellationException("Torrent installation cancelled")
            }
            // A dormant job may have accepted a command just before a shutdown checkpoint.
            // Bind its ledger and persist that intent even when this attempt starts pre-paused.
            if (!attached) active()
            TorrentFiles.directories(dest)
            if (programDir != null) checkProgramDirectory(programDir)
            if (!standalone && Files.notExists(record, NOFOLLOW_LINKS) && Files.exists(final, NOFOLLOW_LINKS)) {
                // Read-only compatibility with completed v1 installations. Never adopt a legacy partial tree.
                val legacy = home.resolveSibling("torrent-install-v1").resolve("$key.id")
                require(Files.exists(legacy, NOFOLLOW_LINKS)) { "Destination already exists: $final" }
                return@locked installed(final, UUID.fromString(TorrentFiles.read(legacy)).toString()).also { control.beginCommit() }
            }
            require(listOf(home, dest).all { Files.getFileStore(it).supportsFileAttributeView(UserDefinedFileAttributeView::class.java) }) {
                "请选择支持持久文件标识的本地 NTFS 安装目录。"
            }
            var o = TorrentOwnership.open(record, dest, ticket)
            require(!attached || o.ticket == ticket) { "A different task owns this destination" }
            o.ticket = ticket; o.save(); attached = true
            if (!standalone && Files.exists(final, NOFOLLOW_LINKS)) {
                val result = installed(final, o.id); control.beginCommit()
                cleanPublished(o, result, log); return@locked result
            }
            if (o.sealed && Files.notExists(o.image, NOFOLLOW_LINKS)) {
                // Keep the previous ZIP even after a user moves/deletes their published image. Retire
                // the ledger without touching that generation; the new install gets fresh originals.
                requireClientStopped(o.job); o.requireSeedClientsStopped()
                Files.move(TorrentFiles.file(record), record.resolveSibling("$key.${o.id}.sealed.json"))
                o = TorrentOwnership.open(record, dest, ticket); o.save()
            }
            if (o.sealed) {
                o.verify(::active, listOf(o.image, o.work.resolve(archive.folder)), requireComplete = true)
                val result = final.resolve(o.image.relativize(installed(o.image, o.id))); active(); control.beginCommit()
                Files.move(o.image, final); cleanPublished(o, result, log); return@locked result
            }
            parts.attach(o.partPlan)
            var terminal = false
            try {
                o.persistParts(parts.plan()); active(); requireClientStopped(o.job)
                // An orderly exit may have interrupted an accepted stop/delete before its ack.
                // With no native process and Legacy resume storage, finish just that hash offline.
                for (item in pair) {
                    val plan = parts.plan(); o.persistParts(plan)
                    val mode = plan.getValue(item.part)
                    if (mode == TorrentIntent.PAUSING) parts.acknowledge(item.part, mode, TorrentIntent.PAUSED)
                    if (mode.cleaning && !parts.blocked(item.part)) {
                        try {
                            item.remove(o, mode == TorrentIntent.PURGING)
                            parts.acknowledge(item.part, mode, if (mode == TorrentIntent.PURGING) TorrentIntent.PURGED else TorrentIntent.KEPT)
                        } catch (e: Exception) { parts.error(item.part, mode, "清理未完成：${e.message}"); log("${item.label}：${e.message}") }
                    }
                }
                val plan = parts.plan()
                if (!parts.finishable() && plan.none { (p, m) -> !parts.blocked(p) &&
                        (m == TorrentIntent.DOWNLOAD || m.cleaning || m == TorrentIntent.PAUSING) }) throw PairDormant()
                // Before loading ANY fastresume, check both complete trees, including configuration.
                try { o.preserveLegacyLocks(log); o.verify(::active); active(); o.compactProfile() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    throw IOException("无法安全续传；请保留暂存文件，不要用「清除下载内容」尝试恢复。\n${e.message}", e)
                }
                val locks = qtSettingsLocks(o.job, o.id)
                o.remove(::active) { it in locks || it.startsWith(o.image) || it.startsWith(o.scratch) ||
                    it == o.seedManifest || it == o.seedMeta || it == o.archiveMeta }
                try { o.mkdir(o.job); o.mkdir(o.work) } finally { o.save() }
                expectProfile(o, o.job, o.id, emptyList())
                for (item in pair) if (!plan.getValue(item.part).removed) item.admitRecords(o)
                val entries: Map<TorrentPartItem, List<TorrentEntry>>
                try {
                    for (item in pair) if (plan[item.part] == TorrentIntent.DOWNLOAD)
                        control.report(TransferMeter(item.label, "启动独立下载器", detail = item.name))
                    val q = openSession(tools.toAbsolutePath().normalize().resolve("qbittorrent.exe"), o.job, o.id, ::active)
                    try {
                        live = q
                        val session = TorrentPartsSession(q, o, parts, pair, { rows(q, o) },
                            { item -> add(q, item, o.work.resolve(item.folder)) },
                            { item, complete -> files(q, o, item, complete, ::active) }, ::active, control::report, log)
                        try { entries = session.receive() } finally {
                            try { session.quiesceForClose { files(q, o, it, false, {}) } }
                            catch (e: Exception) { log("未能确认最后的元数据；不会删除未识别的文件：${e.message}") }
                        }
                    } finally { try { q.close() } finally { live = null } }
                } finally { requireClientStopped(o.job); o.freezeEngine() }
                active()
                if (archive !in entries) {
                    val files = entries.getValue(game)
                    val folder = o.work.resolve(game.folder)
                    val top = files.first().rel.getName(0)
                    val root = if (files.all { it.rel.nameCount > 1 && it.rel.startsWith(top) }) folder.resolve(top) else folder
                    o.verify(::active, listOf(folder))
                    o.persistParts(parts.plan()); active(); control.beginCommit()
                    log("游戏文件已就绪：$root。下载游戏主程序后将自动组装。")
                    return@locked root
                }
                val zip = entries.getValue(archive).singleOrNull { it.rel.fileName.toString().equals(archive.name, true) }
                    ?: throw IOException("Missing or ambiguous ${archive.name}")
                val original = o.work.resolve(archive.folder).resolve(zip.rel)
                FileChannel.open(TorrentFiles.file(original), READ, NOFOLLOW_LINKS, ExtendedOpenOption.NOSHARE_WRITE, ExtendedOpenOption.NOSHARE_DELETE).use {
                    o.fingerprint(original)
                    if (game !in entries) {
                        o.persistParts(parts.plan())
                        retainedZip = original
                        log("原始游戏主程序 ZIP 已保留：$original")
                        if (programDir == null) {
                            active(); control.beginCommit()
                            return@locked original
                        }
                        val rel = try {
                            TorrentPayload.assemble(o, o.work.resolve(game.folder), emptyList(), original, ::active, control::report)
                        } finally { o.save() }
                        o.verify(::active, listOf(o.image), requireComplete = true)
                        require(installed(o.image, o.id) == o.image.resolve(rel))
                        return@locked publishProgram(o, programDir, rel, control, log)
                    }
                    log("两个下载均已通过分片与文件检查，正在组装安装文件。")
                    val exe = try {
                        TorrentPayload.assemble(o, o.work.resolve(game.folder), entries.getValue(game), original, ::active, control::report)
                    } finally { o.save() } // includes partially copied files on CRC/disk errors
                    o.verify(::active, listOf(o.image), requireComplete = true); require(installed(o.image, o.id) == o.image.resolve(exe))
                    try { SeedInstall.capture(o, exe, entries.getValue(game), entries.getValue(archive), zip, game.hash, archive.hash, ::active, log) }
                    finally { o.save() }
                    TorrentFiles.directories(dest, false)
                    active(); control.beginCommit(); o.sealed = true; o.save()
                    Files.move(o.image, final) // same volume, non-replacing; ATOMIC_MOVE on Windows can replace
                    final.resolve(exe).also { result -> terminal = true; cleanPublished(o, result, log, original) }
                }
            } catch (dormant: PairDormant) {
                // A delete acknowledgement from the live session can complete the pair. Retire
                // its shared profile only AFTER close/freeze. An ADD racing this gate wins or loses atomically.
                if (parts.freezeIf { modes -> modes.all { it.removed } }) {
                    val purge = parts.plan().values.all { it == TorrentIntent.PURGED }
                    o.persistParts(parts.plan()); requireClientStopped(o.job); o.requireSeedClientsStopped()
                    removeAssets(o, purge, log)
                    if (purge) Files.delete(TorrentFiles.file(record)) else { o.partPlan = emptyMap(); o.save() }
                    terminal = true; throw PairRemoved()
                }
                throw dormant
            } catch (e: Exception) {
                if (e !is CancellationException || parts.plan().values.all { it == TorrentIntent.READY }) parts.invalidateJointProofs()
                if (e !is CancellationException && e !is PairRemoved) {
                    for ((part, mode) in parts.plan()) {
                        val detail = e.message ?: "无法继续"
                        if (mode == TorrentIntent.DOWNLOAD || mode == TorrentIntent.READY) parts.error(part, mode, detail)
                        if (e is TorrentWritePending && (mode.cleaning || mode == TorrentIntent.PAUSING) &&
                            pair.any { it.part == part && e.path.startsWith(o.work.resolve(it.folder)) })
                            parts.error(part, mode, detail)
                    }
                }
                throw e
            } finally {
                // Close the acceptance window BEFORE the final save; even a shutdown checkpoint
                // racing the last UI command cannot discard an accepted scoped cleanup.
                parts.enable(false)
                if (!terminal) { o.persistParts(parts.plan()); if (!o.sealed && !control.committed) parts.enable(true) }
            }
        }

        private fun cleanPublished(o: TorrentOwnership, result: Path, log: (String) -> Unit, knownZip: Path? = null) {
            try {
                requireClientStopped(o.job); o.requireSeedClientsStopped(); o.forgetPublishedImage()
                SeedInstall.clean(o, game.hash, archive.hash)
            } catch (e: Exception) { log("游戏已安装；暂存文件未全部清理：${e.message}") }
            (knownZip ?: SeedInstall.archivePath(state, result))?.let { log("原始加密程序 ZIP 已保留：$it") }
        }

        override fun cancel(purge: Boolean, log: (String) -> Unit) {
            if (!attached) return // even cancel-before-run must not claim someone else's job
            locked {
                if (Files.notExists(record, NOFOLLOW_LINKS)) return@locked
                val o = TorrentOwnership.open(record, dest, ticket)
                require(o.ticket == ticket) { "Another task owns this workspace; no files removed" }
                if (o.sealed || (!standalone && !Files.notExists(final, NOFOLLOW_LINKS))) { log("已发布的安装与原始 ZIP 均已保留。"); return@locked }
                requireClientStopped(o.job); o.requireSeedClientsStopped() // offline, never start a client for cleanup
                removeAssets(o, purge, log)
                if (purge) Files.delete(TorrentFiles.file(record))
                log(if (purge) "已清除两个下载任务及其暂存文件。" else "已清除两个下载任务的记录；已下载的数据可在下次安装时重新校验使用。")
            }
        }

        private fun removeAssets(o: TorrentOwnership, purge: Boolean, log: (String) -> Unit) {
            require(!o.sealed) { "Cannot cancel a committed publication" }
            o.preserveLegacyLocks(log)
            // A kept cache needs only the two data folders and their positive ownership manifest.
            o.remove { p -> purge || (p != o.work && pair.none { p.startsWith(o.work.resolve(it.folder)) }) }
            o.verify({}) // also detect unowned roots/entries that were never in the ledger
            require(Files.notExists(o.job, NOFOLLOW_LINKS) && (!purge || Files.notExists(o.work, NOFOLLOW_LINKS))) { "Unsafe workspace leftovers: ${o.job}, ${o.work}" }
        }
    }

    private fun installed(root: Path, id: String): Path {
        TorrentFiles.directories(root, false)
        val receipt = TorrentFiles.read(root.resolve(TorrentPayload.RECEIPT)).split('\n')
        require(receipt.size == 2 && receipt.first() == id) { "Game installation receipt does not match: $root" }
        val rel = TorrentFiles.relative(receipt.last())
        require(rel.fileName.toString().equals(TorrentPayload.EXE, true)) { "Invalid executable receipt" }
        return TorrentFiles.file(root.resolve(rel)).also { require(Files.size(it) > 0) { "Installed executable is empty" } }
    }

    /** One coherent snapshot. An unfiltered query also enforces that resuming the private session cannot
     * resume an unexpected third torrent. Never send WebUI operations to the user's qBit. */
    private fun rows(q: TorrentSession, o: TorrentOwnership): Map<TorrentPartItem, JsonObject> {
        val result = mutableMapOf<TorrentPartItem, JsonObject>()
        for (el in JsonParser.parseString(q.call("torrents/info")).asJsonArray) {
            val row = el.asJsonObject
            val item = pair.singleOrNull { it.hash.equals(row["hash"].asString, true) } ?: error("Foreign task in private qBittorrent profile")
            require(item.hash.equals(row["infohash_v1"].asString, true) && result.put(item, row) == null) { "Unexpected v1 torrent identity" }
            val folder = o.work.resolve(item.folder)
            fun absolute(s: String) = Path.of(s).also { require(it.isAbsolute && it.normalize() == it) { "Invalid qBittorrent path" } }
            require(absolute(row["save_path"].asString) == folder) { "Unexpected torrent save path" }
            for (key in listOf("download_path", "content_path", "root_path")) row[key]?.asString?.takeIf(String::isNotBlank)?.let {
                require(absolute(it).startsWith(folder)) { "qBittorrent $key outside the private download folder" }
            }
        }
        return result
    }

    private fun add(q: TorrentSession, item: TorrentPartItem, folder: Path) {
        val body = q.call("torrents/add", mapOf(
            "urls" to "magnet:?xt=urn:btih:${item.hash}&dn=${item.name}", "savepath" to folder.toString(),
            "autoTMM" to "false", "useDownloadPath" to "false", "seedMode" to "false",
            "contentLayout" to "Original", "stopped" to "false", "stopCondition" to "MetadataReceived"))
        val reply = JsonParser.parseString(body).asJsonObject
        val ids = reply.getAsJsonArray("added_torrent_ids")
        val added = reply["success_count"].toString() == "1" && reply["pending_count"].toString() == "0" && ids.singleOrNull()?.asString.equals(item.hash, true)
        val pending = reply["success_count"].toString() == "0" && reply["pending_count"].toString() == "1" && ids.isEmpty
        if (reply["failure_count"].asInt > 0) throw TorrentAddRejected("qBittorrent refused ${item.name}")
        require(added || pending) { "qBittorrent did not confirm ${item.name}" }
    }

    private fun files(q: TorrentSession, o: TorrentOwnership, item: TorrentPartItem, complete: Boolean, active: () -> Unit): List<TorrentEntry> {
        val list = JsonParser.parseString(q.call("torrents/files?hash=${item.hash}")).asJsonArray
        require(list.size() in 1..250000) { "Unexpected torrent file count" }
        val seen = HashSet<Path>()
        val result = list.map {
            active(); val row = it.asJsonObject; val rel = TorrentFiles.relative(row["name"].asString)
            val size = row["size"].asLong
            require(seen.add(rel) && size >= 0 && row["priority"].asInt > 0 && rel.getName(0) != Path.of(".${item.hash}.parts")) {
                "Invalid, reserved or skipped torrent file: $rel"
            }
            val file = o.work.resolve(item.folder).resolve(rel)
            if (complete) require((size == 0L || row["progress"].asDouble == 1.0) && Files.size(TorrentFiles.file(file)) == size) { "Incomplete torrent file: $rel" }
            TorrentEntry(rel, size)
        }
        if (!complete) for (entry in result) {
            active(); val p = o.work.resolve(item.folder).resolve(entry.rel)
            o.expectPayload(p); o.expectPayload(p.resolveSibling("${p.fileName}.!qB"))
        }
        return result
    }


}

internal fun <T> torrentInstallLock(home: Path, create: Boolean, body: () -> T): T {
    TorrentFiles.directories(home, create)
    val lock = home.resolve("install.lock") // shared interprocess lock, not a per-job artifact
    if (Files.exists(lock, NOFOLLOW_LINKS)) TorrentFiles.file(lock)
    val opts = mutableSetOf<java.nio.file.OpenOption>(WRITE, NOFOLLOW_LINKS, ExtendedOpenOption.NOSHARE_DELETE)
    if (create) opts.add(CREATE)
    FileChannel.open(lock, opts).use { ch ->
        val lockHandle = try { ch.tryLock() } catch (_: OverlappingFileLockException) { null }
        return requireNotNull(lockHandle) { "Another torrent installation is in progress" }.use { body() }
    }
}

internal fun requireClientStopped(job: Path) {
    val f = job.resolve("control.json")
    if (Files.notExists(f, NOFOLLOW_LINKS)) return
    val row = JsonParser.parseString(TorrentFiles.read(f)).asJsonObject
    val handle = ProcessHandle.of(row["pid"].asLong).orElse(null) ?: return
    require(!handle.isAlive || handle.info().startInstant().orElseThrow().toString() != row["started"].asString) {
        "Private qBittorrent process is still running; refusing to touch its workspace (PID ${handle.pid()})"
    }
}

private val settingsInis = listOf("qBittorrent.ini", "qBittorrent_new.ini", "qBittorrent-data.ini")
private fun profileBase(job: Path, id: String) = job.resolve("profile/qBittorrent_Victory${id.replace("-", "")}")
internal fun qtSettingsLocks(job: Path, id: String): Set<Path> = settingsInis.flatMapTo(mutableSetOf()) { ini ->
    val base = profileBase(job, id)
    listOf(base.resolve("config/$ini.lock"), base.resolve("config/$ini.lock.rmlock"))
}

internal fun expectProfile(o: TorrentOwnership, job: Path, id: String, hashes: List<String>) {
    o.expect(job.resolve("control.json"))
    val base = profileBase(job, id)
    for (file in qtSettingsLocks(job, id)) o.expect(file)
    for (ini in settingsInis) o.expect(base.resolve("config/$ini"))
    for (dir in listOf("cache", "config", "data", "downloads", "data/BT_backup", "data/logs", "data/rss/articles", "config/rss")) o.expect(base.resolve(dir), true)
    for (file in listOf("config/lockfile",
        "config/categories.json", "config/watched_folders.json", "config/rss/feeds.json", "config/rss/download_rules.json",
        "data/BT_backup/queue", "data/GeoDB/dbip-country-lite.mmdb", "data/logs/qbittorrent.log", "data/web_clientdata.json",
        "data/BackupTorrentFiles.db", "data/BackupTorrentFiles.db-wal", "data/BackupTorrentFiles.db-shm")) o.expect(base.resolve(file))
    for (hash in hashes) for (suffix in listOf(".torrent", ".fastresume")) o.expect(base.resolve("data/BT_backup/${hash}$suffix"))
}

internal fun trackerList(): String {
    val stream = Torrents::class.java.getResourceAsStream("/tracker.txt") ?: throw IOException("Missing bundled /tracker.txt")
    val valid = stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
        lines.map { it.trim().removePrefix("\uFEFF") }.filter { it.isNotBlank() && !it.startsWith('#') }
            .filter { line -> runCatching { val u = URI(line); u.scheme?.lowercase() in setOf("http", "https", "udp", "ws", "wss") && u.host != null }.getOrDefault(false) }
            .distinct().toList()
    }
    require(valid.isNotEmpty()) { "No tracker URLs in /tracker.txt" }; return valid.joinToString("\n")
}

/** EE time infinity is 100 days, not a real ETA. Checking progress is never a download-byte counter. */
internal fun torrentMeter(name: String, row: JsonObject): TransferMeter {
    val status = row["state"].asString
    val meta = row["has_metadata"].asBoolean
    val phase = when {
        !meta -> "获取元数据"
        status.startsWith("checking") -> "校验分片"
        status == "error" || status == "missingFiles" -> "检查下载"
        status == "stoppedUP" -> "校验下载文件"
        else -> "下载"
    }
    fun number(key: String) = row[key]?.takeUnless { it.isJsonNull }?.asLong?.takeIf { it >= 0 }
    return TransferMeter(name, phase, if (meta) number("completed") else null, if (meta) number("size") else null,
        number("dlspeed"), if (meta) number("eta")?.takeIf { it < 8640000 } else null, status, number("upspeed"))
}
