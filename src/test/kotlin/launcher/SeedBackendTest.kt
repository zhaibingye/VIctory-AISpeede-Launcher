package launcher

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CancellationException
import kotlin.test.Test

/** Tiny encrypted ZIP + v1 game with a pad crossing piece boundaries. No processes or sockets. */
class SeedBackendTest {
    private class Fixture(val dir: Path) {
        val state = dir.resolve("state"); val dest = Files.createDirectory(dir.resolve("dest")); val home = Files.createDirectories(state.resolve("torrent-install-v2"))
        val o = TorrentOwnership.open(home.resolve("${SeedInstall.key(dest)}.json"), dest, "ticket")
        val game = o.work.resolve("game"); val archive = o.work.resolve("archive"); val final = dest.resolve(SeedInstall.NAME); val exe = final.resolve(TorrentPayload.EXE)
        val one = "ABCDE".toByteArray(); val two = "old program".toByteArray(); val newExe = "overlay".toByteArray()
        val files = listOf(TorrentEntry(Path.of("pkg/data"), one.size.toLong()), TorrentEntry(Path.of("pkg/${TorrentPayload.EXE}"), two.size.toLong()))
        val torrent: ByteArray; val hash: String; val zipHash: String; val zip = archive.resolve(SeedInstall.ZIP); val zipEntry: TorrentEntry
        val samples = mutableListOf<SeedSample>(); var opens = 0; var closes = 0; var resumes = 0; var bad = ""
        val addedHashes = mutableListOf<String>(); val trackerHashes = mutableListOf<String>(); val starts = mutableListOf<Set<String>>(); val stops = mutableListOf<String>()
        val allParts = SeedPart.entries.toSet()
        val counters = mutableMapOf(SeedPart.GAME to listOf(15L, 2L), SeedPart.ARCHIVE to listOf(22L, 32L))
        val deletes = mutableListOf<String>()
        var onLayout: (String) -> Unit = {}
        var hideAfterConfirmation = false
        fun id(part: SeedPart) = if (part == SeedPart.GAME) hash else zipHash
        fun total(part: SeedPart) = if (part == SeedPart.GAME) 16L else zipEntry.size
        val linked get() = final.resolve("data")
        private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-1").digest(bytes)
        private fun metainfo(info: ByteArray) = "d8:announce4:none4:info".toByteArray() + info + "e".toByteArray()
        init {
            fun blob(s: String) = "${s.toByteArray().size}:$s"
            val bytes = one + ByteArray(3) + two
            val pieces = bytes.asList().chunked(4).flatMap { sha(it.toByteArray()).asIterable() }.toByteArray()
            val dict = "d5:filesl" + "d6:lengthi5e4:pathl4:dataee" + "d4:attr1:p6:lengthi3e4:pathl4:.pad1:3ee" +
                "d6:lengthi${two.size}e4:pathl${blob(TorrentPayload.EXE)}eee4:name3:pkg12:piece lengthi4e6:pieces${pieces.size}:"
            val info = dict.toByteArray() + pieces + "e".toByteArray(); torrent = metainfo(info); hash = HexFormat.of().formatHex(sha(info))
            Files.createFile(home.resolve("install.lock")); o.mkdir(o.job); o.mkdir(o.work); o.mkdir(archive)
            for ((i, f) in files.withIndex()) {
                val p = game.resolve(f.rel); o.mkdir(p.parent); Files.write(p, if (i == 0) one else two); o.created(p)
            }
            ZipFile(zip.toFile(), "thankyoucyberleek".toCharArray()).use { z ->
                z.addStream(newExe.inputStream(), ZipParameters().apply {
                    fileNameInZip = TorrentPayload.EXE; isEncryptFiles = true; encryptionMethod = EncryptionMethod.AES
                })
            }; o.created(zip)
            zipEntry = TorrentEntry(archive.relativize(zip), Files.size(zip))
            val zipInfo = "d6:lengthi${zipEntry.size}e4:name${blob(SeedInstall.ZIP)}12:piece lengthi4096e6:pieces20:".toByteArray() + sha(Files.readAllBytes(zip)) + 'e'.code.toByte()
            zipHash = HexFormat.of().formatHex(sha(zipInfo))
            val backup = o.job.resolve("profile/qBittorrent_Victory${o.id.replace("-", "")}/data/BT_backup"); o.mkdir(backup)
            for ((h, b) in listOf(hash to torrent, zipHash to metainfo(zipInfo))) Files.write(backup.resolve("$h.torrent"), b).also(o::created)
            val rel = TorrentPayload.assemble(o, game, files, zip, {}, {})
            SeedInstall.capture(o, rel, files, listOf(zipEntry), zipEntry, hash, zipHash, {}, {}); o.save()
            check(!backend().available(o.image.resolve(rel)) && SeedInstall.archivePath(state, o.image.resolve(rel)) == null)
        }
        fun publish() {
            o.sealed = true; o.save(); Files.move(o.image, final); o.forgetPublishedImage()
            check(!backend().available(exe)); SeedInstall.clean(o, hash, zipHash)
            check(SeedInstall.archivePath(state, exe) == zip && Files.notExists(o.job.resolve("profile")))
            check(Files.isSameFile(linked, game.resolve(files[0].rel)))
            check(Files.readAllBytes(exe).contentEquals(newExe) && Files.readAllBytes(game.resolve(files[1].rel)).contentEquals(two))
            check(backend().available(exe) && !SeedBackend(dir, state).available(exe))
        }
        fun backend() = SeedBackend(dir, state, hash, zipHash) { _, job, _, limit, _ ->
            check(job.parent == o.seedClient && limit == 7 && Files.list(job).use { !it.findAny().isPresent }); opens++
            object : TorrentSession {
                val added = mutableSetOf<String>(); val layouts = mutableSetOf<String>(); val trackers = mutableSetOf<String>()
                val started = mutableSetOf<String>(); var resumed = false; var ticks = 0
                val firstTick = mutableMapOf<String, Int>()
                // The POST succeeds immediately but the fake engine takes two snapshots to stop.
                val stopTicks = mutableMapOf<String, Int>()
                override fun addMetainfo(torrent: Path, params: Map<String,String>): String {
                    val h = if (torrent == o.seedMeta) hash else zipHash.also { check(torrent == o.archiveMeta) }
                    check(added.add(h) && h !in started && params == mapOf("savepath" to (if (h == hash) game else archive).toString(), "stopped" to "true", "seedMode" to "true",
                        "autoTMM" to "false", "useDownloadPath" to "false", "contentLayout" to "Original"))
                    addedHashes += h
                    val id = if (h == zipHash && bad == "added-id") hash else h
                    return """{"added_torrent_ids":["$id"],"success_count":1,"pending_count":0,"failure_count":0}"""
                }
                override fun call(action: String, params: Map<String,String>?): String = when {
                    action == "torrents/info" -> JsonArray().apply {
                        if (started.isNotEmpty()) check(++ticks <= 80) { "backend did not finish" }
                        // Unfiltered WebUI rows are not in submission order.
                        for (h in added.reversed()) {
                            val sinceStop = stopTicks[h]?.let { ticks - it }
                            if (sinceStop == 1 && bad == "vanish-before-ack") continue
                            if (sinceStop != null && sinceStop > 2 && hideAfterConfirmation) continue
                            val paused = h !in started || (sinceStop != null && sinceStop >= 2 && !(sinceStop > 2 && bad == "resurrect"))
                            add(JsonObject().apply {
                                val body = h == hash; val root = if (body) game else archive; val pieces = if (body) 5 else 1
                                addProperty("hash", h); addProperty("infohash_v1", if (!body && bad == "infohash") hash else h); addProperty("has_metadata", true)
                                addProperty("save_path", root.toString()); addProperty("download_path", ""); addProperty("root_path", if (body) game.resolve("pkg").toString() else "")
                                addProperty("content_path", if (body) game.resolve("pkg").toString() else if (bad == "path") exe.toString() else zip.toString()); addProperty("auto_tmm", false)
                                addProperty("amount_left", 0); addProperty("size", if (body) 19L else zipEntry.size); addProperty("total_size", if (body) 19L else zipEntry.size); addProperty("progress", 1.0); addProperty("pieces_num", pieces); addProperty("pieces_have", pieces)
                                addProperty("downloaded_session", 0); addProperty("uploaded", 9999999)
                                val raw = counters.getValue(if (body) SeedPart.GAME else SeedPart.ARCHIVE)
                                addProperty("uploaded_session", if (h !in started) 0L else raw[minOf(ticks - 1, stopTicks[h] ?: ticks).minus(firstTick.getValue(h)).coerceIn(0, raw.lastIndex)])
                                addProperty("upspeed", if (paused) 0 else if (body) 4 else 1); addProperty("connections_count", if (paused) 0 else if (body) 2 else 3)
                                addProperty("state", if (paused) "stoppedUP" else "stalledUP")
                            })
                        }
                    }.toString()
                    action.startsWith("torrents/files?hash=") -> JsonArray().apply {
                        val h = action.substringAfter('='); check(h in added && h !in started); layouts += h; onLayout(h)
                        for ((i, file) in (if (h == hash) files else listOf(zipEntry)).withIndex()) add(JsonObject().apply {
                            addProperty("index", i); addProperty("name", if (h == zipHash && bad == "layout") "other.zip" else file.rel.toString().replace('\\', '/'))
                            addProperty("size", file.size); addProperty("progress", 1.0); addProperty("priority", 1)
                        })
                    }.toString()
                    action == "torrents/addTrackers" -> { val h = params!!.getValue("hash"); check(h in layouts && trackers.add(h) && h !in started && params["urls"]!!.isNotEmpty()); trackerHashes += h; "" }
                    action == "torrents/start" -> {
                        val ids = params!!.getValue("hashes").split('|'); check(resumed && ids.isNotEmpty() && ids.all { it in added && it in trackers })
                        for (h in ids) {
                            check(started.add(h) || (stopTicks[h]?.let { ticks - it >= 2 } == true))
                            firstTick.putIfAbsent(h, ticks); stopTicks.remove(h)
                        }
                        starts += ids.toSet(); ""
                    }
                    action == "torrents/stop" -> {
                        val h = params!!.getValue("hashes"); check(resumed && params.size == 1 && h in added && stopTicks.put(h, ticks) == null)
                        stops += h; ""
                    }
                    action == "torrents/delete" -> {
                        val h = params!!.getValue("hashes")
                        check(params == mapOf("hashes" to h, "deleteFiles" to "false") && h in added &&
                            (h !in started || (stopTicks[h]?.let { ticks - it >= 2 } == true)))
                        added.remove(h); started.remove(h); trackers.remove(h); layouts.remove(h); firstTick.remove(h); stopTicks.remove(h)
                        deletes += h; ""
                    }
                    action == "transfer/resumeSession" -> { check(started.isEmpty() && !resumed); resumed = true; resumes++; "" }
                    else -> error("Unexpected WebUI action: $action")
                }
                override fun close() {
                    for (p in listOf(linked, zip, o.seedMeta, o.archiveMeta)) check(runCatching { Files.writeString(p, "corrupt") }.isFailure)
                    closes++
                }
            }
        }
        fun run(selected: Set<SeedPart> = allParts) = backend().run(exe, 7, {}, { SeedDemand(selected) }, {})
        fun runOnce(ticks: Int = 1, selected: Set<SeedPart> = allParts) {
            val stop = CancellationException("synthetic stop"); var count = 0
            val failure = runCatching { backend().run(exe, 7, {}, { SeedDemand(selected) }) {
                samples += it; if (it.streams.values.any { t -> t.seeding } && ++count >= ticks) throw stop
            } }.exceptionOrNull()
            check(failure === stop) { failure?.stackTraceToString() ?: "Did not stop" }
        }
    }
    private fun fixture(body: Fixture.() -> Unit) {
        val root = Files.createTempDirectory("seed-data-test-")
        try { Fixture(root).body() } finally { root.toFile().deleteRecursively() }
    }

