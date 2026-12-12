package launcher

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test

/** Scripted WebUI only: no native process, sockets, magnet handler, tracker, peer, or executable launch. */
class TorrentTransferTest {
    private val paths = listOf("game/data.bin", "early_xmas.zip")
    private val folders = listOf("game", "archive")
    private val game = ByteArray(199) { it.toByte() }
    private val exe = "inert synthetic text fixture".toByteArray()

    private inner class Fixture(val root: Path, val retain: Boolean) {
        private fun sha1(data: ByteArray) = java.security.MessageDigest.getInstance("SHA-1").digest(data)
        val info = "d5:filesld6:lengthi199e4:pathl8:data.bineee4:name4:game12:piece lengthi256e6:pieces20:".toByteArray() + sha1(game) + byteArrayOf('e'.code.toByte())
        val hashes: List<String>; val zipInfo: ByteArray
        var missingArchiveMeta = false
        val dest = root.resolve("install")
        private val state = root.resolve("state")
        val record = state.resolve("torrent-install-v2/${SeedInstall.key(dest)}.json")
        val id get() = work.fileName.toString().removePrefix(".victory-download-")
        val zip: ByteArray
        var profile: Path? = null
        lateinit var work: Path
        var closes = 0
        var starts = 0
        var preMetadata = false
        var brokenPieces = false
        var partial = true
        var added = 0
        var expectedHashes = 2
        var leaveLocks = false
        val lockText = "2147483646\nqbittorrent\nfixture\nfixture-machine\n\n"
        fun dataLock(job: Path = checkNotNull(profile)) = qtSettingsLocks(job, id).single { it.fileName.toString() == "qBittorrent-data.ini.lock" }
        fun useOldLayout(): Path {
            val old = torrentJobPath(record, id, false)
            Files.move(checkNotNull(profile), old); profile = old
            val legacy = JsonParser.parseString(TorrentFiles.read(record)).asJsonObject.apply { addProperty("version", 1) }
            TorrentFiles.save(record, legacy.toString())
            return old
        }
        init {
            val path = root.resolve("fixture.zip")
            ZipFile(path.toFile(), "thankyoucyberleek".toCharArray()).use { z ->
                z.addStream(exe.inputStream(), ZipParameters().apply {
                    fileNameInZip = TorrentPayload.EXE; isEncryptFiles = true; encryptionMethod = EncryptionMethod.AES
                })
            }
            zip = Files.readAllBytes(path)
            zipInfo = "d6:lengthi${zip.size}e4:name14:early_xmas.zip12:piece lengthi4096e6:pieces20:".toByteArray() + sha1(zip) + 'e'.code.toByte()
            hashes = if (retain) listOf(info, zipInfo).map { java.util.HexFormat.of().formatHex(sha1(it)) } else listOf(SeedInstall.HASH, SeedInstall.ARCHIVE_HASH)
        }
        val torrents = Torrents(root.resolve("no-tools"), state, hashes.first(), hashes.last()) { _, job, id, _ ->
            starts++; work = dest.resolve(".victory-download-$id"); profile = job
            check(qtSettingsLocks(job, id).all { Files.notExists(it) }) { "a settings lock was handed back to Qt" }
            Files.createDirectories(dataLock(job).parent)
            val backup = Files.createDirectories(job.resolve("profile/qBittorrent_Victory${id.replace("-", "")}/data/BT_backup"))
            val present = hashes.filter { Files.exists(backup.resolve("$it.fastresume")) }.toMutableSet()
            val ready = present.filter { Files.readString(backup.resolve("$it.fastresume")) == "ready" }.toSet()
            Files.writeString(job.resolve("control.json"), "{\"pid\":2147483646,\"started\":\"synthetic\"}")
            object : TorrentSession {
                var resumed = false
                val started = mutableSetOf<String>()
                fun target(i: Int) = work.resolve(folders[i]).resolve(paths[i])
                fun content(i: Int) = if (i == 0) game else zip
                override fun call(action: String, params: Map<String,String>?): String {
                    when {
                        action == "torrents/add" -> {
                            val hash = hashes.single { it in params!!.getValue("urls") }
                            check(present.add(hash)); added++
                            return "{\"added_torrent_ids\":[\"$hash\"],\"success_count\":1,\"pending_count\":0,\"failure_count\":0}"
                        }
                        action == "transfer/resumeSession" -> { check(present.size == expectedHashes); resumed = true }
                        action == "transfer/pauseSession" -> resumed = false
                        action == "torrents/info" -> return JsonArray().apply {
                            for ((i,h) in hashes.withIndex()) if (h in present) add(JsonObject().apply {
                                addProperty("hash", h); addProperty("infohash_v1", h); addProperty("save_path", work.resolve(folders[i]).toString())
                                addProperty("has_metadata", h in ready || resumed && !preMetadata)
                                val stopped = h in ready || h in started && !partial
                                val size = content(i).size
                                addProperty("state", when { h in ready -> "stoppedUP"; !resumed || preMetadata -> "metaDL"; h !in started -> "stoppedDL"; stopped -> "stoppedUP"; else -> "downloading" })
                                addProperty("size", size); addProperty("progress", if (stopped) 1.0 else 0.0)
                                addProperty("completed", if (stopped) size else 5+i); addProperty("amount_left", if (stopped) 0 else size-5-i)
                                addProperty("dlspeed", 100+i); addProperty("eta", 8+i)
                                val pieces = if (retain) 1 else 3
                                addProperty("pieces_num", pieces); addProperty("pieces_have", if (i == 1 && brokenPieces) pieces - 1 else pieces)
                            })
                        }.toString()
                        action.startsWith("torrents/files?hash=") -> {
                            val i = hashes.indexOf(action.substringAfter('=')); check(i >= 0)
                            return """[{"name":"${paths[i]}","size":${content(i).size},"priority":1,"progress":1.0}]"""
                        }
                        action == "torrents/start" -> {
                            val h = params!!.getValue("hashes"); val i = hashes.indexOf(h); check(resumed && started.add(h))
                            val t = target(i); Files.createDirectories(t.parent)
                            Files.write(t, if (partial) content(i).copyOf(5+i) else content(i))
                            Files.writeString(work.resolve(folders[i]).resolve(".$h.parts"), "owned")
                        }
                        action != "torrents/addTrackers" -> error("Unexpected API call: $action")
                    }
                    return ""
                }
                override fun close() {
                    closes++
                    if (leaveLocks) for (lock in qtSettingsLocks(job, id)) Files.writeString(lock, lockText)
                    present.forEach { Files.writeString(backup.resolve("$it.fastresume"), if (it in ready || it in started && !partial) "ready" else "synthetic") }
                    if (retain) for ((i, meta) in listOf(info, zipInfo).withIndex()) if (hashes[i] in present && (i == 0 || !missingArchiveMeta))
                        Files.write(backup.resolve("${hashes[i]}.torrent"), "d4:info".toByteArray() + meta + 'e'.code.toByte())
                }
            }
        }
    }
    private fun fixture(retain: Boolean = false, test: Fixture.() -> Unit) {
        val root = Files.createTempDirectory("qbit-transfer-test-")
        try { Fixture(root, retain).test() } finally { root.toFile().deleteRecursively() }
    }
    private fun pause(job: ManagedTransfer, predicate: (TransferMeter) -> Boolean) {
        lateinit var control: TransferControl
        control = TransferControl({ if (predicate(it)) check(control.request(TransferStop.PAUSE)) })
        check(runCatching { job.run(control) {} }.exceptionOrNull() is TransferInterrupted)
    }

