// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.google.gson.JsonObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal data class TorrentPartItem(val part: SeedPart, val hash: String, val name: String, val folder: String, val label: String) {
    private fun records(o: TorrentOwnership): Set<Path> {
        val backup = o.job.resolve("profile/qBittorrent_Victory${o.id.replace("-", "")}/data/BT_backup")
        return setOf(backup.resolve("$hash.fastresume"), backup.resolve("$hash.torrent"))
    }
    fun admitRecords(o: TorrentOwnership) = records(o).forEach(o::admitRecord)

    /** With an absent native row (or an offline Legacy-resume profile), discard the exact two
     * native records FIRST. Never ask qBit to delete files, and never infer ownership from names. */
    fun remove(o: TorrentOwnership, purge: Boolean) {
        check(!o.sealed)
        val records = records(o); records.forEach(o::retireRecord)
        o.remove { it in records }
        require(records.all { Files.notExists(it, NOFOLLOW_LINKS) }) { "未清理未识别的任务记录：$hash" }
        if (purge) {
            val root = o.work.resolve(folder)
            o.remove { it.startsWith(root) }
            require(Files.notExists(root, NOFOLLOW_LINKS)) { "保留了非本任务文件：$root" }
        }
    }
}

internal class TorrentAddRejected(message: String) : IOException(message)

internal fun TorrentOwnership.persistParts(plan: Map<SeedPart, TorrentIntent>) {
    if (partPlan != plan) {
        val prior = partPlan; partPlan = plan
        try { save() } catch (e: Exception) { partPlan = prior; throw e }
    }
}

/** One worker pumps both native rows. No waiting inside a per-hash command: an outstanding
 * add/stop/delete/recheck never stalls the sibling's state machine. Native requests are edge
 * triggered and acknowledgements have deadlines (an absent pending magnet isn't a deletion ack). */