    @Test fun originalPairGuardedAndMeteredOncePerSnapshotAcrossFreshSessions() = fixture {
        publish(); counters[SeedPart.GAME] = listOf(15, 2, 5); counters[SeedPart.ARCHIVE] = listOf(22, 32, 3)
        runOnce(3); runOnce()
        val live = samples.filter { s -> s.streams.values.any { it.seeding } }
        check(live.map { it.streams.getValue(SeedPart.GAME).uploaded } == listOf(15L, 17L, 20L, 15L))
        check(live.map { it.streams.getValue(SeedPart.ARCHIVE).uploaded } == listOf(22L, 32L, 35L, 22L))
        check(samples.last().streams == mapOf(SeedPart.GAME to SeedTraffic(15L, 16L, 4, 2, true),
            SeedPart.ARCHIVE to SeedTraffic(22L, zipEntry.size, 1, 3, true)))
        check(opens == 2 && closes == 2 && resumes == 2 && Files.notExists(o.seedClient))
        check(runCatching { o.remove { it == zip } }.isFailure && SeedInstall.archivePath(state, exe) == zip)
    }

    @Test fun eitherGoalStopsOnlyItsHashWhileItsSiblingKeepsSeedingAndCounting() {
        for (fast in SeedPart.entries) fixture {
            publish(); hideAfterConfirmation = true
            val slow = (allParts - fast).single(); check(total(SeedPart.GAME) != total(SeedPart.ARCHIVE))
            val goals = mapOf(SeedPart.GAME to total(SeedPart.GAME) * 2, SeedPart.ARCHIVE to total(SeedPart.ARCHIVE) * 3)
            val threshold = goals.getValue(fast)
            counters[fast] = listOf(threshold, threshold + 1) // one last byte in flight while stopping
            counters[slow] = listOf(3, 5, 7, goals.getValue(slow))
            var unfinished = allParts
            backend().run(exe, 7, {}, { SeedDemand(unfinished) }) { s ->
                samples += s
                unfinished = unfinished.filterTo(mutableSetOf()) { part -> (s.streams[part]?.uploaded ?: 0) < goals.getValue(part) }
            }
            check(opens == 1 && resumes == 1 && closes == 1 && starts == listOf(setOf(hash, zipHash)))
            check(stops == listOf(id(fast), id(slow)))
            val live = samples.dropWhile { it.streams[slow]?.seeding != true }
            check(live.map { it.streams.getValue(slow).uploaded }.take(4) == counters.getValue(slow))
            check(live.map { it.streams.getValue(fast).seeding }.take(4) == listOf(true, true, false, false))
            val retired = SeedTraffic(threshold + 1, total(fast), 0, 0, false)
            check(live.drop(2).all { it.streams[fast] == retired }) // stopped row disappears, bytes are retained
            check(live.size == 4 && live.all { it.streams.getValue(slow).seeding }) // closes upon final goal
            check(Files.exists(exe) && Files.exists(zip))
        }
    }

