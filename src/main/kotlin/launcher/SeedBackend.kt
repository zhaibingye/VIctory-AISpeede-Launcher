// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class SeedBackend(private val tools: Path, private val state: Path, private val gameHash: String,
    private val archiveHash: String = SeedInstall.ARCHIVE_HASH,
    private val open: (Path, Path, String, Int, () -> Unit) -> TorrentSession) {
    constructor(tools: Path, state: Path) : this(tools, state, SeedInstall.HASH, SeedInstall.ARCHIVE_HASH, TorrentClient.Companion::startWithLimit)
    init { require(gameHash != archiveHash && listOf(gameHash, archiveHash).all { it.matches(Regex("[0-9a-f]{40}")) }) }
    private fun locate(exe: Path) = SeedInstall.locate(state, exe, gameHash, archiveHash)
    fun available(gameExe: Path): Boolean = try { locate(gameExe); true } catch (_: Exception) { false }

    private data class Item(val part: SeedPart, val hash: String, val root: Path, val torrent: Path, val meta: SeedMetadata) {
        // qBittorrent Path::findRootFolder uses the common first component, never a string prefix.
        val folder = meta.layout.first().rel.getName(0).takeIf { first -> meta.layout.all { it.rel.nameCount > 1 && it.rel.getName(0) == first } }?.let(root::resolve)
        val content = meta.layout.singleOrNull()?.let { root.resolve(it.rel) } ?: folder ?: root
    }

    /** available(), publication and cancel are offline. All guards, including those on the ZIP and
     * both sanitized descriptors, live until after synchronous shutdown of the sole private client. */
    fun run(gameExe: Path, uploadMiB: Int, active: () -> Unit, control: SeedControl, report: (SeedSample) -> Unit) {
        require(uploadMiB in 1..2047); active()
        if (control.demand().running.isEmpty()) return
        val first = locate(gameExe)
        torrentInstallLock(first.home, false) {
            val exe = gameExe.toAbsolutePath().normalize()
            val pinned = listOf(first.dest.resolve(SeedInstall.NAME).resolve(TorrentPayload.RECEIPT), exe,
                first.job.resolve("seed.json"), first.job.resolve("game.torrent"), first.job.resolve("archive.torrent"))
            fun pinnedAt(i: Int, body: () -> Unit) {
                if (i == pinned.size) body() else FileChannel.open(TorrentFiles.file(pinned[i]), READ, NOFOLLOW_LINKS, NOSHARE_WRITE, NOSHARE_DELETE).use { pinnedAt(i + 1, body) }
            }
            pinnedAt(0) {
                val loc = locate(exe); require(loc.id == first.id)
                val o = TorrentOwnership.open(loc.record, loc.dest, "read-only")
                require(o.sealed && o.prepared && o.id == loc.id && o.job == loc.job) { "安装代不符，需重新选择完整安装" }
                requireClientStopped(o.job); o.requireSeedClientsStopped()
                for (p in listOf(o.job, o.seedManifest, o.seedMeta, o.archiveMeta)) o.fingerprint(p)
                val game = Item(SeedPart.GAME, gameHash, loc.game, o.seedMeta, SeedMetadata.readLocal(o.seedMeta, gameHash, active))
                val archive = Item(SeedPart.ARCHIVE, archiveHash, loc.archive, o.archiveMeta, SeedMetadata.readLocal(o.archiveMeta, archiveHash, active))
                require(game.meta.total == loc.manifest["gameTotal"].asLong && archive.meta.total == loc.manifest["archiveTotal"].asLong &&
                    archive.meta.layout.single().rel == loc.archive.relativize(loc.zip)) { "保留原始文件与双任务清单不符" }
                report(SeedSample("正在离线校验游戏本体与程序 ZIP 的原始分片", emptyMap())); active()
                if (control.demand().running.isEmpty()) return@pinnedAt
                o.verifyPublished(loc.dest.resolve(SeedInstall.NAME), active)
                o.verify(active, listOf(o.work), requireComplete = true)
                game.meta.withVerifiedFiles(game.root, { o.fingerprint(it) }, active) {
                    archive.meta.withVerifiedFiles(archive.root, { o.fingerprint(it) }, active) verified@ {
                        // Only publish denominators after verification. Re-evaluate the policy before
                        // submitting anything, so a restored, satisfied hash cannot even announce.
                        val pair = listOf(game, archive)
                        report(SeedSample("原始分片校验完成", pair.associate { it.part to SeedTraffic(0, it.meta.total, 0, 0, false) })); active()
                        if (control.demand().running.isEmpty()) return@verified
                        // Never load a previous client's fastresume, including crash frames.
                        val frame = o.seedClient.resolve(UUID.randomUUID().toString())
                        o.mkdir(o.seedClient); require(Files.notExists(frame, NOFOLLOW_LINKS)); o.mkdir(frame); o.save()
                        expectProfile(o, frame, o.id, pair.map { it.hash }) // allowable profile outputs, not submission authority
                        try {
                            active(); open(tools.toAbsolutePath().normalize().resolve("qbittorrent.exe"), frame, o.id, uploadMiB, active).use { q ->
                                share(q, pair, active, control, report)
                            }
                        } finally {
                            requireClientStopped(frame); o.freezeEngine(listOf(frame)); o.remove { it.startsWith(frame) }
                            if (Files.newDirectoryStream(o.seedClient).use { !it.iterator().hasNext() }) o.remove { it == o.seedClient }
                        }
                    }
                }
            }
        }
    }

    private fun share(q: TorrentSession, pair: List<Item>, active: () -> Unit, control: SeedControl, report: (SeedSample) -> Unit) {
        val submitted = mutableMapOf<Item, StreamSession>()
        fun waitPoll() { active(); Thread.sleep(150) }
        // EE 5.3.1.10 serialize_torrent.cpp: unfiltered torrents/info includes the actual paths,
        // v1 infohash, pieces, uploaded_session (payload), upspeed and connections_count.
        fun snapshot(): Map<Item, JsonObject> {
            val result = mutableMapOf<Item, JsonObject>()
            for (el in JsonParser.parseString(q.call("torrents/info")).asJsonArray) {
                val r = el.asJsonObject
                val item = submitted.keys.singleOrNull { it.hash == r["hash"].asString } ?: error("做种配置中含有未提交的任务")
                require(result.put(item, r) == null && r["infohash_v1"].asString == item.hash && r["has_metadata"].toString() == "true" &&
                    Path.of(r["save_path"].asString) == item.root && r["download_path"].asString.isEmpty() &&
                    Path.of(r["content_path"].asString) == item.content && r["root_path"].asString.let { if (it.isEmpty()) item.folder == null else Path.of(it) == item.folder } &&
                    r["auto_tmm"].toString() == "false") { "做种任务或原始路径不符" }
                require(r["downloaded_session"].toString() == "0") { "做种任务意外请求下载，已停止" }
            }
            return result
        }
        fun complete(item: Item, r: JsonObject) = r["amount_left"].asLong == 0L && r["progress"].asDouble == 1.0 &&
            // EE's total_size includes pads; libtorrent total_wanted (size) may include partial pad blocks.
            r["total_size"].asLong == item.meta.paddedTotal && r["size"].asLong in item.meta.total..item.meta.paddedTotal &&
            r["pieces_have"].asLong == item.meta.count.toLong() && r["pieces_num"].asLong == item.meta.count.toLong()
        val trackers = trackerList()
        fun submit(item: Item) {
            active()
            if (control.demand().intent(item.part) != SeedIntent.RUN) return
            // Sanitized (no announces), read-locked local metainfo. Always add individually STOPPED,
            // including hot adds while the sibling and the global session are running.
            val reply = JsonParser.parseString(q.addMetainfo(item.torrent, mapOf("savepath" to item.root.toString(), "autoTMM" to "false",
                "useDownloadPath" to "false", "contentLayout" to "Original", "stopped" to "true", "seedMode" to "true"))).asJsonObject
            require(reply["failure_count"].toString() == "0" && reply["pending_count"].toString() == "0" && reply["success_count"].toString() == "1" &&
                reply.getAsJsonArray("added_torrent_ids").singleOrNull()?.asString == item.hash) { "下载器未接受正确的本地种子" }
            submitted[item] = StreamSession(item.meta.total)
        }
        fun validateLayout(item: Item) {
            active(); val files = JsonParser.parseString(q.call("torrents/files?hash=${item.hash}")).asJsonArray.mapIndexed { idx, el ->
                active(); val r = el.asJsonObject; val size = r["size"].asLong
                require(r["index"].asInt == idx && r["priority"].asInt > 0 && (size == 0L || r["progress"].asDouble == 1.0))
                TorrentEntry(TorrentFiles.relative(r["name"].asString), size)
            }
            require(files == item.meta.layout) { "做种任务实际布局与原始数据不符" }
        }

        active(); require(snapshot().isEmpty()) { "做种配置必须为空" }
        var resumed = false
        while (true) {
            active(); val rows = snapshot(); val now = System.nanoTime()
            val streams = mutableMapOf<SeedPart, SeedTraffic>()
            // Never infer who is stopped from wanted(). Validate every native row, including a
            // confirmed stop until removal is acknowledged by absence from unfiltered info.
            for ((item, slot) in submitted.toMap()) {
                val r = rows[item]
                val deleting = slot.deleting
                if (deleting != null) {
                    if (r == null) { submitted.remove(item); control.observed(item.part, SeedIntent.REMOVE) }
                    else require(r["state"].asString == "stoppedUP" && complete(item, r) && now - deleting < TimeUnit.SECONDS.toNanos(15)) {
                        "未能确认取消的做种任务已移除"
                    }
                } else if (slot.started != null) {
                    if (r != null) require(complete(item, r)) { "${item.part.title}不再完整；不会下载或修复文件。" }
                    val row = slot.observe(r, now)
                    streams[item.part] = row
                    if (row.seeding && slot.stopRequestedAt == null) control.observed(item.part, SeedIntent.RUN)
                    if (slot.stopped) control.observed(item.part, SeedIntent.HOLD)
                } else {
                    val verified = r != null && r["state"].asString == "stoppedUP" && complete(item, r)
                    if (verified) {
                        // On a hot ADD this denominator might resolve a previously unknown ratio.
                        streams[item.part] = SeedTraffic(0, item.meta.total, 0, 0, false)
                        control.observed(item.part, SeedIntent.HOLD)
                    } else require(!slot.ready && (r == null || r["state"].asString in setOf("checkingResumeData", "checkingUP", "checkingDL", "stoppedDL", "stoppedUP")) &&
                        now - slot.added < TimeUnit.SECONDS.toNanos(60)) { "下载器未确认本地完整分片；不会补下载。" }
                }
            }
            val sharing = streams.filterValues { it.seeding }.keys
            if (streams.isNotEmpty()) report(SeedSample(if (sharing.isEmpty()) "正在确认做种任务状态" else
                "正在做种 · ${sharing.joinToString("、") { it.title }}", streams))
            active()
            val readyToStart = mutableListOf<Item>()
            var changed = false
            for (item in pair) {
                active()
                val intent = control.demand().intent(item.part)
                val slot = submitted[item]
                if (slot == null) {
                    if (intent == SeedIntent.RUN) { submit(item); changed = true }
                    else control.observed(item.part, intent)
                    continue
                }
                if (slot.deleting != null) continue
                val r = rows[item]
                val paused = r != null && r["state"].asString == "stoppedUP" && complete(item, r)
                if (intent != SeedIntent.RUN) {
                    if (slot.started != null && slot.stopRequestedAt == null) {
                        q.call("torrents/stop", mapOf("hashes" to item.hash)); slot.stopRequestedAt = System.nanoTime(); changed = true
                    } else if (intent == SeedIntent.REMOVE && (slot.stopped || (slot.started == null && paused))) {
                        if (r != null) {
                            q.call("torrents/delete", mapOf("hashes" to item.hash, "deleteFiles" to "false"))
                            slot.deleting = System.nanoTime()
                        } else { submitted.remove(item); control.observed(item.part, SeedIntent.REMOVE) }
                        changed = true
                    }
                } else if (slot.started == null || slot.stopped) {
                    if (r == null && slot.stopped) { // explicitly requested; no row left in the native session
                        submitted.remove(item); control.observed(item.part, SeedIntent.REMOVE); submit(item); changed = true
                    } else if (paused) {
                        if (slot.ready) readyToStart += item
                        else {
                            validateLayout(item); active()
                            if (control.demand().intent(item.part) == SeedIntent.RUN) {
                                q.call("torrents/addTrackers", mapOf("hash" to item.hash, "urls" to trackers))
                                slot.ready = true; changed = true // insist on a fresh complete, stopped snapshot before start
                            }
                        }
                    }
                }
            }
            val wanted = control.demand().running
            if (wanted.isEmpty()) return // q.close() is the final acknowledgement for the last source
            val safeToRelease = !resumed && readyToStart.map { it.part }.containsAll(wanted) && submitted.keys.all { item ->
                rows[item]?.let { it["state"].asString == "stoppedUP" && complete(item, it) } == true
            }
            if (readyToStart.isNotEmpty() && (resumed || safeToRelease)) {
                // Unpause the initially empty/stopped session BEFORE issuing any per-hash start.
                // After every potentially slow call, read the current policy again, not a cached selection.
                if (!resumed) { active(); q.resumeSession(); resumed = true }
                active(); val latest = control.demand().running
                val start = readyToStart.filter { it.part in latest }
                if (start.isNotEmpty()) {
                    q.call("torrents/start", mapOf("hashes" to start.joinToString("|") { it.hash }))
                    for (item in start) submitted.getValue(item).start()
                    changed = true
                }
            }
            if (!changed) {
                val awaiting = submitted.any { (item, s) -> s.deleting != null || s.stopRequestedAt != null && !s.stopped || s.started == null && item.part in wanted }
                repeat(if (awaiting) 1 else 5) { waitPoll() }
            }
        }
    }

    /** One lifecycle and one segmented uploaded_session counter per submitted infohash. A successful
     * POST is not a stop acknowledgement. Keep checking while the sibling uploads; fail closed if
     * the stop is ignored, or if a confirmed-stopped torrent ever starts sharing again. */
    private class StreamSession(private val total: Long) {
        val added = System.nanoTime()
        var ready = false
        var deleting: Long? = null
        var started: Long? = null
            private set
        var stopRequestedAt: Long? = null
        var stopped = false
            private set
        private var seenSharing = false
        private var previous = 0L
        private var uploaded = 0L

        fun start() {
            started = System.nanoTime(); stopped = false; stopRequestedAt = null; seenSharing = false
        }

        fun observe(r: JsonObject?, now: Long): SeedTraffic {
            if (r == null) {
                require(stopped) { "未确认停止的做种任务意外消失" }
                return SeedTraffic(uploaded, total, 0, 0, false)
            }
            val status = r["state"].asString
            val sharing = status == "uploading" || status == "stalledUP" || status == "forcedUP"
            val paused = status == "stoppedUP"
            val request = stopRequestedAt
            val valid = when {
                stopped -> paused
                request != null -> paused || (sharing && now - request < TimeUnit.SECONDS.toNanos(15))
                else -> sharing || (paused && !seenSharing && now - checkNotNull(started) < TimeUnit.SECONDS.toNanos(15))
            }
            require(valid) { "做种任务状态与预期不符（$status），已停止客户端。" }
            if (request != null && paused) stopped = true
            if (sharing) seenSharing = true
            val raw = r["uploaded_session"].asLong; val rate = r["upspeed"].asLong; val peers = r["connections_count"].asInt
            require(raw >= 0 && rate >= 0 && peers >= 0)
            uploaded = Math.addExact(uploaded, if (raw >= previous) raw - previous else raw)
            previous = raw
            return SeedTraffic(uploaded, total, if (sharing) rate else 0, if (sharing) peers else 0, sharing)
        }
    }
}
