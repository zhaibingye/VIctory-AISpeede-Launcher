// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import kotlin.test.Test
import kotlin.test.assertIs

/** A local, initially session-paused WebUI double. No peers, actual torrents, or native clients.
 * Commands are deliberately acknowledged on later polls. A stopped pre-metadata magnet stays
 * stopped until *its own* start; restarting the session alone does not restart a stopped hash. */
class TorrentPartsTest {
    private class Row(var metadata: Boolean = false, var state: String = "metaDL", var deletes: Int = -1)
    private class Fake(val root: Path) {
        val dest = root.resolve("dest")
        val hashes = mapOf(SeedPart.GAME to SeedInstall.HASH, SeedPart.ARCHIVE to SeedInstall.ARCHIVE_HASH)
        val folders = mapOf(SeedPart.GAME to "game", SeedPart.ARCHIVE to "archive")
        lateinit var work: Path
        lateinit var backup: Path
        var polls = 0; var opens = 0; var closes = 0; var resumed = false
        val hold = mutableSetOf<SeedPart>(); val finish = mutableSetOf<SeedPart>(); val failStart = mutableSetOf<SeedPart>()
        val rows = mutableMapOf<SeedPart,Row>(); val calls = mutableListOf<Pair<String,SeedPart?>>()
        var hook: () -> Unit = {}
        fun folder(p: SeedPart): Path = work.resolve(folders.getValue(p))
        fun file(p: SeedPart): Path = folder(p).resolve(if (p == SeedPart.GAME) "content.bin" else SeedInstall.ZIP)
        fun side(p: SeedPart): Path = folder(p).resolve(".${hashes.getValue(p)}.parts")
        val backend = Torrents(root.resolve("no-tools"), root.resolve("state")) { _, job, id, _ ->
            opens++; check(!resumed); work = dest.resolve(".victory-download-$id")
            backup = Files.createDirectories(job.resolve("profile/qBittorrent_Victory${id.replace("-", "")}/data/BT_backup"))
            rows.clear()
            for ((p,h) in hashes) {
                val record = backup.resolve("$h.fastresume")
                if (Files.exists(record)) Files.readString(record).split('|').let { rows[p] = Row(it[0].toBoolean(), it[1]) }
            }
            object : TorrentSession {
                override fun call(action: String, params: Map<String, String>?): String {
                    val args = params.orEmpty()
                    fun part(h: String?) = hashes.entries.single { it.value == h }.key // forbids all, multi and unknown
                    val p = when {
                        action == "torrents/add" -> part(args.getValue("urls").substringAfter("btih:").substringBefore('&'))
                        action.startsWith("torrents/files?") -> part(action.substringAfter('='))
                        "hashes" in args -> part(args["hashes"]); "hash" in args -> part(args["hash"]); else -> null
                    }
                    calls += action.substringBefore('?') to p
                    when (action) {
                        "torrents/add" -> {
                            check(p !in rows); rows[p!!] = Row(); check(args["stopCondition"] == "MetadataReceived")
                            return """{"added_torrent_ids":["${hashes[p]}"],"success_count":1,"pending_count":0,"failure_count":0}"""
                        }
                        "transfer/resumeSession" -> { check(!resumed); resumed = true }
                        "transfer/pauseSession" -> resumed = false
                        "torrents/stop" -> rows.getValue(p!!).state = if (p in finish && Files.exists(file(p)) && Files.size(file(p)) == 100L) "stoppedUP" else "stoppedDL"
                        "torrents/start" -> {
                            check(resumed); val r = rows.getValue(p!!); check(r.state == "stoppedDL")
                            if (p in failStart) throw IOException("synthetic disk error")
                            r.state = if (r.metadata) "downloading" else "metaDL"
                        }
                        "torrents/recheck" -> {
                            val row = rows.getValue(p!!)
                            check(row.state == "error" || row.state == "missingFiles")
                            row.state = "checkingDL"
                        }
                        "torrents/delete" -> {
                            check(args["deleteFiles"] == "false"); check(rows.getValue(p!!).deletes == -1)
                            rows.getValue(p).deletes = 2
                        }
                        "torrents/info" -> {
                            check(++polls < 95) { "unbounded polling" }
                            for ((key,r) in rows.toMap()) {
                                if (r.deletes >= 0 && --r.deletes <= 0) {
                                    rows.remove(key); listOf(".fastresume", ".torrent").forEach { Files.deleteIfExists(backup.resolve("${hashes[key]}$it")) }; continue
                                }
                                if (!resumed) continue
                                if (r.state == "checkingDL") r.state = "stoppedDL"
                                if (r.state == "metaDL" && key !in hold) { r.metadata = true; r.state = "stoppedDL" }
                                if (r.state == "downloading") {
                                    Files.write(file(key), ByteArray(if (key in finish) 100 else 12))
                                    Files.writeString(side(key), "native")
                                    if (key in finish) r.state = "stalledUP"
                                }
                            }
                            hook()
                            return JsonArray().apply { for ((key,r) in rows) add(JsonObject().apply {
                                val complete = r.state in setOf("stoppedUP", "stalledUP")
                                addProperty("hash", hashes[key]); addProperty("infohash_v1", hashes[key]); addProperty("save_path", folder(key).toString())
                                addProperty("state", r.state); addProperty("has_metadata", r.metadata); addProperty("size", 100)
                                addProperty("progress", if (complete) 1.0 else 0.1); addProperty("amount_left", if (complete) 0 else 90)
                                addProperty("pieces_num", 1); addProperty("pieces_have", if (complete) 1 else 0)
                            }) }.toString()
                        }
                        "torrents/addTrackers" -> check(p in rows)
                        else -> {
                            check(action.startsWith("torrents/files?hash=")); check(rows.getValue(p!!).metadata)
                            return """[{"name":"${file(p).fileName}","size":100,"priority":1,"progress":1.0}]"""
                        }
                    }
                    return ""
                }
                override fun close() {
                    closes++; resumed = false
                    for ((key,r) in rows) {
                        Files.writeString(backup.resolve("${hashes[key]}.fastresume"), "${r.metadata}|${r.state}")
                        Files.writeString(backup.resolve("${hashes[key]}.torrent"), "descriptor")
                    }
                }
            }
        }
        fun job() = backend.transfer(dest)
        fun run(job: SplitTransfer, control: TransferControl = TransferControl({})): Throwable? = runCatching { job.run(control) {} }.exceptionOrNull()
    }
    private fun fixture(block: Fake.() -> Unit) {
        val root = Files.createTempDirectory("torrent-split-")
        try { Fake(root).block() } finally { root.toFile().deleteRecursively() }
    }