    @Test fun restartNeverSubmitsOrAnnouncesTheAlreadySatisfiedHash() {
        for (done in SeedPart.entries) fixture {
            publish(); val pending = allParts - done; var unfinished = allParts
            val shutdown = CancellationException("exit after first goal")
            val result = runCatching {
                backend().run(exe, 7, {}, { SeedDemand(unfinished) }) { s ->
                    val t = s.streams[done]
                    if (t?.seeding == true) unfinished = pending
                    else if (unfinished == pending) throw shutdown // got stop confirmation
                }
            }
            check(result.exceptionOrNull() === shutdown && stops == listOf(id(done)))
            runOnce(selected = unfinished)
            val pendingId = id(pending.single())
            check(addedHashes == listOf(hash, zipHash, pendingId) && trackerHashes == addedHashes)
            check(starts == listOf(setOf(hash, zipHash), setOf(pendingId)) && opens == 2 && resumes == 2 && closes == 2)
            // Both local sizes were verified; only the pending stream has an online sample.
            check(samples.any { it.streams[done] == SeedTraffic(0, total(done), 0, 0, false) })
            check(samples.last().streams.keys == pending)
            run(emptySet()); check(opens == 2)
        }
    }

    @Test fun hotAddPauseResumeRemoveAndReAddNeverRestartTheOtherHash() {
        for (target in SeedPart.entries) fixture {
            publish(); val sibling = (allParts - target).single()
            val archiveBytes = Files.readAllBytes(zip); val done = CancellationException("test complete")
            var wanted = SeedDemand(setOf(sibling), setOf(target)); var stage = 0
            val control = object : SeedControl {
                override fun demand() = wanted
                override fun observed(part: SeedPart, intent: SeedIntent) {
                    if (part == target && stage == 4 && intent == SeedIntent.REMOVE) {
                        check(deletes == listOf(id(target))) // absence, not just a stop acknowledgement
                        wanted = SeedDemand(allParts); stage++
                    }
                }
            }
            val result = runCatching { backend().run(exe, 7, {}, control) { s ->
                if (stage > 0) check(s.streams[sibling]?.seeding == true)
                val row = s.streams[target]
                when (stage) {
                    0 -> if (s.streams[sibling]?.seeding == true) { wanted = SeedDemand(allParts); stage++ }
                    1 -> if (row?.seeding == true) { wanted = SeedDemand(setOf(sibling)); stage++ }
                    2 -> if (row?.seeding == false) { wanted = SeedDemand(allParts); stage++ }
                    3 -> if (row?.seeding == true) { wanted = SeedDemand(setOf(sibling), setOf(target)); stage++ }
                    5 -> if (row?.seeding == true) throw done
                }
            } }
            check(result.exceptionOrNull() === done) { result.exceptionOrNull()?.stackTraceToString().orEmpty() }
            check(starts == listOf(setOf(id(sibling)), setOf(id(target)), setOf(id(target)), setOf(id(target))))
            check(stops == listOf(id(target), id(target)) && addedHashes == listOf(id(sibling), id(target), id(target)) && trackerHashes == addedHashes)
            check(opens == 1 && resumes == 1 && closes == 1 && Files.notExists(o.seedClient))
            check(Files.readAllBytes(zip).contentEquals(archiveBytes) && Files.readAllBytes(exe).contentEquals(newExe) && Files.readAllBytes(linked).contentEquals(one))
        }
    }