    @Test fun eachItemDownloadsAloneThenOnlyTheMissingHashIsAdded() {
        for (first in SeedPart.entries) fixture(retain = true) {
            partial = false
            expectedHashes = 1
            val job = torrents.transfer(dest, setOf(first))
            val stored = job.run(TransferControl({})) {}
            val other = SeedPart.entries.single { it != first }
            check(added == 1 && job.partStates().getValue(other).omitted)
            check(Files.notExists(work.resolve(folders[other.ordinal])))
            if (first == SeedPart.GAME) check(Files.readAllBytes(stored.resolve("data.bin")).contentEquals(game))
            else check(Files.readAllBytes(stored).contentEquals(zip))
            expectedHashes = 2
            val result = torrents.transfer(dest, setOf(other)).run(TransferControl({})) {}
            check(added == 2 && Files.readAllBytes(result).contentEquals(exe))
            check(Files.readAllBytes(result.resolveSibling("data.bin")).contentEquals(game))
            check(SeedInstall.archivePath(root.resolve("state"), result) == work.resolve("archive/early_xmas.zip"))
        }
    }

    @Test fun addingTheOtherPartToALiveSingleDownloadUsesOneSession() = fixture {
        partial = false
        expectedHashes = 1
        val job = torrents.transfer(dest, setOf(SeedPart.GAME))
        var requested = false
        val result = job.run(TransferControl({ meter ->
            if (!requested && meter.detail.contains("stoppedDL")) {
                check(job.requestPart(SeedPart.ARCHIVE, PartAction.ADD))
                requested = true
            }
        })) {}
        check(requested && starts == 1 && added == 2 && Files.readAllBytes(result).contentEquals(exe))
    }