    @Test fun independentMetadataPauseResumeCancelAddAndPurgeInEitherDirection() {
        for (target in SeedPart.entries) fixture {
            val sibling = SeedPart.entries.single { it != target }; val job = job()
            hold.add(target); var stage = 0; var heldPolls = 0
            hook = {
                fun command(action: PartAction) { check(job.requestPart(target, action)) { "$stage: ${job.partStates()}" }; stage++ }
                val row = job.partStates().getValue(target)
                when (stage) {
                    0 -> if (rows[sibling]?.state == "downloading" && Files.exists(file(sibling))) command(PartAction.PAUSE)
                    1 -> if (PartAction.RESUME in row.actions && ++heldPolls >= 2) {
                        check(rows.getValue(target).state == "stoppedDL" && !rows.getValue(target).metadata && rows.getValue(sibling).state == "downloading")
                        command(PartAction.RESUME)
                    }
                    2 -> if (rows[target]?.state == "metaDL") { hold.remove(target); stage++ }
                    3 -> if (Files.exists(file(target)) && !row.pending) command(PartAction.CANCEL)
                    4 -> if (row.removed) {
                        check(target !in rows && Files.size(file(target)) == 12L && Files.exists(side(target)))
                        check(!job.requestPart(target, PartAction.RESUME)); command(PartAction.ADD)
                    }
                    5 -> if (rows[target]?.state == "downloading" && !row.pending) command(PartAction.PURGE)
                    6 -> if (row.removed) {
                        check(Files.notExists(folder(target)) && Files.size(file(sibling)) == 12L && Files.exists(side(sibling)))
                        finish.add(sibling); stage++
                    }
                }
            }
            assertIs<PairDormant>(run(job)); check(stage == 7 && opens == 1 && closes == 1)
            check(calls.count { it == "torrents/delete" to target } == 2 && calls.count { it == "torrents/add" to target } == 2)
            check(calls.count { it == "torrents/stop" to sibling } == 1) // only its eventual verified completion
            check(calls.count { it == "torrents/start" to sibling } == 1 && calls.count { it == "transfer/resumeSession" to null } == 1)
            check(calls.none { it == "transfer/pauseSession" to null } && polls in 8..40)
            // New launcher/job, same durable plan. Ready sibling waits; nothing opens or auto-adds.
            val next = job(); assertIs<PairDormant>(run(next)); check(opens == 1)
            // Re-add even a purged stream, but never restart its complete sibling. Re-purge
            // it and remove the sibling while this same session is still alive.
            check(next.requestPart(target, PartAction.ADD)); var clearedAgain = false
            hook = {
                if (!clearedAgain && Files.exists(file(target)) && PartAction.PURGE in next.partStates().getValue(target).actions) {
                    check(next.requestPart(target, PartAction.PURGE)); clearedAgain = true
                } else if (clearedAgain && next.partStates().getValue(target).removed &&
                    PartAction.PURGE in next.partStates().getValue(sibling).actions) check(next.requestPart(sibling, PartAction.PURGE))
            }
            // Dormancy can win before a fresh observation. Then finish the last removal offline.
            val result = run(next)
            if (result is PairDormant) { check(next.requestPart(sibling, PartAction.PURGE)); assertIs<PairRemoved>(run(next)) }
            else assertIs<PairRemoved>(result)
            check(clearedAgain && Files.notExists(work) && opens == 2 && closes == 2 && calls.count { it == "torrents/start" to sibling } == 1)
        }
    }