    @Test fun revocationDuringLayoutVerificationNeverAnnouncesOrStartsRevokedHash() = fixture {
        publish(); var wanted = SeedDemand(allParts); val exit = CancellationException("done")
        onLayout = { if (it == hash) wanted = SeedDemand(setOf(SeedPart.ARCHIVE), setOf(SeedPart.GAME)) }
        val result = runCatching { backend().run(exe, 7, {}, { wanted }) { s -> if (s.streams[SeedPart.ARCHIVE]?.seeding == true) throw exit } }
        check(result.exceptionOrNull() === exit && trackerHashes == listOf(zipHash) && starts == listOf(setOf(zipHash)))
        check(deletes == listOf(hash) && Files.exists(linked) && Files.exists(zip))
    }

    @Test fun stopMustBeConfirmedAndAConfirmedHashCannotResume() = fixture {
        publish()
        for (fault in listOf("vanish-before-ack", "resurrect")) {
            bad = fault; var unfinished = allParts
            val failure = runCatching { backend().run(exe, 7, {}, { SeedDemand(unfinished) }) {
                if (it.streams[SeedPart.GAME]?.seeding == true) unfinished = setOf(SeedPart.ARCHIVE)
            } }.exceptionOrNull()
            check(failure is IllegalArgumentException && closes == opens)
        }
        check(stops == listOf(hash, hash) && starts.size == 2 && resumes == 2)
    }