    @Test fun programOnlyExtractsIntoSelectedGameAndKeepsZipAndPreviousExe() = fixture {
        partial = false
        expectedHashes = 1
        val dir = Files.createDirectory(root.resolve("我的 游戏"))
        val user = Files.writeString(dir.resolve("user.txt"), "personal")
        Files.writeString(dir.resolve(GAME), "old program")
        val job = torrents.transfer(dest, setOf(SeedPart.ARCHIVE), dir)
        val result = job.run(TransferControl({})) {}
        check(added == 1 && result == dir.resolve(GAME))
        check(torrents.retainedZip == work.resolve("archive/early_xmas.zip"))
        check(Files.readAllBytes(result).contentEquals(exe))
        check(Files.readString(user) == "personal" && Files.readString(dir.resolve("$GAME.$id.bak")) == "old program")
        check(Files.readAllBytes(work.resolve("archive/early_xmas.zip")).contentEquals(zip))
        check(Files.notExists(dir.resolve(TorrentPayload.RECEIPT)))
    }

    @Test fun pairedLiveMetricsPauseResumeAndCommit() = fixture {
        val job = torrents.transfer(dest)
        val meters = mutableListOf<TransferMeter>()
        pause(job) { if (it.detail.startsWith("downloading · ")) meters += it; meters.size == 2 }
        check(meters.map { it.name } == listOf("游戏本体", "运行程序压缩包"))
        check(meters.map { it.detail.substringAfter(" · ") } == listOf(SeedInstall.NAME, "early_xmas.zip"))
        check(meters.map { it.done } == listOf(5L, 6L) && meters.map { it.total } == listOf(game.size.toLong(), zip.size.toLong()))
        check(meters.map { it.bytesPerSecond } == listOf(100L,101L) && meters.map { it.etaSeconds } == listOf(8L,9L))
        check(closes == 1 && added == 2)
        partial = false; brokenPieces = true
        check(runCatching { job.run(TransferControl({})) {} }.exceptionOrNull()?.message?.contains("pieces") == true)
        check(Files.notExists(work.resolve("image")) && closes == 2 && added == 2)
        brokenPieces = false
        pause(job) { meter ->
            (meter.phase == "组装").also { assembling -> if (assembling) for (part in SeedPart.entries) {
                check(job.partStates().getValue(part).actions.isEmpty() && !job.requestPart(part, PartAction.PURGE))
            } }
        }
        check(Files.exists(work.resolve("image")) && closes == 3)
        lateinit var control: TransferControl
        var commits = 0
        control = TransferControl({}) { commits++; check(!control.request(TransferStop.PURGE)) }
        val logs = mutableListOf<String>(); val result = job.run(control, logs::add)
        check(commits == 1 && Files.readAllBytes(result).contentEquals(exe) && Files.readAllBytes(result.parent.resolve("data.bin")).contentEquals(game))
        val retained = work.resolve("archive/early_xmas.zip")
        check(SeedInstall.archivePath(root.resolve("state"), result) == retained && logs.any { it.contains(retained.toString()) })
        check(Files.notExists(profile!!.resolve("profile")) && closes == 4 && added == 2)
        check(SeedPart.entries.none { job.requestPart(it, PartAction.PURGE) })
        job.cancel(true) {}; check(Files.readAllBytes(result).contentEquals(exe) && Files.readAllBytes(retained).contentEquals(zip))
    }

    @Test fun managedPairRetainsBothOriginalsAndPostCommitPurgeCannotDeleteEither() = fixture(retain = true) {
        partial = false; val job = torrents.transfer(dest)
        val result = job.run(TransferControl({})) {}; val gameHash = hashes.first()
        val backend = SeedBackend(root.resolve("no-tools"), root.resolve("state"), gameHash, hashes.last()) { _,_,_,_,_ -> error("no client") }
        check(backend.available(result) && Files.isSameFile(work.resolve("game/game/data.bin"), result.parent.resolve("data.bin")))
        val retained = work.resolve("archive/early_xmas.zip")
        check(SeedInstall.archivePath(root.resolve("state"), result) == retained && Files.readAllBytes(retained).contentEquals(zip))
        check(Files.notExists(work.resolve("game/.$gameHash.parts")) && Files.notExists(work.resolve("archive/.${hashes.last()}.parts")) && Files.notExists(profile!!.resolve("profile")))
        check(listOf("game.torrent", "archive.torrent").all { Files.exists(profile!!.resolve(it)) } && starts == 1 && added == 2 && closes == 1)
        job.cancel(true) {}; check(backend.available(result) && Files.exists(retained))
        check(Files.readAllBytes(result.parent.resolve("data.bin")).contentEquals(game) && Files.readAllBytes(result).contentEquals(exe))
    }

