// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import javax.net.ssl.HttpsURLConnection
import kotlin.math.ceil

private const val MAX_RELEASE_ARCHIVE_BYTES = 8L shl 30

/** Phase-local rates, excluding retained bytes. Never invent a total for a chunked response. */
internal class ReleaseMeter(private val control: TransferControl, private val name: String, private val phase: String,
                            initial: Long, private val total: Long?, private val source: String) {
    private var at = System.nanoTime()
    private var last = initial
    private var speed: Long? = null
    init { control.report(TransferMeter(name, phase, initial, total, detail = source)) }
    fun update(done: Long, finish: Boolean = false) {
        control.checkpoint()
        val now = System.nanoTime()
        val elapsed = now - at
        if (!finish && elapsed < 300_000_000L) return
        if (elapsed > 0 && done > last) speed = ((done - last) * 1e9 / elapsed).toLong().takeIf { it > 0 }
        val eta = total?.let { size -> speed?.let { ceil((size - done).coerceAtLeast(0) / it.toDouble()).toLong() } }
        control.report(TransferMeter(name, phase, done, total, speed, eta, source))
        at = now; last = done
    }
}

/** Injectable TLS transport only for offline synthetic tests. No I/O until run. */
internal class ReleaseTransfer(private val release: Release, destination: Path, stateHome: Path,
                              private val launcher: LauncherUpdateImage? = null,
                              private val priority: DownloadPriority = DownloadPriority.MIRROR,
                              private val open: (URI) -> HttpsURLConnection = DownloadHttp::connect) : ManagedTransfer {
    private val root = destination.toAbsolutePath().normalize()
    private val index = ReleaseIndex(stateHome.toAbsolutePath().normalize(), root, release,
        if (launcher == null) ReleaseWorkspaceKind.ENGINE else ReleaseWorkspaceKind.LAUNCHER)
    private val version: Path get() {
        return launcher?.staging(root) ?: engineDirectory(root, release)
    }

    override fun cancel(purge: Boolean, log: (String) -> Unit) {
        if (purge) index.locked { index.purge() }
    }

    override fun run(control: TransferControl, log: (String) -> Unit): Path = index.locked {
        control.checkpoint()
        if (launcher == null) Releases.validateIdentity(release) else require(release == launcher.update.release)
        releaseDirs(root, create = true)
        releaseCheck(Files.notExists(version, NOFOLLOW_LINKS)) { "Install directory already exists: $version (not overwritten)" }
        val w = index.acquire()
        if (launcher != null) {
            val old = w.state.getProperty("source")
            if (old != priority.key) {
                // Includes old multi-route workspaces and interrupted switches.
                for (item in Files.newDirectoryStream(w.dir).use { it.toList() }) w.remove(item, control::checkpoint)
                w.state.keys.removeIf { it.toString() !in setOf("claim", "owner", "secret") }
            }
            w.state.setProperty("source", priority.key)
            w.state.setProperty("launcher.version", launcher.update.version.toString())
            index.save(w.state)
        }
        val local = if (launcher == null) OfflineBundles.archive(release) else null
        val archive = if (local != null) {
            releaseDirs(local.parent)
            StagedArchive(local, releaseChannel(local, false), "内置资源")
        } else stageArchive(w, control, log)
        val exe = archive.lease.use {
            control.checkpoint()
            // Only downloaded ZIPs belong to the mutable workspace. Bundled archives
            // are pinned read-only in app/bundles and are never passed to workspace cleanup.
            if (archive.slot != null) w.check(archive.file, false)
            log("${archive.source} · 正在安装 ${release.name}")
            try {
                extractRelease(w, archive.file, version, control, release.name, archive.source, launcher, release)
            } catch (e: TransferInterrupted) {
                throw e // A pause during extraction keeps the completed download.
            } catch (e: Exception) {
                // A corrupt package must not trap the next manual retry in the same cached bytes.
                if (!control.committed) try { archive.slot?.reset() } catch (failure: IOException) { e.addSuppressed(failure) }
                throw e
            }
        }
        // Once published, a cleanup failure is NOT an installation failure. Never target version.
        try { index.purge() } catch (e: Exception) { log("已安装；保留无法安全清理的暂存数据：${e.message}") }
        log("Installed: $exe"); exe
    }

    private inner class StagedArchive(val file: Path, val lease: FileChannel, val source: String, val slot: Slot? = null)

    private fun stageArchive(w: ReleaseWorkspace, control: TransferControl, log: (String) -> Unit): StagedArchive {
        val source = if (launcher == null) requireNotNull(release.build).adapter.title + " 官方" else priority.label
        val slot = Slot(w, source, control)
        slot.openComplete("$source · 本地缓存")?.let { return it }
        return Releases.retry("下载 ${release.name}", source, log, control) { detail ->
            control.retainPartialProgress(true)
            control.report(TransferMeter(release.name, "连接下载源", detail = detail))
            slot.download(detail)
            slot.openComplete(detail) ?: throw IOException("下载内容不完整或格式错误：${release.name}")
        }
    }

    private fun receiveBody(input: InputStream, out: FileChannel, start: Long, total: Long?, control: TransferControl,
                            meter: ReleaseMeter): Long {
        val buf = ByteArray(128 * 1024)
        var pos = start
        while (true) {
            control.checkpoint()
            val n = input.read(buf)
            control.checkpoint()
            if (n < 0) break
            releaseCheck(pos + n <= (total ?: MAX_RELEASE_ARCHIVE_BYTES)) { "Release body exceeds declared size" }
            val bytes = ByteBuffer.wrap(buf, 0, n)
            while (bytes.hasRemaining()) out.write(bytes)
            pos += n; meter.update(pos)
        }
        releaseCheck(pos > 0 && (total == null || pos == total)) { "Truncated release response ($pos / $total)" }
        out.force(false)
        return pos
    }

    private sealed interface BodyReceipt {
        data object Complete : BodyReceipt
        data object RetryFull : BodyReceipt
        data class Parallel(val representation: RangeRepresentation) : BodyReceipt
    }

    private inner class Slot(val w: ReleaseWorkspace, val source: String, val control: TransferControl) {
        private val proxy = launcher != null && priority == DownloadPriority.MIRROR
        private val key = if (launcher == null) "publisher." else "update."
        val file = w.dir.resolve("${key}part")
        private lateinit var url: String
        private fun get(name: String) = w.state.getProperty(key + name)
        private fun set(name: String, value: String?) {
            if (value == null) w.state.remove(key + name) else w.state.setProperty(key + name, value)
        }
        private fun size(): Long {
            w.check(file, false)
            return releaseAttrs(file).size()
        }

        fun reset() {
            w.state.keys.removeIf { it.toString().startsWith(key) }
            index.save(w.state)
        }

        fun openComplete(detail: String): StagedArchive? {
            if (get("complete") != "yes" || Files.notExists(file, NOFOLLOW_LINKS)) return null
            val size = size()
            val lease = releaseChannel(file, write = false)
            try {
                w.check(file, false)
                // File length alone is insufficient for a sparse parallel download. A successful
                // EOF records the actual length even for a chunked response without Content-Length.
                val valid = size in 1..MAX_RELEASE_ARCHIVE_BYTES && size == lease.size() &&
                    get("total")?.toLongOrNull() == size &&
                    (get("ranges") == null || retainedRanges()?.finished() == true)
                // Some proxies return HTTP 200 with a text or HTML error instead of the asset.
                val signature = "PK\u0003\u0004"
                val head = ByteBuffer.allocate(signature.length)
                if (valid && lease.read(head) == head.capacity() && head.array().contentEquals(signature.toByteArray()))
                {
                    return StagedArchive(file, lease, detail, this)
                }
                reset()
            } catch (t: Throwable) {
                lease.close(); throw t
            }
            lease.close()
            return null
        }

        private fun retainedRanges(): ReleaseRanges? {
            if (Files.notExists(file, NOFOLLOW_LINKS)) return null
            val offsets = get("ranges")?.split(',')?.map { it.toLongOrNull() ?: return null } ?: return null
            val total = get("total")?.toLongOrNull()?.takeIf { it in MIN_PARALLEL_RELEASE_BYTES..MAX_RELEASE_ARCHIVE_BYTES } ?: return null
            val tag = get("etag")?.takeIf(releaseETag::matches) ?: return null
            val endpoint = get("endpoint") ?: return null
            return ReleaseRanges(RangeRepresentation(total, tag, endpoint), offsets).takeIf { it.consistentWith(size()) }
        }

        private fun receiveRanges(ranges: ReleaseRanges, detail: String, resume: Boolean): Boolean {
            w.writer(file, create = !resume && Files.notExists(file, NOFOLLOW_LINKS)).use { out ->
                val rep = ranges.representation
                if (!resume) {
                    reset()
                    out.truncate(0)
                } else releaseCheck(ranges.consistentWith(out.size())) { "Parallel staging file changed" }
                set("etag", rep.tag); set("endpoint", rep.endpoint); set("total", rep.total.toString())
                set("complete", null); set("ranges", ranges.positions().joinToString(",")); index.save(w.state)
                var complete = false
                try {
                    ranges.receive(release.name, detail, url, proxy, out, control, open)
                    complete = true
                } catch (_: RangeUnavailable) {
                    return false
                } finally {
                    // Workers have all joined. Save partial intervals only after flushing them to disk.
                    if (!Thread.currentThread().isInterrupted) {
                        out.force(false)
                        set("ranges", ranges.positions().joinToString(","))
                        set("complete", if (complete) "yes" else null)
                        index.save(w.state)
                    }
                }
                return true
            }
        }

        fun download(detail: String) {
            url = when {
                launcher == null -> Releases.assetUrl(release)
                priority == DownloadPriority.CLOUD -> CloudReleaseSource(open).resolve(launcher.update, control)
                else -> launcher.update.url
            }
            val previous = retainedRanges()
            if (previous != null) {
                if (receiveRanges(previous, detail, resume = true)) return
                downloadFull(detail)
                return
            }
            val retained = if (get("ranges") == null && !Files.notExists(file, NOFOLLOW_LINKS)) size() else 0
            val tag = get("etag")?.takeIf(releaseETag::matches)
            if (retained in 1 until MAX_RELEASE_ARCHIVE_BYTES && tag != null) {
                if (receive(retained, tag, detail) == BodyReceipt.Complete) return
                // Leave the prefix alone until the full response stream actually opens.
                downloadFull(detail)
                return
            }
            when (val reply = receive(0, null, detail, allowParallel = true)) {
                BodyReceipt.Complete -> Unit
                is BodyReceipt.Parallel -> if (!receiveRanges(ReleaseRanges(reply.representation), detail, resume = false)) downloadFull(detail)
                BodyReceipt.RetryFull -> throw IOException("Invalid full response from $source")
            }
        }

        private fun downloadFull(detail: String) {
            control.checkpoint()
            releaseCheck(receive(0, null, "$detail · 单线程") == BodyReceipt.Complete) { "Invalid full response from $source" }
        }

        private fun receive(offset: Long, tag: String?, detail: String, allowParallel: Boolean = false): BodyReceipt {
            val headers = if (tag == null) emptyMap() else mapOf("Range" to "bytes=$offset-", "If-Range" to tag)
            return DownloadHttp.exchange(url, proxy, HttpContent.RELEASE_FILE, control, headers, open) { c, status ->
                val receivedTag = c.getHeaderField("ETag")?.takeIf(releaseETag::matches)
                val length = c.contentLengthLong.takeIf { it >= 0 }
                val total: Long?
                val start: Long
                val endpoint = endpointKey(c)
                when (status) {
                    416 -> return@exchange BodyReceipt.RetryFull
                    206 -> {
                        val range = releaseContentRange.matchEntire(c.getHeaderField("Content-Range").orEmpty())?.groupValues
                        val end = range?.get(2)?.toLongOrNull()
                        total = range?.get(3)?.toLongOrNull()
                        if (tag == null || receivedTag != tag || get("endpoint") != endpoint ||
                            range?.get(1)?.toLongOrNull() != offset || total == null || total !in (offset + 1)..MAX_RELEASE_ARCHIVE_BYTES ||
                            end != total - 1 || (length != null && length != total - offset) ||
                            (get("total") != null && get("total")?.toLongOrNull() != total)) return@exchange BodyReceipt.RetryFull
                        start = offset
                    }
                    200 -> {
                        releaseCheck(c.getHeaderField("Content-Range") == null) { "Unexpected Content-Range on HTTP 200" }
                        start = 0; total = length // ignored Range: truncate, never append a full body
                    }
                    else -> throw IOException("HTTP $status from $source")
                }
                releaseCheck(c.getHeaderField("Content-Encoding")?.equals("identity", true) != false &&
                    (total == null || total in 1..MAX_RELEASE_ARCHIVE_BYTES)) { "Unsupported or oversized release response" }
                control.checkpoint()
                control.retainPartialProgress(receivedTag != null)
                val advertisedRanges = c.getHeaderField("Accept-Ranges")?.trim()
                if (allowParallel && start == 0L && receivedTag != null && total != null && total >= MIN_PARALLEL_RELEASE_BYTES &&
                    (advertisedRanges == null || advertisedRanges.equals("bytes", true))) {
                    // Close the header probe before opening the range workers; never download the whole body twice.
                    return@exchange BodyReceipt.Parallel(RangeRepresentation(total, receivedTag, endpoint))
                }
                val meter = ReleaseMeter(control, release.name, "下载中", start, total, detail)
                // Establish the response stream before touching a retained partial file.
                c.inputStream.use { input ->
                    w.writer(file, create = Files.notExists(file, NOFOLLOW_LINKS)).use { out ->
                        if (start == 0L) {
                            // Crash at any point must not pair an old prefix with a new validator.
                            reset()
                            out.truncate(0)
                        } else releaseCheck(out.size() == start) { "Partial file changed before resume" }
                        out.position(start)
                        set("etag", receivedTag); set("endpoint", endpoint)
                        set("total", total?.toString()); set("complete", null); set("ranges", null); index.save(w.state)
                        val pos = receiveBody(input, out, start, total, control, meter)
                        set("total", pos.toString()); set("complete", "yes"); index.save(w.state)
                        meter.update(pos, finish = true)
                    }
                }
                BodyReceipt.Complete
            }
        }
    }
}