    @Test fun orphanFrameCannotBeResumedOrReclaimed() = fixture {
        publish()
        val stale = o.seedClient.resolve(java.util.UUID.randomUUID().toString()); o.mkdir(stale); o.save()
        val unknown = Files.createDirectory(stale.resolve("profile")).resolve("unknown.fastresume"); Files.writeString(unknown, "preserve")
        runOnce(); check(Files.readString(unknown) == "preserve" && resumes == 1 && closes == 1)
    }

    @Test fun refuseBadSecondAddIdentityPathAndLayoutBeforeAnyResume() = fixture {
        publish()
        for (fault in listOf("added-id", "infohash", "path", "layout")) {
            bad = fault; check(runCatching { run() }.isFailure && resumes == 0)
        }
        check(opens == 4 && closes == 4 && Files.exists(exe) && Files.exists(zip))
    }

    @Test fun modifiedRetainedArchiveDescriptorWithSameSizeTimeNeverStartsClient() = fixture {
        publish(); val time = Files.getLastModifiedTime(o.archiveMeta)
        val bytes = Files.readAllBytes(o.archiveMeta); bytes[bytes.size - 3]++
        Files.write(o.archiveMeta, bytes); Files.setLastModifiedTime(o.archiveMeta, time)
        check(runCatching { run(setOf(SeedPart.GAME)) }.exceptionOrNull()?.message?.contains("infohash") == true && opens == 0)
        check(SeedInstall.archivePath(state, exe) == zip)
    }