    @Test fun missingSecondMetadataInstallsAndRetainsZipWithoutArmingEitherTorrent() = fixture(retain = true) {
        partial = false; missingArchiveMeta = true
        val job = torrents.transfer(dest); val logs = mutableListOf<String>(); val result = job.run(TransferControl({}), logs::add)
        val state = root.resolve("state"); val retained = work.resolve("archive/early_xmas.zip")
        check(SeedInstall.archivePath(state, result) == retained && logs.any { retained.toString() in it })
        val backend = SeedBackend(root, state, hashes.first(), hashes.last()) { _,_,_,_,_ -> error("unexpected open") }
        check(!backend.available(result) && Files.readAllBytes(retained).contentEquals(zip))
        job.cancel(false) {}; job.cancel(true) {}; check(Files.exists(retained) && Files.exists(result))
        check(Files.notExists(profile!!.resolve("game.torrent")) && Files.notExists(profile!!.resolve("profile")))
        check(folders.zip(hashes).all { (folder, h) -> Files.notExists(work.resolve(folder).resolve(".$h.parts")) })
    }

    @Test fun reinstallAfterMoveAllocatesFreshGenerationOnly() = fixture {
        partial = false
        val first = torrents.transfer(dest).run(TransferControl({})) {}
        val oldWork = work; val moved = root.resolve("moved-game"); Files.move(first.parent, moved)
        Files.writeString(moved.resolve("data.bin"), "user change")
        val second = torrents.transfer(dest).run(TransferControl({})) {}
        check(work != oldWork && starts == 2 && added == 4 && Files.exists(second))
        check(Files.readString(moved.resolve("data.bin")) == "user change" && Files.readAllBytes(oldWork.resolve("archive/early_xmas.zip")).contentEquals(zip))
    }

    @Test fun ownedQtLocksDoNotBlockResumeOrPurge() = fixture {
        leaveLocks = true; val job = torrents.transfer(dest)
        repeat(2) {
            pause(job) { it.detail.startsWith("downloading · ") }
            check(profile == torrentJobPath(record, id, true) && Files.exists(dataLock()))
        }
        check(added == 2 && starts == 2 && closes == 2)
        job.cancel(true) {}
        check(Files.notExists(work) && Files.notExists(profile!!) && Files.notExists(record))
    }

    @Test fun legacyQtLockIsPreservedAndResumeUsesTheSamePayloadAndFastresume() = fixture {
        val job = torrents.transfer(dest)
        pause(job) { it.detail.startsWith("downloading · ") }
        val oldWork = work; val oldJob = useOldLayout(); val lock = Files.writeString(dataLock(), lockText)
        partial = false
        val result = job.run(TransferControl({})) {}
        check(Files.exists(result) && work == oldWork && starts == 2 && added == 2)
        check(profile == torrentJobPath(record, id, true) && Files.notExists(oldJob) && Files.notExists(lock))
        val saved = Files.list(record.parent).use { it.filter { p -> p.fileName.toString().startsWith("preserved-qt-") }.toList() }.single()
        check(Files.readString(saved) == lockText)
    }

    @Test fun interruptedProfileRenameRecoversUsingTheRecordedDirectoryIdentity() = fixture {
        val job = torrents.transfer(dest)
        pause(job) { it.detail.startsWith("downloading · ") }
        val oldJob = useOldLayout(); val short = torrentJobPath(record, id, true)
        Files.createDirectory(short)
        check(runCatching { job.run(TransferControl({})) {} }.isFailure && starts == 1)
        Files.delete(short); Files.move(oldJob, short) // interruption after rename, before ledger save
        pause(job) { it.detail.startsWith("downloading · ") }
        check(profile == short && starts == 2 && added == 2)
        check(JsonParser.parseString(TorrentFiles.read(record)).asJsonObject["version"].asInt == 2)
    }