    @Test fun failedHashCanBeRemovedWithoutStoppingSibling() {
        for (target in SeedPart.entries) fixture {
            val sibling = SeedPart.entries.single { it != target }; val job = job(); failStart.add(target)
            var issued = false
            hook = {
                val state = job.partStates().getValue(target)
                if (!issued && PartAction.RESUME in state.actions && Files.exists(file(sibling))) {
                    check(job.requestPart(target, PartAction.CANCEL)); issued = true
                }
                if (state.removed) finish.add(sibling)
            }
            assertIs<PairDormant>(run(job)); check(issued && opens == 1 && closes == 1 && Files.size(file(sibling)) == 100L)
            check(calls.count { it == "torrents/delete" to target } == 1 && calls.count { it == "torrents/start" to sibling } == 1)
            check(job.requestPart(target, PartAction.ADD)); failStart.clear()
            hook = { if (Files.exists(file(target)) && PartAction.PURGE in job.partStates().getValue(target).actions) check(job.requestPart(target, PartAction.PURGE)) }
            assertIs<PairDormant>(run(job)); check(opens == 2 && Files.notExists(folder(target)))
            check(calls.count { it == "torrents/start" to sibling } == 1) // ready sibling never restarted
        }
    }

    @Test fun repeatedNativeErrorNeedsScopedResumeAfterOneRecheck() = fixture {
        val target = SeedPart.GAME; val sibling = SeedPart.ARCHIVE; val job = job()
        var stage = 0
        hook = {
            check(polls < 24) { "a repeated error must not enter an automatic recheck loop" }
            val state = rows[target]?.state
            when (stage) {
                0 -> if (state == "downloading" && Files.exists(file(sibling))) {
                    rows.getValue(target).state = "error"; stage++
                }
                1 -> if (state == "downloading") {
                    rows.getValue(target).state = "missingFiles"; stage++
                }
                2 -> if (PartAction.RESUME in job.partStates().getValue(target).actions) {
                    check(calls.count { it == "torrents/recheck" to target } == 1)
                    check(rows.getValue(sibling).state == "downloading")
                    check(job.requestPart(target, PartAction.RESUME)); stage++
                }
                3 -> if (state == "downloading") {
                    check(calls.count { it == "torrents/recheck" to target } == 2)
                    check(job.requestPart(target, PartAction.PAUSE))
                    finish.add(sibling); stage++
                }
            }
        }
        assertIs<PairDormant>(run(job))
        check(stage == 4 && opens == 1 && closes == 1)
        check(calls.count { it == "torrents/start" to sibling } == 1 && Files.size(file(sibling)) == 100L)
    }