internal class TorrentPartsSession(private val q: TorrentSession, private val o: TorrentOwnership,
    private val parts: TorrentParts, private val pair: List<TorrentPartItem>,
    private val rows: () -> Map<TorrentPartItem, JsonObject>, private val add: (TorrentPartItem) -> Unit,
    private val files: (TorrentPartItem, Boolean) -> List<TorrentEntry>, private val active: () -> Unit,
    private val report: (TransferMeter) -> Unit, private val log: (String) -> Unit) {
    private class Frame {
        var writer = false
        var stopProblem: Exception? = null
        var seen = false
        var trackers = false
        var metadata: List<TorrentEntry>? = null
        var verified: List<TorrentEntry>? = null
        var adding = 0L
        var action = ""
        var deadline = 0L
        var diskDeadline = 0L
        var recheck: Recheck? = null
    }
    private class Recheck(val requestedAt: Long, var leftError: Boolean = false)

    private val frames = pair.associateWith { Frame() }.toMutableMap()
    private val trackers = trackerList()
    private var resumed = false
    private val timeout = TimeUnit.SECONDS.toNanos(30)
    private fun stopped(row: JsonObject) = row["state"].asString in setOf("stoppedDL", "stoppedUP")

    private fun command(item: TorrentPartItem, f: Frame, action: String, stage: String = action) {
        if (f.action == stage) {
            if (System.nanoTime() >= f.deadline) throw IOException("${item.label}：等待 $action 确认超时")
            return
        }
        val params = mapOf("hashes" to item.hash)
        q.call("torrents/$action", if (action == "delete") params + ("deleteFiles" to "false") else params)
        f.action = stage; f.deadline = System.nanoTime() + timeout
    }

    private fun metadata(item: TorrentPartItem, f: Frame, row: JsonObject) {
        if (row["has_metadata"].asBoolean && f.metadata == null) f.metadata = files(item, false)
    }
    private fun quiesce(item: TorrentPartItem, f: Frame): Boolean {
        if (!f.writer) return true
        var waiting = false
        try { o.quiesce(o.work.resolve(item.folder)); return true }
        catch (e: TorrentWritePending) {
            waiting = true
            val now = System.nanoTime()
            if (f.diskDeadline == 0L) {
                f.diskDeadline = now + timeout
                log("${item.label}：等待下载器完成写盘。")
            }
            if (now >= f.diskDeadline) throw e // finally closes the private client before the last freeze
            return false
        } finally {
            if (!waiting) { f.writer = false; f.metadata = null; f.verified = null; f.diskDeadline = 0L }
        }
    }
    private fun admit(item: TorrentPartItem, f: Frame) {
        if (!f.writer) {
            val folder = o.work.resolve(item.folder)
            item.admitRecords(o); o.mkdir(folder); o.expectPayload(folder.resolve(".${item.hash}.parts")); o.save(); f.writer = true
        }
    }
    private fun failed(item: TorrentPartItem, from: TorrentIntent, detail: String) {
        frames.getValue(item).apply { action = ""; recheck = null }
        log("${item.label}：$detail")
        parts.acknowledge(item.part, from, TorrentIntent.FAILED)
    }

    /** Return true when this hash is safe to include in the initial *session* resume. */
    private fun step(item: TorrentPartItem, mode: TorrentIntent, row: JsonObject?): Boolean {
        val part = item.part; val f = frames.getValue(item)
        if (row != null) { f.seen = true; f.adding = 0L }
        if (f.adding != 0L && row == null) {
            if (System.nanoTime() > f.adding) {
                val detail = "${item.label}：等待磁力任务注册超时"
                if (!resumed) throw IOException(detail) // cannot release an unvalidated private session
                if (mode == TorrentIntent.DOWNLOAD) failed(item, mode, detail)
                else if (!parts.blocked(part)) parts.error(part, mode, detail)
            }
            return false
        }
        if (mode.cleaning) {
            if (parts.blocked(part)) return row == null
            try {
                if (row != null) {
                    if (f.action != "delete" && !stopped(row)) { command(item, f, "stop", "beforeDelete"); return false }
                    if (f.writer) {
                        metadata(item, f, row)
                        // Bind files at the stop acknowledgement, not after an asynchronous
                        // delete. A replacement during that gap is not a native write.
                        if (!quiesceForRemoval(item, f)) return false
                    }
                    command(item, f, "delete"); return false
                }
                // A foreign/replaced leaf must not prevent cleanup of independently owned leaves.
                // freezeEngine saves all successful observations even when another entry failed.
                if (!quiesceForRemoval(item, f)) return false
                item.remove(o, mode == TorrentIntent.PURGING)
                f.stopProblem?.let { f.stopProblem = null; throw it }
                frames[item] = Frame()
                parts.acknowledge(part, mode, if (mode == TorrentIntent.PURGING) TorrentIntent.PURGED else TorrentIntent.KEPT)
            } catch (e: java.util.concurrent.CancellationException) { throw e }
            catch (e: TorrentWritePending) { throw e }
            catch (e: Exception) { f.action = ""; parts.error(part, mode, "清理未完成：${e.message}"); log("${item.label}：${e.message}") }
            return row == null
        }
        if (mode.removed) { require(row == null) { "已移除的任务意外出现：${item.hash}" }; return true }
        if (mode in setOf(TorrentIntent.PAUSING, TorrentIntent.PAUSED, TorrentIntent.FAILED)) {
            if (row != null && !stopped(row)) {
                if (!parts.blocked(part)) try { command(item, f, "stop") } catch (e: IOException) {
                    f.action = ""; parts.error(part, mode, "原生暂停未获确认：${e.message}")
                }
                return false
            }
            if (row != null && f.writer) metadata(item, f, row)
            if (!quiesce(item, f)) return false
            f.verified = null; f.action = ""; f.recheck = null
            if (mode == TorrentIntent.PAUSING) parts.acknowledge(part, mode, TorrentIntent.PAUSED)
            return true
        }
        if (row == null && f.seen) {
            if (!quiesce(item, f)) return false
            frames[item] = Frame(); failed(item, mode, "原生下载任务已消失"); return false
        }
        if (mode == TorrentIntent.READY) {
            // Read-only witness. Reopening to ADD the other hash must never grant write
            // authority over this folder, re-add the hash, or start it just to inspect it.
            if (row == null) { failed(item, mode, "已就绪的原生记录缺失"); return false }
            val status = row["state"].asString
            if (!stopped(row)) { command(item, f, "stop", "ready"); return false }
            if (!resumed) return true
            if (status != "stoppedUP" || !row["has_metadata"].asBoolean || row["progress"].asDouble != 1.0 ||
                row["amount_left"].asLong != 0L || row["pieces_num"].asLong <= 0 || row["pieces_num"].asLong != row["pieces_have"].asLong) {
                failed(item, mode, "已就绪任务失去原生完成确认"); return false
            }
            if (f.verified == null) f.verified = files(item, true).onEach { active(); o.fingerprint(o.work.resolve(item.folder).resolve(it.rel)) }
            return true
        }
        if (row == null) {
            try { o.verify(active, listOf(o.work.resolve(item.folder))); admit(item, f) }
            catch (e: java.util.concurrent.CancellationException) { throw e }
            catch (e: Exception) { failed(item, mode, e.message ?: "无法安全复用目录"); return false }
            try { add(item); f.adding = System.nanoTime() + timeout }
            catch (e: TorrentAddRejected) { failed(item, mode, e.message ?: "无法添加") }
            return false
        }
        admit(item, f); metadata(item, f, row)
        if (!f.trackers) { q.call("torrents/addTrackers", mapOf("hash" to item.hash, "urls" to trackers)); f.trackers = true }
        if (!resumed) return true
        val meter = torrentMeter(item.label, row)
        report(meter.copy(detail = "${meter.detail} · ${item.name}")); active()
        if (parts.plan()[part] != mode) return false // command accepted during report/metadata scan
        if (mode == TorrentIntent.DOWNLOAD) parts.acknowledge(part, mode, mode)
        val status = row["state"].asString
        val recheck = f.recheck
        if (status == "error" || status == "missingFiles") {
            if (recheck == null) {
                log("${item.label}：重新校验中断的下载。")
                try {
                    q.call("torrents/recheck", mapOf("hashes" to item.hash))
                    f.recheck = Recheck(System.nanoTime())
                    f.action = "" // recheck can stop the row again; any previous start/stop no longer applies
                } catch (e: IOException) { failed(item, mode, e.message ?: "校验失败") }
            } else if (recheck.leftError || System.nanoTime() - recheck.requestedAt >= TimeUnit.SECONDS.toNanos(15)) {
                failed(item, mode, "重新校验未能恢复下载：$status")
            }
            f.verified = null; return false
        }
        // One automatic recovery per uninterrupted download attempt. Observing a checking or
        // stopped row is not proof of recovery; restarting the budget here can loop forever.
        recheck?.leftError = true
        require(status != "unknown") { "Unknown torrent state: ${item.name}" }
        val progress = row["progress"].asDouble; require(progress in 0.0..1.0) { "Invalid torrent progress" }
        val complete = f.metadata != null && progress == 1.0 && row["amount_left"].asLong == 0L
        if (status == "stoppedUP") {
            require(complete && row["pieces_num"].asLong > 0 && row["pieces_have"].asLong == row["pieces_num"].asLong) { "Not all ${item.name} pieces are verified" }
            if (f.verified == null) {
                val expected = f.metadata
                if (!quiesce(item, f)) return false
                f.verified = files(item, true).also { require(it == expected) { "Torrent file layout changed" } }
            }
            f.action = ""; parts.acknowledge(part, mode, TorrentIntent.READY)
        } else {
            f.verified = null
            if (complete && status in setOf("uploading", "stalledUP", "queuedUP", "forcedUP")) command(item, f, "stop", "complete")
            else if (status == "stoppedDL") try { command(item, f, "start", "start:${f.metadata != null}") }
            catch (e: IOException) { failed(item, mode, e.message ?: "启动失败") }
            else f.action = ""
        }
        return true
    }

    private fun quiesceForRemoval(item: TorrentPartItem, f: Frame): Boolean = try { quiesce(item, f) }
    catch (e: TorrentWritePending) { throw e }
    catch (e: Exception) { f.stopProblem = e; true } // still clean independently owned leaves

    fun receive(): Map<TorrentPartItem, List<TorrentEntry>> {
        while (true) {
            active()
            val plan = parts.plan(); o.persistParts(plan)
            val snapshot = rows()
            var safe = true
            for (item in pair) {
                active(); val mode = plan.getValue(item.part)
                if (parts.plan()[item.part] != mode || !step(item, mode, snapshot[item])) safe = false
            }
            val now = parts.plan(); o.persistParts(now)
            val verified = frames.filterValues { it.verified != null }
            if (parts.finishable() && now.all { (part, mode) ->
                    mode == TorrentIntent.OMITTED || verified.keys.any { it.part == part }
                } && parts.freezeIf { parts.plan() == now && parts.finishable() })
                return verified.mapValues { it.value.verified!! }
            val work = now.values.any { it == TorrentIntent.DOWNLOAD } || parts.finishable() ||
                now.any { (part, mode) -> (mode.cleaning || mode == TorrentIntent.PAUSING) && !parts.blocked(part) }
            if (!work) throw PairDormant() // close also quiesces failed or still-stopping rows
            if (!resumed && safe && now == plan) { active(); q.resumeSession(); resumed = true }
            if (!resumed && !safe && now.any { (p, _) -> parts.blocked(p) }) throw IOException("无法安全启动下载：原生清理未获确认")
            Thread.sleep(250)
        }
    }

    /** Exit-only session pause: capture late metadata without ever restarting a stopped stream. */
    fun quiesceForClose(checkFiles: (TorrentPartItem) -> Unit) {
        if (resumed && frames.values.any { it.writer && it.metadata == null }) {
            q.call("transfer/pauseSession", emptyMap())
            for ((item, row) in rows()) if (frames.getValue(item).let { it.writer && it.metadata == null } && row["has_metadata"].asBoolean) checkFiles(item)
        }
    }
}