    @Test fun modifiedZipWithSameSizeTimeOrMissingZipNeverStartsClient() = fixture {
        publish(); val time = Files.getLastModifiedTime(zip); val bytes = Files.readAllBytes(zip); bytes[0]++
        Files.write(zip, bytes); Files.setLastModifiedTime(zip, time)
        check(runCatching { run(setOf(SeedPart.GAME)) }.exceptionOrNull()?.message?.contains("分片") == true && opens == 0)
        Files.delete(zip); check(SeedInstall.archivePath(state, exe) == null && !backend().available(exe))
        check(runCatching { run(setOf(SeedPart.GAME)) }.isFailure && opens == 0 && Files.exists(exe))
    }

    @Test fun rejectUnavailableLegacyAndCancelledPreflight() = fixture {
        publish()
        o.prepared = false; o.save(); check(!backend().available(exe) && SeedInstall.archivePath(state, exe) == zip); o.prepared = true; o.save()
        var stop = false
        check(runCatching { backend().run(exe, 7, { if (stop) throw CancellationException() }, { SeedDemand(allParts) }) { stop = true } }
            .exceptionOrNull() is CancellationException && opens == 0)
        Files.delete(linked); check(Files.exists(game.resolve(files[0].rel)))
        check(runCatching { run() }.isFailure && opens == 0)
        val legacy = JsonParser.parseString(Files.readString(o.seedManifest)).asJsonObject.apply { addProperty("version", 1) }
        Files.writeString(o.seedManifest, legacy.toString()); o.created(o.seedManifest); o.save()
        check(!backend().available(exe) && SeedInstall.archivePath(state, exe) == null)
        SeedInstall.clean(o, hash, zipHash); check(Files.exists(exe) && Files.exists(zip))
    }

    @Test fun refuseBadGamePiecesAndUntrustedMetainfo() = fixture {
        publish()
        check(runCatching { SeedMetadata.parse(torrent, zipHash) }.isFailure)
        val m = SeedMetadata.parse(torrent, hash); check(m.layout == files && m.count == 5 && "announce" !in m.torrent.decodeToString())
        val external = Files.write(dir.resolve("foreign.torrent"), torrent); check(runCatching { SeedMetadata.readLocal(external, hash) }.isFailure)
        val time = Files.getLastModifiedTime(linked); Files.write(linked, "ABCDF".toByteArray()); Files.setLastModifiedTime(linked, time)
        check(runCatching { run(setOf(SeedPart.ARCHIVE)) }.exceptionOrNull()?.message?.contains("分片") == true && opens == 0)
        Files.writeString(final.resolve(TorrentPayload.RECEIPT), "wrong"); check(!backend().available(exe) && SeedInstall.archivePath(state, exe) == null)
    }
}