    @Test fun stoppedRowDoesNotFreezeAPartialFileBeforeItsWriterCloses() = fixture {
        val target = SeedPart.GAME; val sibling = SeedPart.ARCHIVE; val first = job()
        var writer: FileChannel? = null
        var stoppingPolls = 0
        var flushed = false
        var siblingStillDownloading = false
        hook = {
            if (writer == null && rows[target]?.state == "downloading") {
                writer = FileChannel.open(file(target), WRITE)
                check(first.requestPart(target, PartAction.PAUSE))
            } else if (!flushed && rows[target]?.state == "stoppedDL") {
                check(PartAction.RESUME !in first.partStates().getValue(target).actions) { "pause acknowledged before disk flush" }
                siblingStillDownloading = rows[sibling]?.state == "downloading"
                if (++stoppingPolls == 3) {
                    checkNotNull(writer).use { it.write(ByteBuffer.wrap(ByteArray(36)), 12) }
                    flushed = true; finish.add(sibling)
                }
            }
        }
        try {
            assertIs<PairDormant>(run(first))
            check(flushed && siblingStillDownloading && Files.size(file(target)) == 48L)
        } finally { writer?.close() }

        // Retry from the persisted workspace without deleting, re-adding, or restarting the sibling.
        val next = job(); hook = {}
        assertIs<PairDormant>(run(next))
        check(next.requestPart(target, PartAction.RESUME))
        hook = {
            if (rows[target]?.state == "downloading" && PartAction.PAUSE in next.partStates().getValue(target).actions)
                check(next.requestPart(target, PartAction.PAUSE))
        }
        assertIs<PairDormant>(run(next))
        check(opens == 2 && calls.count { it == "torrents/add" to target } == 1)
        check(calls.count { it == "torrents/start" to sibling } == 1)
    }

    @Test fun asynchronousDeleteDoesNotReclaimAChangedFileOrBlockCommands() = fixture {
        val target = SeedPart.GAME; val sibling = SeedPart.ARCHIVE; val job = job(); var stage = 0
        hook = {
            when (stage) {
                0 -> if (Files.exists(file(target)) && Files.exists(file(sibling))) {
                    // Worker is inside a WebUI call. The controller must not hold its monitor
                    // across that call or require an acknowledgement before returning.
                    val accepted = java.util.concurrent.CompletableFuture.supplyAsync { job.requestPart(target, PartAction.PURGE) }
                    check(accepted.get(2, java.util.concurrent.TimeUnit.SECONDS)); stage++
                }
                1 -> if ((rows[target]?.deletes ?: -1) >= 0) {
                    Files.writeString(file(target), "user edit after native stop")
                    check(job.partStates().getValue(target).pending); stage++
                }
                2 -> if (job.partStates().getValue(target).actions == setOf(PartAction.PURGE)) { finish.add(sibling); stage++ }
            }
        }
        check(run(job) != null && stage == 3 && opens == 1 && closes == 1)
        check(Files.readString(file(target)) == "user edit after native stop" && Files.size(file(sibling)) == 100L)
        check(!job.partStates().getValue(target).removed && calls.count { it == "torrents/delete" to target } == 1)
        Files.delete(file(target)); hook = {}; check(job.requestPart(target, PartAction.PURGE)); assertIs<PairDormant>(run(job))
        check(opens == 1 && Files.notExists(folder(target)) && Files.exists(file(sibling)))
    }

    @Test fun exitRacingScopedPurgePersistsObligationAndProtectsReplacement() = fixture {
        val target = SeedPart.ARCHIVE; val sibling = SeedPart.GAME; val job = job(); val exit = TransferControl({})
        hook = {
            if (Files.exists(file(target)) && exit.reason == null) {
                check(job.requestPart(target, PartAction.PURGE)); check(exit.request(TransferStop.PAUSE))
            }
        }
        assertIs<TransferInterrupted>(run(job, exit)); check(Files.exists(file(target)))
        Files.delete(file(target)); Files.writeString(file(target), "user's replacement")
        val next = job(); val error = run(next); check(error != null)
        check(opens == 1 && Files.readString(file(target)) == "user's replacement" && Files.size(file(sibling)) == 12L)
        check(Files.notExists(backup.resolve("${hashes[target]}.fastresume")) && Files.exists(backup.resolve("${hashes[sibling]}.fastresume")))
        check(next.partStates().getValue(target).actions == setOf(PartAction.PURGE))
        Files.delete(file(target)); check(next.requestPart(target, PartAction.PURGE)); finish.add(sibling); hook = {}
        assertIs<PairDormant>(run(next)); check(Files.notExists(folder(target)) && Files.size(file(sibling)) == 100L)
        check(next.requestPart(sibling, PartAction.CANCEL)); assertIs<PairRemoved>(run(next)); check(Files.size(file(sibling)) == 100L)
    }
}