    @Test fun legacyPairCleanupWorksEvenAfterControlRecordWasRemoved() = fixture {
        val job = torrents.transfer(dest)
        pause(job) { it.detail.startsWith("downloading · ") }
        val oldJob = useOldLayout(); Files.writeString(dataLock(), lockText)
        Files.delete(oldJob.resolve("control.json"))
        for (part in SeedPart.entries) check(job.requestPart(part, PartAction.PURGE))
        check(runCatching { job.run(TransferControl({})) {} }.exceptionOrNull() is PairRemoved)
        check(starts == 1 && Files.notExists(record) && Files.notExists(oldJob) && Files.notExists(work))
        val saved = Files.list(record.parent).use { it.filter { p -> p.fileName.toString().startsWith("preserved-qt-") }.toList() }.single()
        check(Files.readString(saved) == lockText)
    }

    @Test fun aForeignFileAtTheLegacyLockPathIsNotMovedOrDeleted() = fixture {
        val job = torrents.transfer(dest)
        pause(job) { it.detail.startsWith("downloading · ") }
        useOldLayout(); val foreign = Files.writeString(dataLock(), "not a Qt lock")
        val error = runCatching { job.run(TransferControl({})) {} }.exceptionOrNull()
        check(error?.message?.contains("暂存文件与任务记录不符") == true && starts == 1)
        check(runCatching { job.cancel(true) {} }.isFailure && Files.readString(foreign) == "not a Qt lock")
    }

    @Test fun keepDropsBothRecordsPurgeWorksBeforeMetadata() = fixture {
        val first = torrents.transfer(dest)
        pause(first) { it.detail.startsWith("downloading · ") }; first.cancel(false) {}
        check(Files.notExists(profile!!) && Files.size(work.resolve("game/game/data.bin")) == 5L && Files.size(work.resolve("archive/early_xmas.zip")) == 6L)
        preMetadata = true
        val next = torrents.transfer(dest)
        pause(next) { it.detail.startsWith("metaDL · ") }
        check(runCatching { first.cancel(true) {} }.isFailure && added == 4 && closes == 2)
        next.cancel(true) {}; check(Files.notExists(work) && Files.notExists(profile!!))
        check(Files.list(root.resolve("state/torrent-install-v2")).use { it.toList().map { p -> p.fileName.toString() } } == listOf("install.lock"))
    }

    @Test fun coldMetadataCancelAndReplacedJunction() {
        fixture {
            preMetadata = true; val job = torrents.transfer(dest)
            pause(job) { it.detail.startsWith("metaDL · ") && it.done == null && it.total == null && it.etaSeconds == null }
            job.cancel(true) {}; check(Files.notExists(work) && Files.notExists(profile!!) && closes == 1)
        }
        fixture {
            val job = torrents.transfer(dest); pause(job) { it.detail.startsWith("downloading · ") }
            val archive = work.resolve("archive")
            val outside = Files.createDirectory(root.resolve("unrelated"))
            val sentinel = outside.resolve("early_xmas.zip"); Files.writeString(sentinel, "not owned")
            Files.move(archive, root.resolve("moved-away"))
            val link = ProcessBuilder("cmd", "/d", "/c", "mklink", "/J", archive.toString(), outside.toString()).start()
            check(link.waitFor() == 0)
            try {
                check(runCatching { job.run(TransferControl({})) {} }.isFailure && starts == 1)
                check(runCatching { job.cancel(true) {} }.isFailure)
                check(Files.readString(sentinel) == "not owned" && Files.notExists(profile!!))
            } finally { Files.delete(archive) } // unlink the fixture junction, never visit its target
        }
    }

    @Test fun purgeDoesNotRemoveModifiedFilesOrUnknownSiblings() = fixture {
        val job = torrents.transfer(dest)
        pause(job) { it.detail.startsWith("downloading · ") }
        val foreign = work.resolve("archive/user.txt"); Files.writeString(foreign, "preserve")
        val modified = work.resolve("game/game/data.bin"); Files.writeString(modified, "user replacement")
        val other = work.resolveSibling("another-task"); Files.writeString(other, "preserve other job")
        check(runCatching { job.run(TransferControl({})) {} }.isFailure && starts == 1)
        check(runCatching { job.cancel(true) {} }.isFailure)
        check(Files.readString(foreign) == "preserve" && Files.readString(modified) == "user replacement" && Files.exists(other))
        check(Files.notExists(profile!!) && Files.notExists(work.resolve("archive/early_xmas.zip")))
    }
}
